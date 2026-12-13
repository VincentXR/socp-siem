package com.socp.detect.web.routing;

import com.socp.detect.web.persistence.entity.DetectionRouteOutboxEntity;
import com.socp.detect.web.persistence.repository.DetectionRouteOutboxRepository;
import com.socp.detect.web.persistence.entity.DetectionRouteSourceEntity;
import com.socp.detect.web.persistence.repository.DetectionRouteSourceRepository;
import org.springframework.dao.DataIntegrityViolationException;
import com.socp.platform.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import com.socp.platform.tenant.persistence.TenantEntityWriteGuard;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DetectionRouteOutboxPublisherPersistenceTest {
    @Autowired protected DetectionRouteOutboxRepository repository;
    @Autowired private DetectionRouteSourceRepository sourceRepository;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    protected DetectionRouteOutboxPublisher publisher;

    @BeforeEach
    void setUp() {
        TenantContext.set("route-test");
        publisher = new DetectionRouteOutboxPublisher(repository, "localhost:9092", true, 2, "7d", 100, 1);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("delete from t_detection_route_outbox where tenant_id = ?", "route-test");
        jdbc.update("delete from t_detection_route_source where tenant_id = ?", "route-test");
        publisher.close();
        TenantContext.clear();
    }

    @Test
    void newPartitionBatchCommitsInOrderAndReplaysFromRetainedOrLegacyHistory() {
        var plans = org.mockito.Mockito.mock(DetectionRoutingPlanRegistry.class);
        org.mockito.Mockito.when(plans.plan("route-test")).thenReturn(DetectionRoutingPlan.compile(List.of(), 8));
        var routes = new DetectionRouteOutboxService(repository, plans, sourceRepository, null, "routed", transactionManager);
        var batch = List.of(record(41, "a"), record(43, "b"));
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            assertTrue(routes.tryRouteNewBatch(batch));
            tx.setRollbackOnly();
        });
        assertTrue(routes.tryRouteNewBatch(batch));
        assertEquals(List.of("a", "b"), jdbc.queryForList("select source_event_id from t_detection_route_outbox "
                + "where tenant_id='route-test' order by sequence_no", String.class));
        assertFalse(routes.tryRouteNewBatch(batch));
        // A receipt can outlive all its deliveries; older deliveries can also lack a receipt.
        jdbc.update("delete from t_detection_route_outbox where tenant_id='route-test' and source_event_id='a'");
        jdbc.update("delete from t_detection_route_source where tenant_id='route-test' and source_event_id='b'");
        for (String old : List.of("a", "b")) {
            assertFalse(routes.tryRouteNewBatch(List.of(record(50, old), record(51, "c"))));
        }
        assertFalse(routes.tryRouteNewBatch(List.of(record(50, "c"), record(51, "c"))));
        assertEquals(1, jdbc.queryForObject("select count(*) from t_detection_route_source where tenant_id='route-test'",
                Integer.class));
    }

    private static ConsumerRecord<String, String> record(long offset, String id) {
        String json = """
                {"eventId":"%s","tenantId":"route-test","timestamp":"2026-01-01T00:00:00Z","fields":{}}
                """.formatted(id);
        return new ConsumerRecord<>("test-batch", 0, offset, id, json);
    }

    @Test
    void historyProbeBindsTheRequestedTenantToItsAuthenticatedCaller() {
        var proxy = new AspectJProxyFactory(sourceRepository);
        proxy.addAspect(new TenantEntityWriteGuard());
        DetectionRouteSourceRepository guarded = proxy.getProxy();
        var ids = java.util.Set.of("event-45");
        var offsets = List.of(45L);
        assertFalse(guarded.existsByTenantIdAndRoutingHistory("route-test", "canonical", 0, offsets, ids));
        assertThrows(IllegalArgumentException.class, () ->
                guarded.existsByTenantIdAndRoutingHistory("other-tenant", "canonical", 0, offsets, ids));
    }

    @Test
    void lateRouteCreationPreservesCommittedSourceAndDeliveryReceipts() {
        var now = Instant.now();
        var source = new DetectionRouteSourceEntity("route-test", "canonical", 0, 45L, "event-45",
                "v2", "original-plan", 2, null, "ROUTED", null, now);
        sourceRepository.saveAndFlush(source);
        var competingSource = new DetectionRouteSourceEntity("route-test", "canonical", 0, 45L, "event-45",
                "v2", "later-plan", 1, null, "DUPLICATE", null, now);
        assertThrows(DataIntegrityViolationException.class, () -> sourceRepository.saveAndFlush(competingSource));
        assertEquals("original-plan", sourceRepository.findByTenantIdAndSourceTopicAndSourcePartitionAndSourceOffset(
                "route-test", "canonical", 0, 45L).orElseThrow().getPlanVersion());

        try (var ignored = TenantContext.open("other-tenant")) {
            assertTrue(sourceRepository.findByTenantIdAndSourceTopicAndSourcePartitionAndSourceOffset(
                    "other-tenant", "canonical", 0, 45L).isEmpty());
        }

        var delivery = processing(1);
        var competingDelivery = new DetectionRouteOutboxEntity(delivery.getDeliveryId(), "route-test", "event-45",
                "v2", "later-plan", "STATELESS", "event", "event-45", "key-45", "canonical", 0, 45,
                "socp-detection-routed-v2", "{}", now);
        assertThrows(DataIntegrityViolationException.class, () -> repository.saveAndFlush(competingDelivery));
        assertEquals("PROCESSING", load(delivery).getStatus());
    }

    @Test
    void crashDuringLastAttemptBecomesDeadInsteadOfUnclaimablePending() {
        DetectionRouteOutboxEntity row = processing(2);

        publisher.recoverStale();

        DetectionRouteOutboxEntity recovered = load(row);
        assertEquals("DEAD", recovered.getStatus());
        assertEquals(2, recovered.getAttempts());
    }

    @Test
    void lateFailureCannotUndoNewerBrokerAcknowledgement() {
        DetectionRouteOutboxEntity stale = processing(1);
        publisher.recoverStale();
        DetectionRouteOutboxEntity recovered = load(stale);
        assertEquals("PENDING", recovered.getStatus());
        // SQL timestamps round to microseconds. Use the persisted due instant so
        // a sub-microsecond clock tick cannot make this fencing fixture not yet due.
        assertEquals(1, repository.claim(stale.getDeliveryId(), recovered.getNextAttemptAt(), 1, 2));
        DetectionRouteOutboxEntity current = load(stale);
        publisher.markPublished(current, 3, 42);

        publisher.markFailed(stale, new IllegalStateException("late failure"));

        DetectionRouteOutboxEntity stored = load(stale);
        assertEquals("PUBLISHED", stored.getStatus());
        assertEquals(2, stored.getAttempts());
        assertEquals(3, stored.getDeliveryPartition());
        assertEquals(42L, stored.getDeliveryOffset());
    }

    @Test
    void lateAcknowledgementCannotFinalizeAnotherPublishersClaim() {
        DetectionRouteOutboxEntity stale = processing(1);
        publisher.recoverStale();
        DetectionRouteOutboxEntity recovered = load(stale);
        assertEquals("PENDING", recovered.getStatus());
        // SQL timestamps round to microseconds. Use the persisted due instant so
        // a sub-microsecond clock tick cannot make this fencing fixture not yet due.
        assertEquals(1, repository.claim(stale.getDeliveryId(), recovered.getNextAttemptAt(), 1, 2));

        publisher.markPublished(stale, 1, 10);

        assertEquals("PROCESSING", load(stale).getStatus());
        assertEquals(2, load(stale).getAttempts());
    }

    @Test
    void stalePendingSnapshotCannotClaimAfterAnotherAttempt() {
        DetectionRouteOutboxEntity row = processing(1);
        publisher.markFailed(row, new IllegalStateException("unavailable"));
        Instant due = Instant.now().plusSeconds(1);

        assertEquals(0, repository.claim(row.getDeliveryId(), due, 0, 2));
        assertEquals(1, repository.claim(row.getDeliveryId(), due, 1, 2));
        assertEquals(2, load(row).getAttempts());
    }

    @Test
    void oldExhaustedPendingRowsBecomeDeadAndActiveClaimsRemainUntouched() {
        DetectionRouteOutboxEntity exhausted = processing(2);
        exhausted.setStatus("PENDING");
        repository.saveAndFlush(exhausted);
        DetectionRouteOutboxEntity active = processing(1);
        active.setUpdatedAt(Instant.now());
        repository.saveAndFlush(active);

        publisher.recoverStale();

        assertEquals("DEAD", load(exhausted).getStatus());
        assertEquals("PROCESSING", load(active).getStatus());
    }

    @Test
    void unlimitedRetryPolicyRecoversWithoutExhaustingDelivery() {
        publisher.close();
        publisher = new DetectionRouteOutboxPublisher(repository, "localhost:9092", true, 0, "7d", 100, 1);
        DetectionRouteOutboxEntity row = processing(100);

        publisher.recoverStale();

        assertEquals("PENDING", load(row).getStatus());
        assertEquals(100, load(row).getAttempts());
    }

    @Test
    void olderUnresolvedRouteFencesTheSameKeyButNotOtherKeys() {
        DetectionRouteOutboxEntity first = pending("same-key");
        DetectionRouteOutboxEntity second = pending("same-key");
        DetectionRouteOutboxEntity other = pending("other-key");

        var heads = repository.findDueKeyHeads(Instant.now().plusSeconds(1)).stream()
                .filter(row -> "route-test".equals(row.getTenantId()))
                .toList();
        assertEquals(2, heads.size());
        assertTrue(heads.stream().anyMatch(row -> row.getDeliveryId().equals(first.getDeliveryId())));
        assertTrue(heads.stream().anyMatch(row -> row.getDeliveryId().equals(other.getDeliveryId())));
        assertEquals(0, repository.claim(second.getDeliveryId(), Instant.now().plusSeconds(1), 0, 2));

        assertEquals(1, repository.claim(first.getDeliveryId(), Instant.now().plusSeconds(1), 0, 2));
        DetectionRouteOutboxEntity claimed = load(first);
        publisher.markFailed(claimed, new IllegalStateException("retry"));
        assertEquals(0, repository.claim(second.getDeliveryId(), Instant.now().plusSeconds(1), 0, 2));
        DetectionRouteOutboxEntity retry = load(first);
        assertEquals(1, repository.claim(first.getDeliveryId(), retry.getNextAttemptAt(), 1, 2));
        claimed = load(first);
        publisher.markFailed(claimed, new IllegalStateException("exhausted"));
        assertEquals("DEAD", load(first).getStatus());
        assertEquals(1, repository.claim(second.getDeliveryId(), Instant.now().plusSeconds(60), 0, 2));
    }

    @Test
    void anInFlightKeyFencesAnOlderSequenceThatBecomesVisibleLater() {
        DetectionRouteOutboxEntity inFlight = pending("commit-race");
        long inFlightSequence = jdbc.queryForObject(
                "select sequence_no from t_detection_route_outbox where delivery_id = ?",
                Long.class, inFlight.getDeliveryId());
        Instant due = Instant.now().plusSeconds(1);
        assertEquals(1, repository.claim(inFlight.getDeliveryId(), due, 0, 2));

        DetectionRouteOutboxEntity newlyVisibleOlder = pending("commit-race");
        jdbc.update("update t_detection_route_outbox set sequence_no = ? where delivery_id = ?",
                inFlightSequence - 1, newlyVisibleOlder.getDeliveryId());

        assertEquals(0, repository.claim(newlyVisibleOlder.getDeliveryId(), due, 0, 2));
        assertTrue(repository.findDueKeyHeads(due).stream()
                .noneMatch(row -> newlyVisibleOlder.getDeliveryId().equals(row.getDeliveryId())));
        publisher.markPublished(load(inFlight), 0, 1);
        assertEquals(1, repository.claim(newlyVisibleOlder.getDeliveryId(), due, 0, 2));
    }

    @Test
    void theDatabaseLeaseAllowsOnlyOneProcessingRowPerTenantAndKey() {
        DetectionRouteOutboxEntity first = pending("leased");
        DetectionRouteOutboxEntity second = pending("leased");
        Instant due = Instant.now().plusSeconds(1);
        assertEquals(1, repository.claim(first.getDeliveryId(), due, 0, 2));
        String lease = jdbc.queryForObject(
                "select processing_key from t_detection_route_outbox where delivery_id = ?",
                String.class, first.getDeliveryId());
        assertEquals("route-test:leased", lease);

        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> jdbc.update("update t_detection_route_outbox "
                                + "set status = 'PROCESSING', processing_key = ? where delivery_id = ?",
                        lease, second.getDeliveryId()));
        publisher.markPublished(load(first), 0, 1);
        assertNull(jdbc.queryForObject(
                "select processing_key from t_detection_route_outbox where delivery_id = ?",
                String.class, first.getDeliveryId()));
    }

    private DetectionRouteOutboxEntity pending(String routingKey) {
        Instant now = Instant.now();
        return repository.saveAndFlush(new DetectionRouteOutboxEntity(
                UUID.randomUUID().toString(), "route-test", UUID.randomUUID().toString(), "v2", "plan-1",
                "STATELESS", "event", "event-1", routingKey, "socp-events", 0, 1,
                "socp-detection-routed-v2", "{}", now));
    }

    @Test
    void onePollDrainsActualDatabaseHeadsWithoutOvertaking() {
        var rows = new java.util.ArrayList<DetectionRouteOutboxEntity>();
        for (int i = 0; i < 6; i++) rows.add(pending("hot-key"));
        @SuppressWarnings("unchecked")
        var producer = (org.apache.kafka.clients.producer.KafkaProducer<String, String>)
                org.mockito.Mockito.mock(org.apache.kafka.clients.producer.KafkaProducer.class);
        var delivered = new java.util.ArrayList<String>();
        org.mockito.Mockito.when(producer.send(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
            org.apache.kafka.clients.producer.ProducerRecord<String, String> record = invocation.getArgument(0);
            delivered.add(new String(record.headers().lastHeader("socp-delivery-id").value(),
                    java.nio.charset.StandardCharsets.UTF_8));
            return java.util.concurrent.CompletableFuture.completedFuture(
                    new org.apache.kafka.clients.producer.RecordMetadata(
                            new org.apache.kafka.common.TopicPartition(record.topic(), 0), 0, 0, 0, 0, 0));
        });
        org.springframework.test.util.ReflectionTestUtils.setField(publisher, "producer", producer);

        publisher.publishDue();

        assertEquals(rows.stream().map(DetectionRouteOutboxEntity::getDeliveryId).toList(), delivered);
        for (var row : rows) assertEquals("PUBLISHED", load(row).getStatus());
    }

    protected DetectionRouteOutboxEntity processing(int attempts) {
        Instant old = Instant.now().minusSeconds(180);
        DetectionRouteOutboxEntity row = new DetectionRouteOutboxEntity(
                UUID.randomUUID().toString(), "route-test", "event-1", "v2", "plan-1",
                "STATELESS", "event", "event-1", "route-key", "socp-events", 0, 1,
                "socp-detection-routed-v2", "{}", old);
        row.setStatus("PROCESSING");
        row.setAttempts(attempts);
        return repository.saveAndFlush(row);
    }

    protected DetectionRouteOutboxEntity load(DetectionRouteOutboxEntity row) {
        return repository.findByTenantIdAndDeliveryId("route-test", row.getDeliveryId()).orElseThrow();
    }
}
