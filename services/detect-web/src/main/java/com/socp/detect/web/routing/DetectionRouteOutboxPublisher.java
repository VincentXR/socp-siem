package com.socp.detect.web.routing;

import com.socp.detect.web.config.DetectRuntimeRole;
import com.socp.detect.web.persistence.entity.DetectionRouteOutboxEntity;
import com.socp.detect.web.persistence.repository.DetectionRouteOutboxRepository;
import com.socp.platform.tenant.persistence.TenantSystemJob;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/** Durable publisher for route-outbox rows. Duplicate sends are safe by deliveryId. */
@Component
@DetectRuntimeRole(DetectRuntimeRole.Role.WORKER)
public class DetectionRouteOutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(DetectionRouteOutboxPublisher.class);
    private static final int RECOVERY_BATCH_SIZE = 100;
    private static final Duration MAINTENANCE_INTERVAL = Duration.ofSeconds(30);
    private static final long DRAIN_BUDGET_NANOS = Duration.ofSeconds(10).toNanos();
    private static final int MAX_DRAIN_ROUNDS = 64;
    private final DetectionRouteOutboxRepository repository;
    private final String bootstrap;
    private final boolean enabled;
    private final int maxAttempts;
    private final Duration publishedRetention;
    private final int cleanupBatchSize;
    private final int cleanupMaxBatches;
    private volatile KafkaProducer<String, String> producer;
    private volatile Instant nextRecoveryAt = Instant.EPOCH;

    public DetectionRouteOutboxPublisher(
            DetectionRouteOutboxRepository repository,
            @Value("${socp.kafka.bootstrap:localhost:9092}") String bootstrap,
            @Value("${socp.detect.routing.publisher-enabled:false}") boolean enabled,
            @Value("${socp.detect.routing.outbox-max-attempts:0}") int maxAttempts,
            @Value("${socp.detect.routing.published-retention:7d}") String publishedRetention,
            @Value("${socp.detect.routing.cleanup-batch-size:1000}") int cleanupBatchSize,
            @Value("${socp.detect.routing.cleanup-max-batches:10}") int cleanupMaxBatches) {
        this.repository = repository;
        this.bootstrap = bootstrap;
        this.enabled = enabled;
        // 0 means retry forever. Route publication must not become a silent loss.
        this.maxAttempts = Math.max(0, maxAttempts);
        this.publishedRetention = parseDuration(publishedRetention, Duration.ofDays(7));
        this.cleanupBatchSize = Math.max(1, Math.min(10_000, cleanupBatchSize));
        this.cleanupMaxBatches = Math.max(1, Math.min(100, cleanupMaxBatches));
    }

    @Scheduled(
            fixedDelayString = "${socp.detect.routing.outbox-poll-ms:250}",
            initialDelayString = "${socp.detect.routing.outbox-initial-delay-ms:250}")
    @TenantSystemJob
    public void publishDue() {
        if (!enabled) return;
        recoverStaleIfDue();
        long started = System.nanoTime();
        java.util.Set<String> attempted = new java.util.HashSet<>();
        for (int round = 0; round < MAX_DRAIN_ROUNDS
                && !Thread.currentThread().isInterrupted()
                && System.nanoTime() - started < DRAIN_BUDGET_NANOS; round++) {
            var heads = repository.findDueKeyHeads(Instant.now()).stream()
                    .filter(row -> attempted.add(row.getDeliveryId())).toList();
            if (heads.isEmpty()) break;
            // Continue to the next head even with only one active routing key.
            for (DetectionRouteOutboxEntity row : heads) {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() - started >= DRAIN_BUDGET_NANOS) break;
                int attemptLimit = maxAttempts == 0 ? Integer.MAX_VALUE : maxAttempts;
                Instant now = Instant.now();
                try {
                    if (repository.claim(row.getDeliveryId(), now, row.getAttempts(), attemptLimit) != 1) continue;
                } catch (DataIntegrityViolationException competingKeyOwner) {
                    // A concurrent replica won the unique processing-key lease after this
                    // scan's snapshot. Leave this row pending for the next polling cycle.
                    continue;
                }
                row.setAttempts(row.getAttempts() + 1);
                row.setStatus("PROCESSING");
                row.setUpdatedAt(now);
                publish(row);
            }
        }
    }

    private void publish(DetectionRouteOutboxEntity row) {
        try {
            ProducerRecord<String, String> record = new ProducerRecord<>(
                    row.getDeliveryTopic(), row.getRoutingKey(), row.getPayload());
            record.headers().add("socp-delivery-id",
                    row.getDeliveryId().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var metadata = producer().send(record).get(10, TimeUnit.SECONDS);
            markPublished(row, metadata.partition(), metadata.offset());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            markFailed(row, interrupted);
        } catch (Exception failure) {
            markFailed(row, failure);
        }
    }

    void markPublished(DetectionRouteOutboxEntity row, int partition, long offset) {
        if (repository.markPublished(row.getDeliveryId(), row.getAttempts(), partition, offset, Instant.now()) != 1) {
            log.warn("Route publish acknowledgement lost its claim deliveryId={} attempt={}",
                    row.getDeliveryId(), row.getAttempts());
        }
    }

    void markFailed(DetectionRouteOutboxEntity row, Exception failure) {
        Instant now = Instant.now();
        boolean exhausted = maxAttempts > 0 && row.getAttempts() >= maxAttempts;
        long backoff = Math.min(60_000L, 250L << Math.min(8, Math.max(0, row.getAttempts() - 1)));
        String detail = failure == null ? "unknown route publish failure"
                : failure.getClass().getSimpleName() + ": " + failure.getMessage();
        int changed = repository.markFailed(row.getDeliveryId(), row.getAttempts(), exhausted ? "DEAD" : "PENDING",
                exhausted ? now : now.plusMillis(backoff),
                detail.length() <= 1024 ? detail : detail.substring(0, 1024), now);
        if (changed == 1) {
            log.warn("Route publish failed deliveryId={} attempt={} exhausted={}",
                    row.getDeliveryId(), row.getAttempts(), exhausted);
        }
    }

    private void recoverStaleIfDue() {
        Instant now = Instant.now();
        if (now.isBefore(nextRecoveryAt)) return;
        recoverStale();
        nextRecoveryAt = now.plus(MAINTENANCE_INTERVAL);
    }

    void recoverStale() {
        Instant now = Instant.now();
        int limit = maxAttempts == 0 ? Integer.MAX_VALUE : maxAttempts;
        repository.recoverStaleBatch(now.minus(Duration.ofMinutes(2)), now, limit, RECOVERY_BATCH_SIZE);
        if (maxAttempts > 0) {
            repository.markExhaustedBatch(maxAttempts, now, RECOVERY_BATCH_SIZE);
        }
    }

    private KafkaProducer<String, String> producer() {
        KafkaProducer<String, String> current = producer;
        if (current != null) return current;
        synchronized (this) {
            if (producer == null) {
                Properties props = new Properties();
                props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
                props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
                props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
                props.put(ProducerConfig.ACKS_CONFIG, "all");
                props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
                props.put(ProducerConfig.RETRIES_CONFIG, Integer.MAX_VALUE);
                props.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
                props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30_000);
                // Kafka 4 defaults linger to 5ms; retain the prior immediate-send
                // policy and delivery >= request + linger within the 30s budget.
                props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 30_000);
                props.put(ProducerConfig.LINGER_MS_CONFIG, 0);
                props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 10_000);
                producer = new KafkaProducer<>(props);
            }
            return producer;
        }
    }

    @Scheduled(
            fixedDelayString = "${socp.detect.routing.cleanup-interval-ms:3600000}",
            initialDelayString = "${socp.detect.routing.cleanup-initial-delay-ms:60000}")
    @TenantSystemJob
    void cleanupPublished() {
        if (!enabled) return;
        Instant cutoff = Instant.now().minus(publishedRetention);
        for (int batch = 0; batch < cleanupMaxBatches; batch++) {
            int deleted = repository.deletePublishedBatchBefore(cutoff, cleanupBatchSize);
            if (deleted < cleanupBatchSize) break;
        }
    }

    private static Duration parseDuration(String raw, Duration fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        try {
            Duration parsed;
            if (value.startsWith("p")) parsed = Duration.parse(raw.trim().toUpperCase(java.util.Locale.ROOT));
            else if (value.endsWith("d")) parsed = Duration.ofDays(Long.parseLong(value.substring(0, value.length() - 1)));
            else if (value.endsWith("h")) parsed = Duration.ofHours(Long.parseLong(value.substring(0, value.length() - 1)));
            else if (value.endsWith("m")) parsed = Duration.ofMinutes(Long.parseLong(value.substring(0, value.length() - 1)));
            else if (value.endsWith("s")) parsed = Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
            else parsed = Duration.ofSeconds(Long.parseLong(value));
            return parsed.isNegative() || parsed.isZero() ? fallback : parsed;
        } catch (RuntimeException failure) {
            return fallback;
        }
    }

    @PreDestroy
    void close() {
        KafkaProducer<String, String> current = producer;
        if (current != null) current.close(Duration.ofSeconds(5));
    }
}
