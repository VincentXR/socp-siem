package com.socp.search.config.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed ingest pipeline, monitor, and outbox runtime settings. */
@ConfigurationProperties(prefix = "socp.ingest")
public class IngestRuntimeProperties {

    private boolean forwardHttp;
    private final Monitor monitor = new Monitor();
    private final Outbox outbox = new Outbox();
    private final Quarantine quarantine = new Quarantine();
    private final Backpressure backpressure = new Backpressure();

    public boolean isForwardHttp() { return forwardHttp; }
    public void setForwardHttp(boolean forwardHttp) { this.forwardHttp = forwardHttp; }
    public Monitor getMonitor() { return monitor; }
    public Outbox getOutbox() { return outbox; }
    public Quarantine getQuarantine() { return quarantine; }
    public Backpressure getBackpressure() { return backpressure; }

    public static class Backpressure {
        /** 0 disables admission control; the default is a wide safety net. */
        private long pendingLimit = 100_000L;

        public long getPendingLimit() { return pendingLimit; }
        public void setPendingLimit(long pendingLimit) { this.pendingLimit = pendingLimit; }
    }

    public static class Monitor {
        private long idleTtlMs = 86_400_000L;
        private int maxEntries = 10_000;

        public long getIdleTtlMs() { return idleTtlMs; }
        public void setIdleTtlMs(long idleTtlMs) { this.idleTtlMs = idleTtlMs; }
        public int getMaxEntries() { return maxEntries; }
        public void setMaxEntries(int maxEntries) { this.maxEntries = maxEntries; }
    }

    public static class Outbox {
        private int deliveryConcurrency = 8;
        private int cohortConcurrency = 4;
        private int maxAttempts = 12;
        private long retentionMs = 2_592_000_000L;
        private int cleanupBatchSize = 1_000;
        private int cleanupMaxBatches = 10;
        private int maxDrainRounds = 256;
        private long maxDrainDurationMs = 2_000L;
        private long backlogMetricsIntervalMs = 5_000L;

        public int getDeliveryConcurrency() { return deliveryConcurrency; }
        public void setDeliveryConcurrency(int deliveryConcurrency) { this.deliveryConcurrency = deliveryConcurrency; }
        public int getCohortConcurrency() { return cohortConcurrency; }
        public void setCohortConcurrency(int cohortConcurrency) { this.cohortConcurrency = cohortConcurrency; }
        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int maxAttempts) { this.maxAttempts = maxAttempts; }
        public long getRetentionMs() { return retentionMs; }
        public void setRetentionMs(long retentionMs) { this.retentionMs = retentionMs; }
        public int getCleanupBatchSize() { return cleanupBatchSize; }
        public void setCleanupBatchSize(int cleanupBatchSize) { this.cleanupBatchSize = cleanupBatchSize; }
        public int getCleanupMaxBatches() { return cleanupMaxBatches; }
        public void setCleanupMaxBatches(int cleanupMaxBatches) { this.cleanupMaxBatches = cleanupMaxBatches; }
        public int getMaxDrainRounds() { return maxDrainRounds; }
        public void setMaxDrainRounds(int maxDrainRounds) { this.maxDrainRounds = maxDrainRounds; }
        public long getMaxDrainDurationMs() { return maxDrainDurationMs; }
        public void setMaxDrainDurationMs(long maxDrainDurationMs) { this.maxDrainDurationMs = maxDrainDurationMs; }
        public long getBacklogMetricsIntervalMs() { return backlogMetricsIntervalMs; }
        public void setBacklogMetricsIntervalMs(long backlogMetricsIntervalMs) {
            this.backlogMetricsIntervalMs = backlogMetricsIntervalMs;
        }
    }

    public static class Quarantine {
        private int maxRowsPerTenant = 10_000;
        private long retentionMs = 604_800_000L;
        private int cleanupBatchSize = 1_000;

        public int getMaxRowsPerTenant() { return maxRowsPerTenant; }
        public void setMaxRowsPerTenant(int maxRowsPerTenant) { this.maxRowsPerTenant = maxRowsPerTenant; }
        public long getRetentionMs() { return retentionMs; }
        public void setRetentionMs(long retentionMs) { this.retentionMs = retentionMs; }
        public int getCleanupBatchSize() { return cleanupBatchSize; }
        public void setCleanupBatchSize(int cleanupBatchSize) { this.cleanupBatchSize = cleanupBatchSize; }
    }
}
