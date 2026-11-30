package com.socp.search.config.persistence.repository;

import com.socp.search.config.domain.IngestionOutboxEvent;
import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface IngestionOutboxSelection {
    // OFFSET 0 keeps each receipt lookup scoped to one tenant and one event ID
    // even when PostgreSQL switches to a generic plan for large replay batches.
    String POSTGRES_RECEIPTS = """
            select e.*, (select payload.stored_payload from t_ingestion_outbox_payload payload
                         where payload.id=e.id) as stored_payload
            from unnest(cast(:eventIds as varchar array)) requested(event_id)
            cross join lateral (
                select matched.* from t_ingestion_outbox matched
                where matched.tenant_id=(select cast(:tenantId as varchar)) and matched.event_id=requested.event_id
                offset 0
            ) e
            """;

    List<IngestionOutboxEvent> findByTenantIdAndEventIdIn(String tenantId, Collection<String> eventIds);

    List<IngestionOutboxEvent> findDueOrderedFallback(Instant now);
}
