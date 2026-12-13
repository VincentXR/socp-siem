package com.socp.search.config.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.socp.search.config.domain.SearchEvent;
import com.socp.search.config.domain.IngestionOutboxEvent;
import com.socp.search.config.persistence.entity.SearchEventEntity;
import com.socp.search.config.persistence.repository.IngestionOutboxRepository;
import com.socp.search.config.persistence.repository.SearchEventRepository;
import com.socp.search.config.persistence.store.SearchStore;
import com.socp.platform.tenant.context.TenantContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IngestionCommitServiceTest {

    @Test
    void fingerprintsMatchPreviouslyPersistedIdentities() {
        var fields = new LinkedHashMap<String, String>();
        fields.put("z", "引号\"和换行\n");
        fields.put("a", null);
        fields.put("ingested_at", "transient");
        var ecs = Map.of("source.ip", "192.0.2.1", "event_time_generated", "ignored");
        var event = new SearchEvent("id", Instant.parse("2026-12-03T01:02:03.123456Z"),
                null, "", "HIGH", "log", fields, ecs);
        // Digests written by the original sorted-JSON serializer.
        assertEquals("f116a48bd2c76a3bb35132933752f6be7121848eda71a864ebd5b7a36ca67587",
                IngestionEventIdentity.fingerprint(event));
        fields.put("event_time_generated", "TRUE");
        assertEquals("73b1c0c81be20c1ce37eb097fe3145c4d80dcaf9c8ec646ea0aa079e8d65240c",
                IngestionEventIdentity.fingerprint(event));
        assertEquals("8c8b7fd153fbb3b5d81dcdf7e0f5315380e8adf51dcc59837cebe2cb4165fb5a",
                IngestionEventIdentity.fingerprint(new SearchEvent("id", null, null, null, null, null, null, null)));
    }

    @Test
    void persistedContentFingerprintRetainsItsPreviousEncoding() {
        var event = new SearchEvent("event-a", Instant.parse("2026-10-29T00:00:00Z"),
                "auth", "host-a", "HIGH", "Failed password",
                Map.of("tenant_id", "tenant-a", "src_ip", "198.51.100.7", "ingested_at", "ignored"),
                Map.of("event.action", "auth_failed"));
        assertEquals("ac6b34c2a515aab82395183f3c06a974ccdc145dc1ffbf34c3cca789b65647d7",
                IngestionEventIdentity.fingerprint(event));

        var singleField = new SearchEvent("event-b", Instant.parse("2026-10-29T00:00:00Z"),
                "auth", "host-b", "INFO", "ok", Map.of("tenant_id", "default"), Map.of());
        var transientOnly = new SearchEvent("event-b", Instant.parse("2026-10-29T00:00:00Z"),
                "auth", "host-b", "INFO", "ok", Map.of("ingested_at", "2026-10-29T00:00:01Z"), Map.of());
        var emptyFields = new SearchEvent("event-b", Instant.parse("2026-10-29T00:00:00Z"),
                "auth", "host-b", "INFO", "ok", Map.of(), Map.of());
        assertEquals(IngestionEventIdentity.fingerprint(emptyFields),
                IngestionEventIdentity.fingerprint(transientOnly));
        TenantContext.set("default");
        SearchEventEntity entity = SearchStore.toEntity(singleField);
        assertEquals("{}", entity.getEcsJson());
        assertEquals(IngestionEventIdentity.fingerprint(singleField), entity.getPayloadFingerprint());
    }

    @BeforeEach
    void setTenant() {
        TenantContext.set("default");
    }

    @AfterEach
    void cleanupSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TenantContext.clear();
    }

    @Test
    void persistsEventAndOutboxBeforeUpdatingTheSearchWindowAfterCommit() {
        SearchEventRepository events = mock(SearchEventRepository.class);
        IngestionOutboxRepository outbox = mock(IngestionOutboxRepository.class);
        SearchStore store = mock(SearchStore.class);
        IngestionCommitService service = new IngestionCommitService(events, outbox, store);
        SearchEvent event = new SearchEvent("event-1", Instant.parse("2026-08-21T00:00:00Z"),
                "auth", "host-1", "HIGH", "failure",
                Map.of("tenant_id", "default", "user", "alice"), Map.of());

        TransactionSynchronizationManager.initSynchronization();
        service.commit(List.of(event));

        verify(events).saveAll(anyList());
        verify(outbox).saveAll(anyList());
        verify(store, never()).rememberBatch(anyList());

        for (TransactionSynchronization synchronization
                : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }
        verify(store).rememberBatch(List.of(event));
    }

    @Test
    void refusesAnEventDeclaredForAnotherTenantBeforeAnyRepositoryRead() {
        SearchEventRepository events = mock(SearchEventRepository.class);
        IngestionOutboxRepository outbox = mock(IngestionOutboxRepository.class);
        SearchStore store = mock(SearchStore.class);
        IngestionCommitService service = new IngestionCommitService(events, outbox, store);
        SearchEvent foreign = new SearchEvent("foreign-event", Instant.EPOCH,
                "auth", "host-1", "HIGH", "failure",
                Map.of("tenant_id", "tenant-b"), Map.of());

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> service.commit(List.of(foreign)));

        assertEquals("event tenant must match the authenticated tenant", failure.getMessage());
        verifyNoInteractions(events, outbox, store);
    }

    @Test
    void retriesAreAcknowledgedWithoutCreatingAnotherEventOrOutbox() throws Exception {
        SearchEventRepository events = mock(SearchEventRepository.class);
        IngestionOutboxRepository outbox = mock(IngestionOutboxRepository.class);
        SearchStore store = mock(SearchStore.class);
        IngestionCommitService service = new IngestionCommitService(events, outbox, store);
        SearchEvent event = event("event-retry", "failure");

        SearchEventEntity persisted = new SearchEventEntity();
        persisted.setEventId(event.eventId());
        persisted.setPayloadFingerprint(IngestionEventIdentity.fingerprint(event));
        IngestionOutboxEvent publication = IngestionOutboxEvent.pending(
                event.eventId(), "auth|host-1", serialize(event), "trace");
        publication.setTenantId("default");
        when(events.findByTenantIdAndEventIdIn("default", List.of(event.eventId())))
                .thenReturn(List.of(persisted));
        when(outbox.findByTenantIdAndEventIdIn("default", List.of(event.eventId())))
                .thenReturn(List.of(publication));

        IngestionCommitService.CommitResult result = service.commit(List.of(event));

        assertEquals(1, result.acknowledged());
        assertEquals(0, result.created());
        assertEquals(1, result.duplicates());
        verify(events, never()).saveAll(anyList());
        verify(outbox, never()).saveAll(anyList());
        verify(store, never()).rememberBatch(anyList());
    }

    @Test
    void retriesAcceptEquivalentOutboxPayloadWithDifferentFieldOrder() throws Exception {
        SearchEvent incoming = eventWithFields("event-retry-order", "failure",
                Map.of("tenant_id", "default", "user", "alice"));
        Map<String, String> reordered = new LinkedHashMap<>();
        reordered.put("user", "alice");
        reordered.put("tenant_id", "default");
        SearchEvent persistedPayload = eventWithFields("event-retry-order", "failure", reordered);

        SearchEventRepository events = mock(SearchEventRepository.class);
        IngestionOutboxRepository outbox = mock(IngestionOutboxRepository.class);
        SearchStore store = mock(SearchStore.class);
        IngestionCommitService service = new IngestionCommitService(events, outbox, store);
        SearchEventEntity persisted = new SearchEventEntity();
        persisted.setEventId(incoming.eventId());
        persisted.setPayloadFingerprint(IngestionEventIdentity.fingerprint(incoming));
        IngestionOutboxEvent publication = IngestionOutboxEvent.pending(
                incoming.eventId(), "auth|host-1", serialize(persistedPayload), "trace");
        publication.setTenantId("default");
        when(events.findByTenantIdAndEventIdIn("default", List.of(incoming.eventId())))
                .thenReturn(List.of(persisted));
        when(outbox.findByTenantIdAndEventIdIn("default", List.of(incoming.eventId())))
                .thenReturn(List.of(publication));

        IngestionCommitService.CommitResult result = service.commit(List.of(incoming));

        assertEquals(1, result.acknowledged());
        assertEquals(1, result.duplicates());
        verify(events, never()).saveAll(anyList());
        verify(outbox, never()).saveAll(anyList());
    }

    @Test
    void rejectsCorruptOutboxPayloadInsteadOfAcknowledgingRetry() {
        SearchRepositoryFixture fixture = new SearchRepositoryFixture();
        SearchEvent event = event("event-corrupt-outbox", "failure");
        SearchEventEntity persisted = new SearchEventEntity();
        persisted.setEventId(event.eventId());
        persisted.setPayloadFingerprint(IngestionEventIdentity.fingerprint(event));
        IngestionOutboxEvent publication = IngestionOutboxEvent.pending(
                event.eventId(), "auth|host-1", "{not-json", "trace");
        publication.setTenantId("default");
        when(fixture.events.findByTenantIdAndEventIdIn("default", List.of(event.eventId())))
                .thenReturn(List.of(persisted));
        when(fixture.outbox.findByTenantIdAndEventIdIn("default", List.of(event.eventId())))
                .thenReturn(List.of(publication));

        assertThrows(IngestionIdentityConflictException.class,
                () -> fixture.service.commit(List.of(event)));
        verify(fixture.events, never()).saveAll(anyList());
        verify(fixture.outbox, never()).saveAll(anyList());
    }

    @Test
    void rejectsIdentityReuseWithDifferentContentBeforeWritingEitherSide() {
        SearchEventRepository events = mock(SearchEventRepository.class);
        IngestionOutboxRepository outbox = mock(IngestionOutboxRepository.class);
        SearchStore store = mock(SearchStore.class);
        IngestionCommitService service = new IngestionCommitService(events, outbox, store);
        SearchEvent original = event("event-conflict", "failure");
        SearchEvent changed = event("event-conflict", "changed payload");
        SearchEventEntity persisted = new SearchEventEntity();
        persisted.setEventId(original.eventId());
        persisted.setPayloadFingerprint(IngestionEventIdentity.fingerprint(original));
        when(events.findByTenantIdAndEventIdIn("default", List.of(original.eventId())))
                .thenReturn(List.of(persisted));
        when(outbox.findByTenantIdAndEventIdIn("default", List.of(original.eventId())))
                .thenReturn(List.of());

        assertThrows(IngestionIdentityConflictException.class,
                () -> service.commit(List.of(changed)));
        verify(events, never()).saveAll(anyList());
        verify(outbox, never()).saveAll(anyList());
    }

    @Test
    void collapsesExactDuplicateIdentitiesInsideOneTransaction() {
        SearchEventRepository events = mock(SearchEventRepository.class);
        IngestionOutboxRepository outbox = mock(IngestionOutboxRepository.class);
        SearchStore store = mock(SearchStore.class);
        IngestionCommitService service = new IngestionCommitService(events, outbox, store);
        SearchEvent event = event("event-in-batch", "same");
        when(events.findByTenantIdAndEventIdIn("default", List.of(event.eventId())))
                .thenReturn(List.of());
        when(outbox.findByTenantIdAndEventIdIn("default", List.of(event.eventId())))
                .thenReturn(List.of());

        IngestionCommitService.CommitResult result = service.commit(List.of(event, event));

        assertEquals(2, result.acknowledged());
        assertEquals(1, result.created());
        assertEquals(1, result.duplicates());
        verify(events).saveAll(anyList());
        verify(outbox).saveAll(anyList());
    }

    private static SearchEvent event(String id, String message) {
        return eventWithFields(id, message, Map.of("tenant_id", "default", "user", "alice"));
    }

    private static SearchEvent eventWithFields(String id, String message, Map<String, String> fields) {
        return new SearchEvent(id, Instant.parse("2026-08-21T00:00:00Z"),
                "auth", "host-1", "HIGH", message, fields, Map.of());
    }

    private static String serialize(SearchEvent event) throws Exception {
        return new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .writeValueAsString(event);
    }

    private static final class SearchRepositoryFixture {
        private final SearchEventRepository events = mock(SearchEventRepository.class);
        private final IngestionOutboxRepository outbox = mock(IngestionOutboxRepository.class);
        private final SearchStore store = mock(SearchStore.class);
        private final IngestionCommitService service = new IngestionCommitService(events, outbox, store);
    }
}
