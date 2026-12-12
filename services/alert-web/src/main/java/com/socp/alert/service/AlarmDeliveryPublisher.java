package com.socp.alert.service;

import com.socp.platform.data.outbox.OutboxRetryPolicy;
import com.socp.platform.data.outbox.OutboxDeliveryExecutor;

import com.socp.alert.config.AlertDeliveryProperties;
import com.socp.alert.domain.Alarm;
import com.socp.alert.domain.AlarmDelivery;
import com.socp.alert.domain.AlarmDeliveryDestination;
import com.socp.alert.persistence.repository.AlarmDeliveryRepository;


import com.socp.platform.client.service.IncidentClient;
import com.socp.platform.client.service.NotifyClient;
import com.socp.platform.client.http.ServiceCall;
import com.socp.platform.client.service.SoarClient;
import com.socp.platform.obs.trace.TracePropagation;
import com.socp.platform.tenant.context.TenantContext;
import com.socp.platform.tenant.persistence.TenantSystemJob;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Component
public class AlarmDeliveryPublisher {

    private static final Logger log = LoggerFactory.getLogger(AlarmDeliveryPublisher.class);
    private static final int MAX_ERROR_LENGTH = 1024;
    private static final int DEFAULT_MAX_ATTEMPTS = 12;
    private static final long DEFAULT_RETENTION_MS = Duration.ofDays(30).toMillis();
    private static final Duration DISCARDED_RETENTION = Duration.ofDays(30);
    private static final int DEFAULT_MAX_DRAIN_ROUNDS = 64;
    private static final long DEFAULT_MAX_DRAIN_DURATION_MS = 2_000L;
    private static final int DEFAULT_CLEANUP_BATCH_SIZE = 1_000;
    private static final int DEFAULT_CLEANUP_MAX_BATCHES = 10;
    private static final Duration MAINTENANCE_INTERVAL = Duration.ofSeconds(30);

    private final AlarmDeliveryRepository repository;
    private final CkReporter ckReporter;
    private final NotifyClient notifyClient;
    private final IncidentClient incidentClient;
    private final SoarClient soarClient;
    private final AlertPerformanceMetrics performanceMetrics;
    private final OutboxDeliveryExecutor executor;
    private final int cohortSize;
    private final java.util.concurrent.Semaphore cohortPermits;
    private final ExecutorService cohortExecutor;
    private AlarmDeliveryBatchService batchService;
    private final ExecutorService triggerExecutor;
    private final int maxAttempts;
    private final long retentionMs;
    private final int maxDrainRounds;
    private final long maxDrainDurationNanos;
    private final int cleanupBatchSize;
    private final int cleanupMaxBatches;
    private volatile Instant nextRecoveryAt = Instant.EPOCH;
    private volatile Instant nextExhaustionAt = Instant.EPOCH;

    @Autowired
    public AlarmDeliveryPublisher(AlarmDeliveryRepository repository, CkReporter ckReporter,
                                  NotifyClient notifyClient, IncidentClient incidentClient,
                                  SoarClient soarClient, AlertPerformanceMetrics performanceMetrics,
                                  AlertDeliveryProperties properties, AlarmDeliveryBatchService batchService) {
        this(repository, ckReporter, notifyClient, incidentClient, soarClient, performanceMetrics, properties);
        this.batchService = java.util.Objects.requireNonNull(batchService);
    }

    /** Compatibility constructor for callers without the Spring transaction proxy. */
    public AlarmDeliveryPublisher(AlarmDeliveryRepository repository, CkReporter ckReporter,
                                  NotifyClient notifyClient, IncidentClient incidentClient,
                                  SoarClient soarClient, AlertPerformanceMetrics performanceMetrics,
                                  AlertDeliveryProperties properties) {
        this(repository, ckReporter, notifyClient, incidentClient, soarClient, performanceMetrics,
                properties.getConcurrency(), properties.getMaxAttempts(), properties.getRetentionMs(),
                properties.getMaxDrainRounds(), properties.getMaxDrainDurationMs(),
                properties.getCleanupBatchSize(), properties.getCleanupMaxBatches());
    }

    public AlarmDeliveryPublisher(AlarmDeliveryRepository repository, CkReporter ckReporter,
                                  NotifyClient notifyClient, IncidentClient incidentClient,
                                  SoarClient soarClient, AlertPerformanceMetrics performanceMetrics,
                                  int concurrency, int maxAttempts, long retentionMs) {
        this(repository, ckReporter, notifyClient, incidentClient, soarClient, performanceMetrics,
                concurrency, maxAttempts, retentionMs,
                DEFAULT_MAX_DRAIN_ROUNDS, DEFAULT_MAX_DRAIN_DURATION_MS,
                DEFAULT_CLEANUP_BATCH_SIZE, DEFAULT_CLEANUP_MAX_BATCHES);
    }

    public AlarmDeliveryPublisher(AlarmDeliveryRepository repository, CkReporter ckReporter,
                                  NotifyClient notifyClient, IncidentClient incidentClient,
                                  SoarClient soarClient, AlertPerformanceMetrics performanceMetrics,
                                  int concurrency, int maxAttempts, long retentionMs,
                                  int maxDrainRounds, long maxDrainDurationMs) {
        this(repository, ckReporter, notifyClient, incidentClient, soarClient, performanceMetrics,
                concurrency, maxAttempts, retentionMs,
                maxDrainRounds, maxDrainDurationMs,
                DEFAULT_CLEANUP_BATCH_SIZE, DEFAULT_CLEANUP_MAX_BATCHES);
    }

    public AlarmDeliveryPublisher(AlarmDeliveryRepository repository, CkReporter ckReporter,
                                  NotifyClient notifyClient, IncidentClient incidentClient,
                                  SoarClient soarClient, AlertPerformanceMetrics performanceMetrics,
                                  int concurrency, int maxAttempts, long retentionMs,
                                  int maxDrainRounds, long maxDrainDurationMs,
                                  int cleanupBatchSize, int cleanupMaxBatches) {
        this.repository = repository;
        this.ckReporter = ckReporter;
        this.notifyClient = notifyClient;
        this.incidentClient = incidentClient;
        this.soarClient = soarClient;
        this.performanceMetrics = performanceMetrics;
        int bounded = Math.max(1, Math.min(32, concurrency));
        int cohorts = Math.min(2, bounded);
        this.cohortSize = Math.max(1, bounded / cohorts);
        this.cohortPermits = new java.util.concurrent.Semaphore(cohorts);
        this.cohortExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("alarm-delivery-cohort-", 0).factory());
        this.executor = new OutboxDeliveryExecutor("alarm-delivery-", bounded);
        this.triggerExecutor = Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("alarm-delivery-trigger-", 0).factory());
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retentionMs = Math.max(Duration.ofMinutes(1).toMillis(), retentionMs);
        this.maxDrainRounds = Math.max(1, Math.min(1_000, maxDrainRounds));
        this.maxDrainDurationNanos = Duration.ofMillis(
                Math.max(10L, Math.min(60_000L, maxDrainDurationMs))).toNanos();
        this.cleanupBatchSize = Math.max(1, Math.min(10_000, cleanupBatchSize));
        this.cleanupMaxBatches = Math.max(1, Math.min(100, cleanupMaxBatches));
    }

    private final java.util.concurrent.atomic.AtomicBoolean activeDrain = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean activeTrigger = new java.util.concurrent.atomic.AtomicBoolean(false);

    AlarmDeliveryPublisher(AlarmDeliveryRepository repository, CkReporter ckReporter,
                           NotifyClient notifyClient, IncidentClient incidentClient, SoarClient soarClient) {
        this(repository, ckReporter, notifyClient, incidentClient, soarClient,
                null, 1, DEFAULT_MAX_ATTEMPTS, DEFAULT_RETENTION_MS);
    }

    /** Triggers an immediate asynchronous downstream delivery cycle on transaction commit. */
    public void triggerAsync() {
        if (activeTrigger.compareAndSet(false, true)) {
            triggerExecutor.execute(() -> {
                try {
                    // Keep the executor path explicit: direct self-invocation
                    // does not pass through the scheduled-job system scope.
                    TenantContext.runAsSystem(this::publish);
                } finally {
                    activeTrigger.set(false);
                }
            });
        }
    }

    @Scheduled(fixedDelayString = "${socp.alert.delivery.poll-interval-ms:1000}",
            initialDelayString = "${socp.alert.delivery.initial-delay-ms:1000}")
    @TenantSystemJob
    public void publish() {
        if (!activeDrain.compareAndSet(false, true)) return;
        long started = System.nanoTime();
        int rounds = 0;
        try {
            Instant now = Instant.now();
            recoverStaleIfDue(now);
            int exhausted = markExhaustedIfDue(now);
            if (exhausted > 0) {
                log.error("Alarm deliveries moved to DEAD after retry limit count={}", exhausted);
                lifecycle("dead", exhausted);
            }
            while (rounds < maxDrainRounds && System.nanoTime() - started < maxDrainDurationNanos) {
                now = Instant.now();
                List<AlarmDelivery> pending = repository
                        .findDueBatch("PENDING", now);
                if (pending.isEmpty()) break;
                rounds++;
                if (batchService == null) {
                    executor.deliver(pending, started + maxDrainDurationNanos, this::deliver);
                } else {
                    deliverCohorts(pending, started + maxDrainDurationNanos);
                }
                if (pending.size() < 100) break;
            }
        } catch (RuntimeException failure) {
            log.warn("Alarm delivery scan failed; next scan will retry: {}", failure.toString());
        } finally {
            activeDrain.set(false);
            if (performanceMetrics != null) {
                performanceMetrics.outboxDrain("alarm_delivery", rounds, System.nanoTime() - started);
            }
        }
    }

    /** Aggregate history independently of event-triggered delivery work. */
    @Scheduled(fixedDelay = 30_000, initialDelay = 5_000)
    @TenantSystemJob
    public void refreshBacklog() {
        if (performanceMetrics == null) return;
        try {
            performanceMetrics.outboxBacklog("alarm_delivery",
                    repository.countByStatus("PENDING"),
                    repository.findOldestCreatedAtByStatus("PENDING"),
                    repository.countByStatus("DEAD"),
                    repository.findOldestUpdatedAtByStatus("DEAD"));
        } catch (RuntimeException failure) {
            log.warn("Alarm delivery backlog metrics deferred: {}", failure.toString());
        }
    }

    private void recoverStaleIfDue(Instant now) {
        if (now.isBefore(nextRecoveryAt)) return;
        int recovered = repository.recoverStaleBatch(now.minus(Duration.ofMinutes(2)), now, 100);
        if (recovered > 0) {
            log.warn("Recovered stale alarm deliveries count={}", recovered);
            lifecycle("recovered", recovered);
        }
        nextRecoveryAt = now.plus(MAINTENANCE_INTERVAL);
    }

    private int markExhaustedIfDue(Instant now) {
        if (now.isBefore(nextExhaustionAt)) return 0;
        int exhausted = repository.markExhaustedBatch(maxAttempts, "retry limit reached", now, 100);
        nextExhaustionAt = now.plus(MAINTENANCE_INTERVAL);
        return exhausted;
    }

    private static final int CLICKHOUSE_BATCH_SIZE = 32;

    private record CohortWork(String tenant, List<AlarmDelivery> rows, boolean clickhouseBatch) { }

    private void deliverCohorts(List<AlarmDelivery> pending, long deadline) {
        var clickhouseByTenant = new java.util.LinkedHashMap<String, java.util.List<AlarmDelivery>>();
        var other = new java.util.ArrayList<AlarmDelivery>(pending.size());
        for (AlarmDelivery row : pending) {
            if (AlarmDeliveryDestination.CLICKHOUSE.name().equals(row.getDestination())) {
                clickhouseByTenant.computeIfAbsent(row.getTenantId(), ignored -> new java.util.ArrayList<>()).add(row);
            } else {
                other.add(row);
            }
        }
        var clickhouseCohorts = new java.util.ArrayList<CohortWork>();
        for (var entry : clickhouseByTenant.entrySet()) {
            String tenant = entry.getKey();
            List<AlarmDelivery> rows = entry.getValue();
            for (int start = 0; start < rows.size(); start += CLICKHOUSE_BATCH_SIZE) {
                int end = Math.min(rows.size(), start + CLICKHOUSE_BATCH_SIZE);
                clickhouseCohorts.add(new CohortWork(tenant, List.copyOf(rows.subList(start, end)), true));
            }
        }
        var otherCohorts = new java.util.ArrayList<CohortWork>();
        for (int start = 0; start < other.size();) {
            String tenant = other.get(start).getTenantId();
            int end = start + 1;
            while (end < other.size() && end - start < cohortSize
                    && tenant.equals(other.get(end).getTenantId())) end++;
            otherCohorts.add(new CohortWork(tenant, List.copyOf(other.subList(start, end)), false));
            start = end;
        }
        // Interleave non-ClickHouse and ClickHouse cohorts so slow ClickHouse
        // batches cannot occupy all cohort permits and starve other destinations.
        var schedule = new java.util.ArrayList<CohortWork>(otherCohorts.size() + clickhouseCohorts.size());
        int otherIdx = 0;
        int ckIdx = 0;
        while (otherIdx < otherCohorts.size() || ckIdx < clickhouseCohorts.size()) {
            if (otherIdx < otherCohorts.size()) schedule.add(otherCohorts.get(otherIdx++));
            if (ckIdx < clickhouseCohorts.size()) schedule.add(clickhouseCohorts.get(ckIdx++));
        }
        var completions = new java.util.ArrayList<java.util.concurrent.CompletableFuture<Void>>();
        try {
            for (CohortWork work : schedule) {
                if (!submitCohort(completions, work.tenant(), work.rows(), deadline, work.clickhouseBatch())) {
                    return;
                }
            }
        } finally {
            java.util.concurrent.CompletableFuture.allOf(
                    completions.toArray(java.util.concurrent.CompletableFuture[]::new)).join();
        }
    }

    private boolean submitCohort(List<java.util.concurrent.CompletableFuture<Void>> completions,
                                 String tenant, List<AlarmDelivery> cohort, long deadline, boolean clickhouseBatch) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) return false;
        try {
            if (!cohortPermits.tryAcquire(remaining, java.util.concurrent.TimeUnit.NANOSECONDS)) return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        try {
            completions.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                try (var ignored = TenantContext.open(tenant)) {
                    if (clickhouseBatch && cohort.size() > 1) {
                        executor.deliverClaimedSingleCallBatch(cohort, deadline,
                                candidates -> batchService.claim(candidates, maxAttempts),
                                this::dispatchClickHouseCohort, this::acknowledgeCohort);
                    } else {
                        executor.deliverClaimedBatch(cohort, deadline,
                                candidates -> batchService.claim(candidates, maxAttempts),
                                this::dispatchClaimed, this::acknowledgeCohort);
                    }
                } finally { cohortPermits.release(); }
            }, cohortExecutor));
            return true;
        } catch (RuntimeException rejected) {
            cohortPermits.release();
            throw rejected;
        }
    }

    private List<AlarmDeliveryBatchService.Outcome> dispatchClickHouseCohort(
            List<AlarmDeliveryBatchService.Claim> claimed) {
        if (claimed.size() == 1) return List.of(dispatchClaimed(claimed.getFirst()));
        var outcomes = new java.util.ArrayList<AlarmDeliveryBatchService.Outcome>(claimed.size());
        var validClaims = new java.util.ArrayList<AlarmDeliveryBatchService.Claim>(claimed.size());
        var validAlarms = new java.util.ArrayList<Alarm>(claimed.size());
        for (var claim : claimed) {
            try {
                Map<String, Object> payload = AlarmPayloadCodec.read(claim.delivery().getPayload());
                validAlarms.add(AlarmPayloadCodec.toAlarm(payload));
                validClaims.add(claim);
            } catch (Exception failure) {
                outcomes.add(new AlarmDeliveryBatchService.Outcome(claim, false, false,
                        "invalid ClickHouse payload: " + failure.getMessage()));
            }
        }
        if (validAlarms.isEmpty()) return outcomes;
        boolean delivered;
        String error = null;
        try {
            delivered = ckReporter.reportAlarmsAndAwait(validAlarms);
            if (!delivered) error = "ClickHouse rejected alarm";
        } catch (RuntimeException failure) {
            delivered = false;
            error = failure.getClass().getSimpleName() + ": " + failure.getMessage();
        }
        for (var claim : validClaims) {
            outcomes.add(new AlarmDeliveryBatchService.Outcome(claim, delivered, !delivered, error));
        }
        return outcomes;
    }

    private void acknowledgeCohort(List<AlarmDeliveryBatchService.Outcome> outcomes) {
        var receipt = batchService.acknowledge(outcomes, maxAttempts);
        if (receipt.dead() > 0) {
            lifecycle("dead", receipt.dead());
            log.error("Alarm delivery batch exhausted or rejected count={}", receipt.dead());
        }
        if (receipt.retry() > 0) {
            lifecycle("retry", receipt.retry());
            log.warn("Alarm delivery batch scheduled retries count={}", receipt.retry());
        }
        if (receipt.stale() > 0) log.warn("Alarm delivery batch ownership changed count={}", receipt.stale());
    }

    private AlarmDeliveryBatchService.Outcome dispatchClaimed(AlarmDeliveryBatchService.Claim claim) {
        var delivery = claim.delivery();
        String previousTrace = MDC.get("traceId");
        try (var ignored = TenantContext.open(delivery.getTenantId());
             var traceScope = TracePropagation.contextFrom(delivery.getTraceparent()).makeCurrent()) {
            if (delivery.getTraceId() != null) MDC.put("traceId", delivery.getTraceId());
            DeliveryResult result = dispatch(delivery);
            return new AlarmDeliveryBatchService.Outcome(claim, result.delivered(), result.retryable(), result.error());
        } catch (RuntimeException failure) {
            return new AlarmDeliveryBatchService.Outcome(claim, false, true,
                    failure.getClass().getSimpleName() + ": " + failure.getMessage());
        } finally {
            if (previousTrace == null) MDC.remove("traceId");
            else MDC.put("traceId", previousTrace);
        }
    }

    private void deliver(AlarmDelivery delivery) {
        String token = java.util.UUID.randomUUID().toString();
        String previousTrace = MDC.get("traceId");
        try (TenantContext.Scope ignored = TenantContext.open(delivery.getTenantId());
             var traceScope = TracePropagation.contextFrom(delivery.getTraceparent()).makeCurrent()) {
            boolean claimed = false;
            try {
                Instant now = Instant.now();
                if (repository.claim(delivery.getId(), now, maxAttempts, delivery.getAttempts(), token) != 1) return;
                claimed = true;
                if (delivery.getTraceId() != null) MDC.put("traceId", delivery.getTraceId());
                DeliveryResult result = dispatch(delivery);
                if (result.delivered()) {
                    if (repository.markDelivered(delivery.getId(), Instant.now(), token) != 1) {
                        log.warn("Alarm delivery state changed before acknowledgement id={}", delivery.getId());
                    }
                } else if (!result.retryable()) {
                    markTerminalFailure(delivery, token, result.error());
                } else {
                    scheduleRetry(delivery, token, result.error());
                }
            } catch (RuntimeException failure) {
                if (claimed) scheduleRetry(delivery, token, failure.getClass().getSimpleName() + ": " + failure.getMessage());
            }
        } finally {
            if (previousTrace == null) MDC.remove("traceId");
            else MDC.put("traceId", previousTrace);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private AlarmEnrichmentService enrichmentService;

    private DeliveryResult dispatch(AlarmDelivery delivery) {
        AlarmDeliveryDestination destination = AlarmDeliveryDestination.valueOf(delivery.getDestination());
        if (destination == AlarmDeliveryDestination.ENRICHMENT) {
            enrichmentService.enrichDurably(delivery.getTenantId(), delivery.getAlarmId());
            return DeliveryResult.success();
        }
        if (destination == AlarmDeliveryDestination.CLICKHOUSE) {
            Map<String, Object> payload;
            try {
                payload = AlarmPayloadCodec.read(delivery.getPayload());
            } catch (Exception failure) {
                return DeliveryResult.terminalFailure("invalid ClickHouse payload: " + failure.getMessage());
            }
            return ckReporter.reportAlarmAndAwait(AlarmPayloadCodec.toAlarm(payload))
                    ? DeliveryResult.success() : DeliveryResult.retryableFailure("ClickHouse rejected alarm");
        }
        ServiceCall call = switch (destination) {
            case NOTIFY -> notifyClient.notifyAlert(delivery.getPayload());
            case INCIDENT -> incidentClient.createFromAlarm(delivery.getPayload());
            case SOAR, SOAR_ENRICHED -> soarClient.evaluate(delivery.getPayload());
            case CLICKHOUSE, ENRICHMENT -> throw new IllegalStateException("unreachable destination");
        };
        if (call == null) return DeliveryResult.retryableFailure(destination + " returned no result");
        return call.ok()
                ? DeliveryResult.success()
                : new DeliveryResult(false, call.retryable(), call.failureReason());
    }

    private void markTerminalFailure(AlarmDelivery delivery, String token, String error) {
        Instant now = Instant.now();
        String boundedError = OutboxRetryPolicy.truncate(error, MAX_ERROR_LENGTH);
        try {
            if (repository.markDead(delivery.getId(), boundedError, now, token) == 1) {
                log.error("Alarm delivery rejected permanently alarmId={} destination={} reason={}",
                        delivery.getAlarmId(), delivery.getDestination(), boundedError);
                lifecycle("dead", 1);
            }
        } catch (RuntimeException stateFailure) {
            // The claim stays PROCESSING and stale-claim recovery will safely retry the state transition.
            log.warn("Alarm delivery terminal state update deferred id={}: {}",
                    delivery.getId(), stateFailure.getMessage());
        }
    }

    private void scheduleRetry(AlarmDelivery delivery, String token, String error) {
        Instant now = Instant.now();
        var decision = OutboxRetryPolicy.afterClaim(
                delivery.getAttempts() + 1, maxAttempts, now, error, 900);
        try {
            if (decision.exhausted()) {
                if (repository.markDead(delivery.getId(), decision.error(), now, token) == 1) {
                    log.error("Alarm delivery moved to DEAD alarmId={} destination={} attempts={} reason={}",
                            delivery.getAlarmId(), delivery.getDestination(),
                            decision.attempts(), decision.error());
                    lifecycle("dead", 1);
                }
                return;
            }
            if (repository.scheduleRetry(delivery.getId(), decision.nextAttemptAt(), decision.error(), now, token) == 1) {
                log.warn("Alarm delivery retry scheduled alarmId={} destination={} attempts={} next={} reason={}",
                        delivery.getAlarmId(), delivery.getDestination(), decision.attempts(),
                        decision.nextAttemptAt(), decision.error());
                lifecycle("retry", 1);
            }
        } catch (RuntimeException stateFailure) {
            // The claim stays PROCESSING and will be recovered safely if this write failed.
            log.warn("Alarm delivery retry state update deferred id={}: {}",
                    delivery.getId(), stateFailure.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${socp.alert.delivery.cleanup-interval-ms:3600000}",
            initialDelayString = "${socp.alert.delivery.cleanup-initial-delay-ms:60000}")
    @TenantSystemJob
    void cleanupDelivered() {
        try {
            int removed = 0;
            Instant cutoff = Instant.now().minusMillis(retentionMs);
            for (int batch = 0; batch < cleanupMaxBatches; batch++) {
                int deleted = repository.deleteDeliveredBatchBefore(cutoff, cleanupBatchSize);
                removed += deleted;
                if (deleted < cleanupBatchSize) break;
            }
            if (removed > 0) {
                log.info("Removed retained alarm delivery rows count={}", removed);
                lifecycle("cleaned", removed);
            }
            int discarded = 0;
            Instant discardedCutoff = Instant.now().minus(DISCARDED_RETENTION);
            for (int batch = 0; batch < cleanupMaxBatches; batch++) {
                int deleted = repository.deleteDiscardedBatchBefore(discardedCutoff, cleanupBatchSize);
                discarded += deleted;
                if (deleted < cleanupBatchSize) break;
            }
            if (discarded > 0) {
                log.info("Removed explicitly discarded alarm delivery rows count={}", discarded);
                lifecycle("discarded_cleaned", discarded);
            }
        } catch (RuntimeException failure) {
            log.warn("Alarm delivery retention cleanup deferred: {}", failure.getMessage());
        }
    }

    private void lifecycle(String outcome, int count) {
        if (performanceMetrics != null) performanceMetrics.outboxLifecycle("alarm_delivery", outcome, count);
    }

    @PreDestroy
    void stop() {
        triggerExecutor.shutdownNow();
        cohortExecutor.shutdownNow();
        executor.close();
    }

    private record DeliveryResult(boolean delivered, boolean retryable, String error) {
        static DeliveryResult success() { return new DeliveryResult(true, false, null); }
        static DeliveryResult retryableFailure(String error) { return new DeliveryResult(false, true, error); }
        static DeliveryResult terminalFailure(String error) { return new DeliveryResult(false, false, error); }
    }
}
