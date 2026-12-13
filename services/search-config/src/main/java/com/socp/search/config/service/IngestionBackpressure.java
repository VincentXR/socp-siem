package com.socp.search.config.service;

import com.socp.platform.error.exception.ApiException;
import com.socp.platform.tenant.persistence.TenantSystemJob;
import com.socp.search.config.config.IngestRuntimeProperties;
import com.socp.search.config.config.SearchRuntimeRole;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded ingest admission based on the durable publication backlog.
 *
 * <p>Sampling is independent of the outbox publisher so the API and worker
 * roles keep the same view when deployed as separate processes. A failed
 * sample fails open: a metrics query problem must not become an ingest outage.
 * The event path remains at-least-once; rejecting new ingress never drops an
 * already committed event.</p>
 */
@Component
@SearchRuntimeRole(SearchRuntimeRole.Role.API)
public class IngestionBackpressure {

    private static final Logger log = LoggerFactory.getLogger(IngestionBackpressure.class);
    static final String PENDING_COUNT_SQL =
            "select count(*) from t_ingestion_outbox "
                    + "where coalesce(status,'') <> 'PUBLISHED' and status = 'PENDING'";

    private final JdbcTemplate jdbc;
    private final long limit;
    private final AtomicLong pending = new AtomicLong();
    /** Last successful sample; null until the sampler has run once. */
    private volatile Long sampledPending;
    private final Counter rejected;

    public IngestionBackpressure(JdbcTemplate jdbc, IngestRuntimeProperties properties,
                                 MeterRegistry meterRegistry) {
        this.jdbc = jdbc;
        this.limit = Math.max(0, properties.getBackpressure().getPendingLimit());
        this.rejected = Counter.builder("socp_ingest_backpressure_rejected_total")
                .register(meterRegistry);
        Gauge.builder("socp_ingest_backpressure_pending", pending, AtomicLong::get)
                .register(meterRegistry);
    }

    /**
     * Samples the active pending backlog on a seconds-scale interval using the
     * V21 active partial-index predicate so retained history is skipped.
     * Rejection may lag the bound by up to one sample interval.
     */
    @Scheduled(fixedDelayString = "${socp.ingest.backpressure.sample-interval-ms:5000}",
            initialDelayString = "${socp.ingest.backpressure.sample-interval-ms:5000}")
    @TenantSystemJob
    void sample() {
        try {
            Long count = jdbc.queryForObject(PENDING_COUNT_SQL, Long.class);
            long value = count == null ? 0L : count;
            pending.set(value);
            sampledPending = value;
        } catch (RuntimeException failure) {
            pending.set(0);
            log.warn("Ingest backlog sample deferred: {}", failure.toString());
        }
    }

    /** The last successful backlog sample, or {@code null} before the first one. */
    public Long lastSampledPending() {
        return sampledPending;
    }

    /** Rejects new ingress while the durable backlog is at or above the bound. */
    public void check() {
        if (limit <= 0) return;
        long current = pending.get();
        if (current >= limit) {
            rejected.increment();
            throw new ApiException(503,
                    "ingest backlog " + current + " exceeds pending limit " + limit);
        }
    }
}
