package com.socp.search.config.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed Kafka transport settings shared by the search event producer and indexer. */
@ConfigurationProperties(prefix = "socp.kafka")
public class KafkaProperties {

    private String bootstrap = "localhost:9092";
    private String topic = "socp-events";
    private boolean enabled = true;
    /** Bounded local accumulation before a broker request; durability still waits for acks=all. */
    private int lingerMs = 0;
    private int batchSizeBytes = 65_536;

    public String getBootstrap() {
        return bootstrap;
    }

    public void setBootstrap(String bootstrap) {
        this.bootstrap = bootstrap;
    }

    public String getTopic() {
        return topic;
    }

    public void setTopic(String topic) {
        this.topic = topic;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getLingerMs() {
        return lingerMs;
    }

    public void setLingerMs(int lingerMs) {
        // Kafka requires delivery.timeout.ms >= request.timeout.ms + linger.ms.
        // Keep the accumulation window bounded so that invariant stays satisfiable.
        this.lingerMs = Math.max(0, Math.min(5_000, lingerMs));
    }

    public int getBatchSizeBytes() {
        return batchSizeBytes;
    }

    public void setBatchSizeBytes(int batchSizeBytes) {
        this.batchSizeBytes = Math.max(1, batchSizeBytes);
    }
}
