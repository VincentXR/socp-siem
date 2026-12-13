package com.socp.search.config.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socp.platform.client.service.DetectClient;
import com.socp.platform.client.http.ServiceCall;
import com.socp.platform.error.exception.ApiException;
import com.socp.search.config.config.IngestRuntimeProperties;
import com.socp.search.config.config.SearchRuntimeRole;
import com.socp.search.config.persistence.store.ReferenceSetStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Batches normalized ingest events into the durable search/Kafka commit boundary. */
@Service
@SearchRuntimeRole(SearchRuntimeRole.Role.API)
public class IngestPipeline {

    private static final Logger log = LoggerFactory.getLogger(IngestPipeline.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final int BATCH_SIZE = 200;

    private final IngestEventNormalizer normalizer;
    private final IngestionCommitService commitService;
    private final IngestTaskMonitor monitor;
    private final DetectClient detectClient;
    private final IngestParseFailureService parseFailures;
    private final Counter acceptedCounter;
    private final Counter skippedCounter;
    private final Counter parseFailedCounter;
    private final Counter quarantinedCounter;
    private final Counter forwardedCounter;
    private final AtomicReference<Double> eps = new AtomicReference<>(0.0);

    private final boolean forwardHttp;
    private volatile IngestionBackpressure backpressure;

    @Autowired(required = false)
    void configureBackpressure(IngestionBackpressure backpressure) {
        this.backpressure = backpressure;
    }

    @Autowired
    public IngestPipeline(IngestEventNormalizer normalizer, IngestionCommitService commitService,
                          IngestTaskMonitor monitor, DetectClient detectClient,
                          MeterRegistry meterRegistry, IngestRuntimeProperties properties,
                          IngestParseFailureService parseFailures) {
        this.normalizer = normalizer;
        this.commitService = commitService;
        this.monitor = monitor;
        this.detectClient = detectClient;
        this.parseFailures = parseFailures;
        this.forwardHttp = properties.isForwardHttp();
        this.acceptedCounter = Counter.builder("socp_ingest_events_total")
                .tag("outcome", "accepted").register(meterRegistry);
        this.skippedCounter = Counter.builder("socp_ingest_events_total")
                .tag("outcome", "skipped").register(meterRegistry);
        this.parseFailedCounter = Counter.builder("socp_ingest_events_total")
                .tag("outcome", "parse_failed").register(meterRegistry);
        this.quarantinedCounter = Counter.builder("socp_ingest_events_total")
                .tag("outcome", "quarantined").register(meterRegistry);
        this.forwardedCounter = Counter.builder("socp_ingest_events_total")
                .tag("outcome", "forwarded").register(meterRegistry);
        io.micrometer.core.instrument.Gauge.builder("socp_ingest_eps", eps, AtomicReference::get)
                .register(meterRegistry);
    }

    public IngestPipeline(IngestEventNormalizer normalizer, IngestionCommitService commitService,
                          IngestTaskMonitor monitor, DetectClient detectClient,
                          MeterRegistry meterRegistry) {
        this(normalizer, commitService, monitor, detectClient, meterRegistry,
                new IngestRuntimeProperties(), null);
    }

    @Transactional
    public Map<String, Object> process(String body) {
        return process(body, null);
    }

    @Transactional
    public Map<String, Object> process(String body, String defaultCollector) {
        return process(body, defaultCollector, null);
    }

    /**
     * Process a batch with an optional HTTP idempotency key.  The key is
     * scoped to the request body by contract; each non-empty line receives a
     * deterministic suffix and payload fingerprint so retries preserve
     * producer event identity while a reused key with a different body does
     * not hide a real event. Genuine duplicate logs without a key remain
     * separate events.
     */
    @Transactional
    public Map<String, Object> process(String body, String defaultCollector, String idempotencyKey) {
        IngestionBackpressure guard = backpressure;
        if (guard != null) guard.check();
        if (idempotencyKey != null) {
            idempotencyKey = idempotencyKey.trim();
            if (idempotencyKey.length() > 256) {
                throw new ApiException(400, "Idempotency-Key must not exceed 256 characters");
            }
            if (idempotencyKey.isBlank()) idempotencyKey = null;
        }
        if (body == null || body.isBlank()) return emptyResult();
        int accepted = 0;
        int created = 0;
        int duplicates = 0;
        int skipped = 0;
        int parseFailed = 0;
        int quarantined = 0;
        int forwarded = 0;
        Map<String, long[]> perCollector = new LinkedHashMap<>();
        Map<String, long[]> perSource = new LinkedHashMap<>();
        List<IngestEventNormalizer.NormalizedEvent> pending = new ArrayList<>(BATCH_SIZE);
        var lines = body.lines().iterator();
        // One tenant lookup-table snapshot per request: enrichment reads the catalogue once
        // instead of once per event and per enriched field. A dependency failure here stays
        // classified as a persistence failure so the uncommitted batch remains retryable.
        ReferenceSetStore.Snapshot lookups;
        try {
            lookups = normalizer.lookupSnapshot();
        } catch (RuntimeException dependencyFailure) {
            throw new PersistenceFailure(dependencyFailure);
        }
        try {
            int lineNumber = 0;
            while (lines.hasNext()) {
                String line = lines.next();
                int currentLine = lineNumber++;
                String raw = line.trim();
                if (raw.isEmpty()) {
                    continue;
                }
                long bytes = line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                // Bytes are received as soon as a line is parsed. Accepted is
                // credited only after the durable commit boundary succeeds;
                // this also keeps dependency failures visible in collector
                // resource metrics without classifying them as parse skips.
                bump(perCollector, defaultCollector, 0, 0, 0, bytes, 0, 0);
                IngestSourceContext source;
                try {
                    source = normalizer.sourceContext(raw, defaultCollector);
                } catch (RuntimeException lookupFailure) {
                    throw new PersistenceFailure(lookupFailure);
                }
                String sourceId = source != null && source.resolved() ? source.sourceId() : null;
                if (sourceId != null) bump(perSource, sourceId, 0, 0, 0, bytes, 0, 0);
                IngestEventNormalizer.NormalizedEvent normalized;
                try {
                    String stableId = idempotencyKey == null ? null
                            : stableBatchIdentity(idempotencyKey, currentLine, raw, defaultCollector);
                    normalized = normalizer.normalizeResolved(raw, defaultCollector, stableId, lookups, source);
                } catch (IngestParseException invalidLine) {
                    parseFailed++;
                    try {
                        if (parseFailures == null) {
                            throw new IllegalStateException("parse-failure quarantine is unavailable");
                        }
                        String failureIdentity = idempotencyKey == null ? null
                                : "parse:" + stableBatchIdentity(
                                idempotencyKey, currentLine, raw, defaultCollector);
                        // Persist the original line, including leading and
                        // trailing whitespace, so a repaired parser can be
                        // replayed against the bytes the collector sent.
                        parseFailures.record(line, defaultCollector,
                                normalizer.parserVersion(source),
                                invalidLine.getMessage(), failureIdentity);
                        quarantined++;
                    } catch (RuntimeException quarantineFailure) {
                        throw new PersistenceFailure(quarantineFailure);
                    }
                    // Bytes were credited when the line was received; do not
                    // count them again when classification fails.
                    bump(perCollector, defaultCollector, 0, 0, 0, 0, 1, 1);
                    if (sourceId != null) bump(perSource, sourceId, 0, 0, 0, 0, 1, 1);
                    log.debug("Ingest line rejected collector={} reason={}",
                            defaultCollector, invalidLine.toString());
                    continue;
                } catch (RuntimeException dependencyFailure) {
                    // Source resolution, rule lookup, reference-set enrichment,
                    // and tenant admission all touch durable/shared state. They
                    // are not parse failures: acknowledging them as skipped
                    // would lose the line while returning an apparently valid
                    // ingest response. Let the outer boundary convert this to
                    // HTTP 503 and keep the current uncommitted batch retryable.
                    throw new PersistenceFailure(dependencyFailure);
                }
                pending.add(normalized);
                if (pending.size() >= BATCH_SIZE) {
                    FlushResult flushed = flush(pending, perCollector, perSource);
                    accepted += flushed.accepted();
                    created += flushed.created();
                    duplicates += flushed.duplicates();
                    forwarded += flushed.forwarded();
                }
            }
            FlushResult flushed = flush(pending, perCollector, perSource);
            accepted += flushed.accepted();
            created += flushed.created();
            duplicates += flushed.duplicates();
            forwarded += flushed.forwarded();
        } catch (IngestionIdentityConflictException conflict) {
            recordRolledBackMetrics(skipped, parseFailed, perCollector, perSource);
            throw new ApiException(409, conflict.getMessage(), conflict);
        } catch (PersistenceFailure failure) {
            recordRolledBackMetrics(skipped, parseFailed, perCollector, perSource);
            throw new ApiException(503,
                    "Ingest persistence is unavailable; retry the uncommitted batch",
                    failure.getCause());
        }
        recordMetricsAfterCommit(accepted, skipped, parseFailed, quarantined, forwarded, perCollector, perSource);
        return result(accepted, created, duplicates, skipped, parseFailed, quarantined,
                forwarded, perCollector, defaultCollector);
    }

    private static String stableBatchIdentity(String key, int lineNumber, String raw, String collector) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String tenant = com.socp.platform.tenant.context.TenantContext.get();
            String namespace = (tenant == null || tenant.isBlank() ? "default" : tenant)
                    + "|" + (collector == null || collector.isBlank() ? "unknown" : collector);
            byte[] bytes = digest.digest((namespace + "|" + raw)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return key + ":" + lineNumber + ":" + java.util.HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private FlushResult flush(List<IngestEventNormalizer.NormalizedEvent> batch,
                              Map<String, long[]> perCollector, Map<String, long[]> perSource) {
        if (batch.isEmpty()) return new FlushResult(0, 0, 0, 0);
        IngestionCommitService.CommitResult committed;
        try {
            committed = commitService.commit(batch.stream()
                    .map(IngestEventNormalizer.NormalizedEvent::event).toList());
        } catch (IngestionIdentityConflictException conflict) {
            throw conflict;
        } catch (RuntimeException persistenceFailure) {
            throw new PersistenceFailure(persistenceFailure);
        }
        // A few source-compatible integrations still mock the pre-result
        // commit method and therefore return null. The production service
        // always returns a non-null result; preserve the old contract here.
        if (committed == null) {
            committed = new IngestionCommitService.CommitResult(batch.size(), batch.size(), 0, 0);
        }
        int accepted = committed.acknowledged();
        for (IngestEventNormalizer.NormalizedEvent event : batch) {
            bump(perCollector, event.collector(), 1, 0, 0, 0, 0, 0);
            if (event.sourceId() != null) bump(perSource, event.sourceId(), 1, 0, 0, 0, 0, 0);
        }
        int forwarded = forwardHttp ? forwardForDebug(batch) : 0;
        int credited = Math.min(forwarded, batch.size());
        for (int index = 0; index < credited; index++) {
            bump(perCollector, batch.get(index).collector(), 0, 0, 1, 0, 0, 0);
            String sourceId = batch.get(index).sourceId();
            if (sourceId != null) bump(perSource, sourceId, 0, 0, 1, 0, 0, 0);
        }
        batch.clear();
        return new FlushResult(accepted, committed.created(), committed.duplicates(), forwarded);
    }

    private int forwardForDebug(List<IngestEventNormalizer.NormalizedEvent> batch) {
        StringBuilder ndjson = new StringBuilder();
        try {
            for (var event : batch) {
                ndjson.append(MAPPER.writeValueAsString(event.payload())).append('\n');
            }
        } catch (JsonProcessingException serializationFailure) {
            log.warn("Debug HTTP forwarding skipped because the normalized batch cannot be serialized: {}",
                    serializationFailure.getOriginalMessage());
            return 0;
        }
        ServiceCall call;
        try {
            call = detectClient.ingestBulk(ndjson.toString());
        } catch (RuntimeException forwardingFailure) {
            log.warn("Debug HTTP forwarding failed after durable ingest: {}", forwardingFailure.getMessage());
            return 0;
        }
        if (call == null || !call.ok()) {
            log.warn("Debug HTTP forwarding to Detection failed: {}",
                    call == null ? "no service result" : call.failureReason());
            return 0;
        }
        if (call.body() == null || call.body().isBlank()) return 0;
        try {
            // detect-web /ingest/bulk now wraps its payload in the ApiResult envelope.
            return Math.max(0, MAPPER.readTree(call.body()).path("data").path("accepted").asInt(0));
        } catch (JsonProcessingException invalidResponse) {
            log.warn("Detection debug forwarding returned invalid JSON: {}",
                    invalidResponse.getOriginalMessage());
            return 0;
        }
    }

    private Map<String, Object> result(int accepted, int created, int duplicates, int skipped,
                                       int parseFailed, int quarantined, int forwarded,
                                       Map<String, long[]> perCollector, String defaultCollector) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("accepted", accepted);
        result.put("created", created);
        result.put("duplicates", duplicates);
        result.put("skipped", skipped);
        result.put("parseFailed", parseFailed);
        result.put("quarantined", quarantined);
        result.put("persisted", accepted);
        result.put("forwarded", forwarded);
        result.put("acknowledged", accepted + quarantined);
        result.put("queueLoad", null);
        result.put("queueLoadMeasured", false);
        double total = accepted + skipped + parseFailed;
        result.put("parseFailureRate", total == 0 ? 0.0
                : Math.round(parseFailed * 1000.0 / total) / 10.0);
        if (defaultCollector != null) {
            Object rate = monitor.runtime(defaultCollector, true).get("eps1m");
            if (rate instanceof Number number) {
                eps.set(number.doubleValue());
                result.put("eps1m", number.doubleValue());
            }
        }
        result.put("collectors", perCollector.keySet());
        return result;
    }

    private static Map<String, Object> emptyResult() {
        return Map.of(
                "accepted", 0,
                "created", 0,
                "duplicates", 0,
                "acknowledged", 0,
                "skipped", 0,
                "parseFailed", 0,
                "quarantined", 0,
                "persisted", 0,
                "queueLoadMeasured", false,
                "forwarded", 0
        );
    }

    private static void bump(Map<String, long[]> counters, String collector,
                             long accepted, long skipped, long forwarded, long bytes,
                             long parseFailed, long quarantined) {
        String key = collector == null || collector.isBlank() ? "unknown" : collector;
        long[] values = counters.computeIfAbsent(key, ignored -> new long[6]);
        values[0] += accepted;
        values[1] += skipped;
        values[2] += forwarded;
        values[3] += bytes;
        values[4] += parseFailed;
        values[5] += quarantined;
    }

    private void recordMetrics(int accepted, int skipped, int parseFailed, int quarantined, int forwarded,
                               Map<String, long[]> perCollector, Map<String, long[]> perSource) {
        perCollector.forEach((collector, values) -> monitor.record(
                collector, (int) values[0], (int) values[1], (int) values[4],
                (int) values[5], (int) values[2], values[3]));
        perSource.forEach((sourceId, values) -> monitor.recordSource(
                sourceId, (int) values[0], (int) values[1], (int) values[4],
                (int) values[5], (int) values[2], values[3]));
        acceptedCounter.increment(accepted);
        skippedCounter.increment(skipped);
        parseFailedCounter.increment(parseFailed);
        quarantinedCounter.increment(quarantined);
        forwardedCounter.increment(forwarded);
    }

    private void recordMetricsAfterCommit(int accepted, int skipped, int parseFailed, int quarantined,
                                          int forwarded, Map<String, long[]> perCollector, Map<String, long[]> perSource) {
        Map<String, long[]> snapshot = new LinkedHashMap<>();
        perCollector.forEach((collector, values) -> snapshot.put(collector, values.clone()));
        Map<String, long[]> sourceSnapshot = new LinkedHashMap<>();
        perSource.forEach((sourceId, values) -> sourceSnapshot.put(sourceId, values.clone()));
        Runnable record = () -> recordMetrics(accepted, skipped, parseFailed, quarantined,
                forwarded, snapshot, sourceSnapshot);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    record.run();
                }
            });
        } else {
            record.run();
        }
    }

    /** A failed request did not durably accept or quarantine any row. */
    private void recordRolledBackMetrics(int skipped, int parseFailed,
                                         Map<String, long[]> perCollector, Map<String, long[]> perSource) {
        Map<String, long[]> rejected = new LinkedHashMap<>();
        perCollector.forEach((collector, values) -> rejected.put(collector,
                new long[]{0, values[1], 0, values[3], values[4], 0}));
        Map<String, long[]> sourceRejected = new LinkedHashMap<>();
        perSource.forEach((sourceId, values) -> sourceRejected.put(sourceId,
                new long[]{0, values[1], 0, values[3], values[4], 0}));
        recordMetrics(0, skipped, parseFailed, 0, 0, rejected, sourceRejected);
    }

    private record FlushResult(int accepted, int created, int duplicates, int forwarded) {
    }

    private static final class PersistenceFailure extends RuntimeException {
        private PersistenceFailure(RuntimeException cause) {
            super(cause);
        }
    }
}
