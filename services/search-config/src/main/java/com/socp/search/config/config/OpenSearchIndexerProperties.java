package com.socp.search.config.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed OpenSearch indexer runtime settings. */
@ConfigurationProperties(prefix = "socp.os-indexer")
public class OpenSearchIndexerProperties {

    private boolean enabled = true;
    private long retryBackoffMs = 1_000L;
    private int concurrency = 6;
    private int maxPollRecords = 1_000;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public long getRetryBackoffMs() { return retryBackoffMs; }
    public void setRetryBackoffMs(long retryBackoffMs) { this.retryBackoffMs = retryBackoffMs; }
    public int getConcurrency() { return concurrency; }
    public void setConcurrency(int concurrency) { this.concurrency = Math.max(1, Math.min(64, concurrency)); }
    public int getMaxPollRecords() { return maxPollRecords; }
    public void setMaxPollRecords(int maxPollRecords) { this.maxPollRecords = Math.max(1, Math.min(10_000, maxPollRecords)); }
}
