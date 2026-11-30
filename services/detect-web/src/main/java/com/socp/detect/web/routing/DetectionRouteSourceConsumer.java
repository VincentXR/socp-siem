package com.socp.detect.web.routing;

import com.socp.detect.web.config.DetectRuntimeRole;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongConsumer;

/**
 * Consumes canonical socp-events only to transactionally persist route outbox
 * rows. No in-memory queue is a delivery boundary.
 */
@Component
@DetectRuntimeRole(DetectRuntimeRole.Role.WORKER)
public class DetectionRouteSourceConsumer {

    private static final Logger log = LoggerFactory.getLogger(DetectionRouteSourceConsumer.class);

    private final DetectionRouteOutboxService routes;
    private final String bootstrap;
    private final String sourceTopic;
    private final String groupId;
    private final boolean enabled;
    private final Function<Properties, Consumer<String, String>> consumerFactory;
    private final LongConsumer retrySleep;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Consumer<String, String> consumer;
    private volatile Thread thread;

    @Autowired
    public DetectionRouteSourceConsumer(
            DetectionRouteOutboxService routes,
            @Value("${socp.kafka.bootstrap:localhost:9092}") String bootstrap,
            @Value("${socp.detect.routing.source-topic:${socp.kafka.topic:socp-events}}") String sourceTopic,
            @Value("${socp.detect.routing.source-group-id:socp-detect-router-v2}") String groupId,
            @Value("${socp.detect.routing.publisher-enabled:false}") boolean enabled) {
        this(routes, bootstrap, sourceTopic, groupId, enabled, KafkaConsumer::new, DetectionRouteSourceConsumer::sleep);
    }

    DetectionRouteSourceConsumer(DetectionRouteOutboxService routes, String bootstrap, String sourceTopic,
                                 String groupId, boolean enabled,
                                 Function<Properties, Consumer<String, String>> consumerFactory,
                                 LongConsumer retrySleep) {
        this.routes = routes;
        this.bootstrap = bootstrap;
        this.sourceTopic = sourceTopic;
        this.groupId = groupId;
        this.enabled = enabled;
        this.consumerFactory = consumerFactory;
        this.retrySleep = retrySleep;
    }

    // Replays can publish transaction events that resolve other Spring beans.
    // Start only after singleton initialization and application runners finish.
    @EventListener(ApplicationReadyEvent.class)
    synchronized void start() {
        if (!enabled || thread != null) return;
        running.set(true);
        thread = Thread.ofPlatform().name("detection-route-source").daemon(true).start(this::run);
    }

    private void run() {
        long restartDelay = 250L;
        while (running.get()) {
            try (Consumer<String, String> current = consumerFactory.apply(properties())) {
                consumer = current;
                current.subscribe(java.util.List.of(sourceTopic));
                while (running.get()) {
                    var records = current.poll(Duration.ofMillis(500));
                    if (!records.isEmpty()) {
                        routePoll(current, records);
                        // A fresh Kafka session or an empty poll does not prove that
                        // the failing database/plan boundary has recovered.
                        restartDelay = 250L;
                    }
                }
            } catch (WakeupException stopping) {
                if (running.get()) log.warn("Detection route source consumer woke unexpectedly");
            } catch (DetectionRoutingPlan.UnsupportedRoutingPlanException incompatible) {
                // Fail closed: the source offset is intentionally not committed.
                log.error("Detection routing plan is unsupported; canonical source remains pending: {}",
                        incompatible.getMessage());
                retrySleep.accept(restartDelay);
                restartDelay = Math.min(30_000L, restartDelay * 2);
            } catch (RuntimeException failure) {
                log.warn("Detection route source session failed; uncommitted source will replay: {}",
                        failure.getMessage());
                retrySleep.accept(restartDelay);
                restartDelay = Math.min(30_000L, restartDelay * 2);
            } finally {
                consumer = null;
            }
        }
    }

    /**
     * One synchronous commit per bounded poll, after every route receipt/outbox
     * transaction has returned. A routing or commit failure replays the poll's
     * durable prefix through the existing idempotency boundary. Never commit a
     * later offset across a failed record, even when a poll spans partitions.
     */
    void routePoll(Consumer<String, String> current, ConsumerRecords<String, String> records) {
        Map<TopicPartition, OffsetAndMetadata> completed = new java.util.HashMap<>();
        for (var partition : records.partitions()) {
            var partitionRecords = records.records(partition);
            for (int start = 0; start < partitionRecords.size(); start += DetectionRouteOutboxService.MAX_SOURCE_BATCH) {
                var batch = partitionRecords.subList(start,
                        Math.min(start + DetectionRouteOutboxService.MAX_SOURCE_BATCH, partitionRecords.size()));
                if (batch.size() == 1 || !routes.tryRouteNewBatch(batch)) {
                    for (var record : batch) {
                        routes.route(record.topic(), record.partition(), record.offset(), record.value());
                    }
                }
            }
            if (!partitionRecords.isEmpty()) {
                completed.put(partition, new OffsetAndMetadata(partitionRecords.getLast().offset() + 1));
            }
        }
        if (!completed.isEmpty()) current.commitSync(completed);
    }

    private Properties properties() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 200);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 300_000);
        return props;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(Math.max(1L, millis));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    void stop() {
        running.set(false);
        Consumer<String, String> current = consumer;
        if (current != null) current.wakeup();
        if (thread != null) thread.interrupt();
    }
}
