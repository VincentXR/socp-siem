package com.socp.search.config.persistence.repository;

import com.socp.search.config.domain.IngestionOutboxEvent;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.hibernate.dialect.PostgreSQLDialect;
import org.hibernate.engine.spi.SessionFactoryImplementor;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

class IngestionOutboxSelectionImpl implements IngestionOutboxSelection {
    // Seek to the first row of the next tenant/key in the covering index. After
    // 64 seeks, enumerate the remaining range once to bound high-cardinality cost.
    private static final String POSTGRES_HEADS = """
            with recursive key_walk(id, tenant_id, routing_key, next_attempt_at, sequence_no, key_number) as (
                (select id, tenant_id, routing_key, next_attempt_at, sequence_no, 1
                 from t_ingestion_outbox
                 where coalesce(status,'') <> 'PUBLISHED' and status = (select cast('PENDING' as varchar))
                 order by tenant_id, routing_key, sequence_no, id limit 1)
                union all
                select r.id, r.tenant_id, r.routing_key, r.next_attempt_at, r.sequence_no, w.key_number + 1
                from key_walk w cross join lateral (
                    select p.id, p.tenant_id, p.routing_key, p.next_attempt_at, p.sequence_no
                    from t_ingestion_outbox p
                    where coalesce(p.status,'') <> 'PUBLISHED' and p.status = (select cast('PENDING' as varchar))
                      and (p.tenant_id, p.routing_key) > (w.tenant_id, w.routing_key)
                    order by p.tenant_id, p.routing_key, p.sequence_no, p.id limit 1) r
                where w.key_number < 64
            )
            select id, tenant_id, routing_key, next_attempt_at, sequence_no from key_walk
            union all
            (select distinct on (tenant_id, routing_key)
                    id, tenant_id, routing_key, next_attempt_at, sequence_no
             from t_ingestion_outbox remainder
             where coalesce(status,'') <> 'PUBLISHED' and status = 'PENDING'
               and exists (select 1 from key_walk where key_number = 64)
               and (tenant_id, routing_key) > (select tenant_id, routing_key from key_walk where key_number = 64)
             order by tenant_id, routing_key, sequence_no, id)
            """;
    private static final String PORTABLE_HEADS = """
            select distinct on (tenant_id, routing_key)
                   id, tenant_id, routing_key, next_attempt_at, sequence_no
            from t_ingestion_outbox
            where coalesce(status,'') <> 'PUBLISHED' and status = 'PENDING'
            order by tenant_id, routing_key, sequence_no, id
            """;
    // Limit each index probe before applying due time or ranking keys. With
    // tenant RLS, a joined sequence cutoff can be evaluated per pending row.
    private static final String POSTGRES_MEMBERS = """
            from heads cross join lateral (
                select member.id, member.sequence_no, member.next_attempt_at
                from t_ingestion_outbox member
                where member.tenant_id = heads.tenant_id and member.routing_key = heads.routing_key
                  and coalesce(member.status,'') <> 'PUBLISHED' and member.status = (select cast('PENDING' as varchar))
                order by member.sequence_no, member.id limit 16
            ) pending
            """;
    private static final String PORTABLE_MEMBERS = """
            from heads join t_ingestion_outbox pending
              on pending.tenant_id = heads.tenant_id and pending.routing_key = heads.routing_key
             and coalesce(pending.status,'') <> 'PUBLISHED' and pending.status = (select cast('PENDING' as varchar))
             and pending.sequence_no <= coalesce((
                 select cutoff.sequence_no from t_ingestion_outbox cutoff
                 where cutoff.tenant_id = heads.tenant_id and cutoff.routing_key = heads.routing_key
                   and coalesce(cutoff.status,'') <> 'PUBLISHED' and cutoff.status = (select cast('PENDING' as varchar))
                 order by cutoff.sequence_no, cutoff.id offset 15 rows fetch first 1 row only
             ), 9223372036854775807)
            """;
    // Filter delayed or owned heads before ranking their first 16 positions.
    // Payload reads follow the 200-row cap in both dialects.
    private static final String ORDERED_PREFIXES = """
            ), heads as (
                select head.id as head_id, head.tenant_id, head.routing_key,
                       head.next_attempt_at as head_due, head.sequence_no as head_sequence
                from first_pending head
                where head.next_attempt_at <= :now
                  and not exists (
                      select 1 from t_ingestion_outbox blocker
                      where blocker.tenant_id = head.tenant_id and blocker.routing_key = head.routing_key
                        and coalesce(blocker.status,'') <> 'PUBLISHED' and blocker.status = (select cast('PROCESSING' as varchar))
                      order by blocker.sequence_no, blocker.id offset 0)
                order by head.next_attempt_at, head.sequence_no, head.id
                limit 200
            ), selected as (
                select pending.id, pending.sequence_no, pending.next_attempt_at,
                       heads.head_due, heads.head_sequence, heads.head_id,
                       row_number() over (partition by heads.tenant_id, heads.routing_key
                                          order by pending.sequence_no, pending.id) as key_position
                %s
            ), due as (
                select id, head_due, head_sequence, head_id, sequence_no, key_position from selected
                where key_position <= 16 and next_attempt_at <= :now
                order by key_position, head_due, head_sequence, sequence_no, head_id, id limit 200
            )
            select queued.*, payload.stored_payload from due join t_ingestion_outbox queued on queued.id = due.id
            left join t_ingestion_outbox_payload payload on payload.id=queued.id
            order by due.key_position, due.head_due, due.head_sequence, due.sequence_no, due.head_id, due.id
            """;

    private final EntityManager entityManager;
    private final boolean postgres;
    private final String query;

    IngestionOutboxSelectionImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
        var factory = entityManager.getEntityManagerFactory().unwrap(SessionFactoryImplementor.class);
        postgres = factory.getJdbcServices().getDialect() instanceof PostgreSQLDialect;
        this.query = orderedPrefixesSql(postgres);
    }

    static String orderedPrefixesSql(boolean postgres) {
        return "with first_pending as (\n" + (postgres ? POSTGRES_HEADS : PORTABLE_HEADS) + ORDERED_PREFIXES.formatted(
                postgres ? POSTGRES_MEMBERS : PORTABLE_MEMBERS);
    }

    @Override
    public List<IngestionOutboxEvent> findByTenantIdAndEventIdIn(String tenantId, Collection<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) return List.of();
        Session session = entityManager.unwrap(Session.class);
        if (postgres) {
            String[] ids = eventIds.stream().distinct().toArray(String[]::new);
            return session.createNativeQuery(POSTGRES_RECEIPTS, IngestionOutboxEvent.class)
                    .setParameter("tenantId", tenantId).setParameter("eventIds", ids, String[].class).getResultList();
        }
        return session.createNativeQuery("""
                select e.*, payload.stored_payload from t_ingestion_outbox e
                left join t_ingestion_outbox_payload payload on payload.id=e.id
                where e.tenant_id=:tenantId and e.event_id in (:eventIds)
                """, IngestionOutboxEvent.class).setParameter("tenantId", tenantId)
                .setParameterList("eventIds", eventIds).getResultList();
    }

    @Override
    public List<IngestionOutboxEvent> findDueOrderedFallback(Instant now) {
        return entityManager.unwrap(Session.class).createNativeQuery(query, IngestionOutboxEvent.class)
                .setParameter("now", now).setTimeout(5).getResultList();
    }
}
