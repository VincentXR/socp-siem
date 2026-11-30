package com.socp.search.config.service;

import com.socp.platform.client.service.DetectClient;
import com.socp.platform.error.exception.ApiException;
import com.socp.search.config.domain.SearchEvent;
import com.socp.search.config.config.IngestRuntimeProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;

class IngestPipelineTest {

    @Test
    void oneCredentialCreditsDistinctResolvedSourcesOnlyAfterCommit() {
        var normalizer = mock(IngestEventNormalizer.class);
        var commit = mock(IngestionCommitService.class);
        var monitor = mock(IngestTaskMonitor.class);
        for (String source : List.of("a", "b")) {
            var context = new IngestSourceContext("shared", source,
                    com.socp.search.config.domain.ParseFormat.JSON, List.of(), null, null, true);
            when(normalizer.sourceContext(source, "shared")).thenReturn(context);
            when(normalizer.normalizeResolved(eq(source), eq("shared"), any(), any(), eq(context)))
                    .thenReturn(new IngestEventNormalizer.NormalizedEvent(event(source), Map.of(), "shared", source));
        }
        when(monitor.runtime("shared", true)).thenReturn(Map.of("eps1m", 0.0));
        var pipeline = new IngestPipeline(normalizer, commit, monitor,
                mock(DetectClient.class), new SimpleMeterRegistry());
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            pipeline.process("a\nb", "shared");
            org.mockito.Mockito.verify(monitor, org.mockito.Mockito.never()).recordSource(anyString(),
                    org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                    org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                    org.mockito.ArgumentMatchers.anyInt(), anyLong());
        } finally {
            var callbacks = org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations();
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
            callbacks.forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
        }
        verify(monitor).recordSource("a", 1, 0, 0, 0, 0, 1L);
        verify(monitor).recordSource("b", 1, 0, 0, 0, 0, 1L);
        verify(monitor).record("shared", 2, 0, 0, 0, 0, 2L);
        when(commit.commit(anyList())).thenThrow(new IllegalStateException("database unavailable"));
        assertEquals(503, assertThrows(ApiException.class, () -> pipeline.process("a", "shared")).getCode());
        verify(monitor).recordSource("a", 0, 0, 0, 0, 0, 1L);
    }

    @Test
    void falcoProducerIdentitySurvivesVendorParsingRegardlessOfTransportKey() throws Exception {
        var normalizer = new IngestEventNormalizer(null, null, null,
                new com.socp.search.config.parser.ParserRegistry());
        IngestionCommitService commit = mock(IngestionCommitService.class);
        IngestTaskMonitor monitor = mock(IngestTaskMonitor.class);
        when(monitor.runtime("service:hips-web", true)).thenReturn(Map.of("eps1m", 0.0));
        var committed = new java.util.ArrayList<SearchEvent>();
        when(commit.commit(anyList())).thenAnswer(invocation -> {
            List<SearchEvent> batch = invocation.getArgument(0);
            committed.addAll(batch);
            return new IngestionCommitService.CommitResult(1, 1, 0, 0);
        });
        IngestPipeline pipeline = new IngestPipeline(normalizer, commit, monitor,
                mock(DetectClient.class), new SimpleMeterRegistry());
        String body;
        try (var fixture = getClass().getResourceAsStream("/fixtures/falco-native-event.json")) {
            var json = (com.fasterxml.jackson.databind.node.ObjectNode) new com.fasterxml.jackson.databind.ObjectMapper().readTree(fixture);
            json.put("eventId", "stored-event-1").put("tenantId", "spoofed");
            body = json.toString();
        }
        com.socp.platform.tenant.context.TenantContext.runWith("tenant-a", () -> {
            assertEquals(1, pipeline.process(body, "service:hips-web", "hips:stored-event-1")
                    .get("acknowledged"));
            pipeline.process(body, "service:hips-web", "hips:stored-event-1");
            pipeline.process(body, "service:hips-web", "hips:stored-event-2");
        });

        assertEquals(3, committed.size());
        assertEquals(committed.get(0).eventId(), committed.get(1).eventId());
        assertEquals(IngestionEventIdentity.fingerprint(committed.get(0)),
                IngestionEventIdentity.fingerprint(committed.get(1)));
        assertEquals("stored-event-1", committed.get(0).eventId());
        assertEquals(committed.get(0).eventId(), committed.get(2).eventId());
        for (SearchEvent event : committed) {
            assertEquals("tenant-a", event.fields().get("tenant_id"));
            assertEquals("service:hips-web", event.fields().get("collector"));
            assertEquals("Synthetic process event for ingestion verification", event.msg());
            assertEquals("falco", event.source());
            assertEquals(Instant.parse("2026-09-22T12:30:45.123456789Z"), event.timestamp());
            assertEquals("bash", event.ecs().get("process.name"));
            assertEquals("alice", event.ecs().get("user.name"));
            assertEquals("1001", event.ecs().get("user.id"));
            assertEquals("syscall", event.ecs().get("falco.source"));
            assertEquals("host", event.fields().get("detection_routing_field"));
            assertEquals("fixture-host", event.fields().get("detection_routing_value"));
        }
    }

    @Test
    void commitsNormalizedBatchOnceAndReportsCollectorCounters() {
        IngestEventNormalizer normalizer = mock(IngestEventNormalizer.class);
        IngestionCommitService commit = mock(IngestionCommitService.class);
        IngestTaskMonitor monitor = mock(IngestTaskMonitor.class);
        SearchEvent first = event("event-1");
        SearchEvent second = event("event-2");
        when(normalizer.normalizeResolved(eq("one"), eq("collector-1"), any(), any(), any()))
                .thenReturn(new IngestEventNormalizer.NormalizedEvent(first, Map.of("eventId", "event-1"), "collector-1"));
        when(normalizer.normalizeResolved(eq("two"), eq("collector-1"), any(), any(), any()))
                .thenReturn(new IngestEventNormalizer.NormalizedEvent(second, Map.of("eventId", "event-2"), "collector-1"));
        when(monitor.runtime("collector-1", true)).thenReturn(Map.of("eps1m", 2.0));
        IngestPipeline pipeline = new IngestPipeline(normalizer, commit, monitor,
                mock(DetectClient.class), new SimpleMeterRegistry());

        Map<String, Object> result = pipeline.process("one\ntwo\n", "collector-1");

        verify(commit).commit(List.of(first, second));
        verify(monitor).record(eq("collector-1"), eq(2), eq(0), eq(0), eq(0), eq(0), anyLong());
        assertEquals(2, result.get("accepted"));
        assertEquals(0, result.get("skipped"));
    }

    @Test
    void persistenceFailureIsNotCountedAsParseSkipAndOnlyCommittedRowsAreAccepted() {
        IngestEventNormalizer normalizer = mock(IngestEventNormalizer.class);
        IngestionCommitService commit = mock(IngestionCommitService.class);
        IngestTaskMonitor monitor = mock(IngestTaskMonitor.class);
        when(monitor.runtime("collector-1", true)).thenReturn(Map.of("eps1m", 0.0));
        when(normalizer.normalizeResolved(anyString(), eq("collector-1"), any(), any(), any()))
                .thenAnswer(invocation -> {
                    String line = invocation.getArgument(0, String.class);
                    return new IngestEventNormalizer.NormalizedEvent(
                            event(line), Map.of("eventId", line), "collector-1");
                });
        AtomicInteger commits = new AtomicInteger();
        doAnswer(invocation -> {
            if (commits.incrementAndGet() == 2) {
                throw new IllegalStateException("database unavailable");
            }
            return null;
        }).when(commit).commit(anyList());
        IngestPipeline pipeline = new IngestPipeline(normalizer, commit, monitor,
                mock(DetectClient.class), new SimpleMeterRegistry());

        String body = String.join("\n", IntStream.range(0, 201)
                .mapToObj(index -> "event-" + index).toList());

        ApiException failure = assertThrows(ApiException.class,
                () -> pipeline.process(body, "collector-1"));

        assertEquals(503, failure.getCode());
        verify(commit, times(2)).commit(anyList());
        verify(monitor).record(eq("collector-1"), eq(0), eq(0), eq(0), eq(0), eq(0), anyLong());
    }

    @Test
    void sourceResolutionFailureIs503InsteadOfAParseSkip() {
        IngestEventNormalizer normalizer = mock(IngestEventNormalizer.class);
        IngestionCommitService commit = mock(IngestionCommitService.class);
        IngestTaskMonitor monitor = mock(IngestTaskMonitor.class);
        when(normalizer.normalizeResolved(eq("event"), eq("collector-1"), any(), any(), any()))
                .thenThrow(new IllegalStateException("source database unavailable"));
        when(monitor.runtime("collector-1", true)).thenReturn(Map.of("eps1m", 0.0));
        IngestPipeline pipeline = new IngestPipeline(normalizer, commit, monitor,
                mock(DetectClient.class), new SimpleMeterRegistry());

        ApiException failure = assertThrows(ApiException.class,
                () -> pipeline.process("event", "collector-1"));

        assertEquals(503, failure.getCode());
        verify(monitor).record(eq("collector-1"), eq(0), eq(0), eq(0), eq(0), eq(0), anyLong());
    }

    @Test
    void expectedLineBudgetFailureIsDurablyQuarantinedAndAcknowledged() {
        IngestEventNormalizer normalizer = mock(IngestEventNormalizer.class);
        IngestionCommitService commit = mock(IngestionCommitService.class);
        IngestTaskMonitor monitor = mock(IngestTaskMonitor.class);
        when(normalizer.normalizeResolved(eq("event"), eq("collector-1"), any(), any(), any()))
                .thenThrow(new IngestParseException("event contains too many fields"));
        when(monitor.runtime("collector-1", true)).thenReturn(Map.of("eps1m", 0.0));
        IngestParseFailureService failures = mock(IngestParseFailureService.class);
        when(normalizer.parserVersion(any())).thenReturn("rules:7");
        when(failures.record(eq("event"), eq("collector-1"), eq("rules:7"), anyString(), any()))
                .thenReturn(new com.socp.search.config.persistence.entity.IngestParseFailureEntity());
        IngestPipeline pipeline = new IngestPipeline(normalizer, commit, monitor,
                mock(DetectClient.class), new SimpleMeterRegistry(), new IngestRuntimeProperties(), failures);

        Map<String, Object> result = pipeline.process("event", "collector-1");

        assertEquals(0, result.get("accepted"));
        assertEquals(0, result.get("skipped"));
        assertEquals(1, result.get("parseFailed"));
        assertEquals(1, result.get("quarantined"));
        assertEquals(1, result.get("acknowledged"));
        verify(monitor).record(eq("collector-1"), eq(0), eq(0), eq(1), eq(1), eq(0), anyLong());
    }

    @Test
    void mixedBatchAcknowledgesBothCommittedEventsAndDurableParseFailures() {
        IngestEventNormalizer normalizer = mock(IngestEventNormalizer.class);
        IngestionCommitService commit = mock(IngestionCommitService.class);
        IngestTaskMonitor monitor = mock(IngestTaskMonitor.class);
        IngestParseFailureService failures = mock(IngestParseFailureService.class);
        SearchEvent first = event("event-1");
        SearchEvent third = event("event-3");
        when(normalizer.normalizeResolved(eq("valid-1"), eq("collector-1"), any(), any(), any()))
                .thenReturn(new IngestEventNormalizer.NormalizedEvent(first, Map.of(), "collector-1"));
        when(normalizer.normalizeResolved(eq("invalid"), eq("collector-1"), any(), any(), any()))
                .thenThrow(new IngestParseException("bad payload"));
        when(normalizer.normalizeResolved(eq("valid-2"), eq("collector-1"), any(), any(), any()))
                .thenReturn(new IngestEventNormalizer.NormalizedEvent(third, Map.of(), "collector-1"));
        when(normalizer.parserVersion(any())).thenReturn("rules:8");
        when(failures.record(eq("invalid"), eq("collector-1"), eq("rules:8"),
                eq("bad payload"), anyString()))
                .thenReturn(new com.socp.search.config.persistence.entity.IngestParseFailureEntity());
        when(commit.commit(List.of(first, third)))
                .thenReturn(new IngestionCommitService.CommitResult(2, 2, 0, 0));
        when(monitor.runtime("collector-1", true)).thenReturn(Map.of("eps1m", 2.0));
        IngestPipeline pipeline = new IngestPipeline(normalizer, commit, monitor,
                mock(DetectClient.class), new SimpleMeterRegistry(), new IngestRuntimeProperties(), failures);

        Map<String, Object> result = pipeline.process(
                "valid-1\ninvalid\nvalid-2", "collector-1", "request-1");

        assertEquals(2, result.get("accepted"));
        assertEquals(1, result.get("parseFailed"));
        assertEquals(1, result.get("quarantined"));
        assertEquals(3, result.get("acknowledged"));
        verify(commit).commit(List.of(first, third));
        verify(failures).record(eq("invalid"), eq("collector-1"), eq("rules:8"),
                eq("bad payload"), anyString());
        verify(monitor).record(eq("collector-1"), eq(2), eq(0), eq(1), eq(1), eq(0), anyLong());
    }

    @Test
    void clientRetryUsesSameQuarantineIdentityButIndependentLogsDoNot() {
        IngestEventNormalizer normalizer = mock(IngestEventNormalizer.class);
        when(normalizer.normalizeResolved(eq("invalid"), eq("collector-1"), any(), any(), any()))
                .thenThrow(new IngestParseException("bad payload"));
        when(normalizer.parserVersion(any())).thenReturn("rules:8");
        IngestParseFailureService failures = mock(IngestParseFailureService.class);
        when(failures.record(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(new com.socp.search.config.persistence.entity.IngestParseFailureEntity());
        IngestPipeline pipeline = new IngestPipeline(normalizer, mock(IngestionCommitService.class),
                mock(IngestTaskMonitor.class), mock(DetectClient.class), new SimpleMeterRegistry(),
                new IngestRuntimeProperties(), failures);

        pipeline.process("invalid", "collector-1", "request-1");
        pipeline.process("invalid", "collector-1", "request-1");
        pipeline.process("invalid", "collector-1");
        pipeline.process("invalid", "collector-1");

        var identities = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(failures, times(4)).record(eq("invalid"), eq("collector-1"), eq("rules:8"),
                eq("bad payload"), identities.capture());
        assertEquals(identities.getAllValues().get(0), identities.getAllValues().get(1));
        assertEquals(null, identities.getAllValues().get(2));
        assertEquals(null, identities.getAllValues().get(3));
    }

    @Test
    void quarantineWriteFailureReturnsRetryableServiceErrorWithoutAcknowledgingTheLine() {
        IngestEventNormalizer normalizer = mock(IngestEventNormalizer.class);
        when(normalizer.normalizeResolved(eq("event"), eq("collector-1"), any(), any(), any()))
                .thenThrow(new IngestParseException("bad payload"));
        when(normalizer.parserVersion(any())).thenReturn("rules:7");
        IngestParseFailureService failures = mock(IngestParseFailureService.class);
        when(failures.record(anyString(), anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("database unavailable"));
        IngestionCommitService commits = mock(IngestionCommitService.class);
        IngestPipeline pipeline = new IngestPipeline(normalizer, commits, mock(IngestTaskMonitor.class),
                mock(DetectClient.class), new SimpleMeterRegistry(), new IngestRuntimeProperties(), failures);

        ApiException error = assertThrows(ApiException.class,
                () -> pipeline.process("event", "collector-1", "request-1"));

        assertEquals(503, error.getCode());
        verify(commits, org.mockito.Mockito.never()).commit(anyList());
    }

    @Test
    void idempotencyFingerprintChangesWhenSameKeyCarriesDifferentPayload() {
        IngestEventNormalizer normalizer = mock(IngestEventNormalizer.class);
        IngestionCommitService commit = mock(IngestionCommitService.class);
        IngestTaskMonitor monitor = mock(IngestTaskMonitor.class);
        when(monitor.runtime("collector-1", true)).thenReturn(Map.of("eps1m", 0.0));
        when(normalizer.normalizeResolved(anyString(), eq("collector-1"), anyString(), any(), any()))
                .thenAnswer(invocation -> {
                    String line = invocation.getArgument(0, String.class);
                    return new IngestEventNormalizer.NormalizedEvent(
                            event(line), Map.of("eventId", line), "collector-1");
                });
        IngestPipeline pipeline = new IngestPipeline(normalizer, commit, monitor,
                mock(DetectClient.class), new SimpleMeterRegistry());

        com.socp.platform.tenant.context.TenantContext.runWith("tenant-a", () -> {
            pipeline.process("same", "collector-1", "request-1");
            pipeline.process("different", "collector-1", "request-1");
        });

        org.mockito.ArgumentCaptor<String> identities = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(normalizer, times(2)).normalizeResolved(anyString(), eq("collector-1"), identities.capture(), any(), any());
        assertEquals("request-1:0:f19dd94571fb016a695cf055017ebe038f76b282e713375bc9b31213fa014d87",
                identities.getAllValues().getFirst(), "existing transport retry identities must remain stable");
        assertNotEquals(identities.getAllValues().get(0), identities.getAllValues().get(1));
    }

    private static SearchEvent event(String id) {
        return new SearchEvent(id, Instant.EPOCH, "auth", "host", "HIGH", "raw",
                Map.of("tenant_id", "tenant-a"), Map.of());
    }
}
