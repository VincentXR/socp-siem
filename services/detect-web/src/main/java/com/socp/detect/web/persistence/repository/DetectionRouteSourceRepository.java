package com.socp.detect.web.persistence.repository;

import com.socp.detect.web.persistence.entity.DetectionRouteSourceEntity;
import com.socp.platform.tenant.persistence.TenantScopedRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface DetectionRouteSourceRepository
        extends TenantScopedRepository<DetectionRouteSourceEntity, String> {

    // A Kafka position is unique across tenants. Resolve its one candidate before
    // the tenant check so stale tenant statistics cannot turn a miss into a history scan.
    @Query(value = """
            select receipt.* from (
                select r.* from t_detection_route_source r
                where r.source_topic=:sourceTopic and r.source_partition=:sourcePartition
                  and r.source_offset=:sourceOffset
                offset 0 rows
            ) receipt where receipt.tenant_id=:tenantId
            """, nativeQuery = true)
    Optional<DetectionRouteSourceEntity>
    findByTenantIdAndSourceTopicAndSourcePartitionAndSourceOffset(
            @Param("tenantId") String tenantId, @Param("sourceTopic") String sourceTopic,
            @Param("sourcePartition") int sourcePartition, @Param("sourceOffset") long sourceOffset);

    // Older installations can have delivery rows without source receipts, and
    // retained receipts can outlive their deliveries. Both are replay boundaries.
    @Query(value = """
            select exists (select 1 from (
                select s.tenant_id from t_detection_route_source s
                where s.source_topic=:topic and s.source_partition=:partition and s.source_offset in (:offsets)
                offset 0 rows) positions where positions.tenant_id=:tenant)
            or exists (select 1 from t_detection_route_source s
                where s.tenant_id=(select cast(:tenant as varchar)) and s.source_event_id in (:ids))
            or exists (select 1 from (
                select d.tenant_id from t_detection_route_outbox d
                where d.source_topic=:topic and d.source_partition=:partition and d.source_offset in (:offsets)
                offset 0 rows) deliveries where deliveries.tenant_id=:tenant)
            or exists (select 1 from t_detection_route_outbox d
                where d.tenant_id=(select cast(:tenant as varchar)) and d.source_event_id in (:ids))
            """, nativeQuery = true)
    boolean existsByTenantIdAndRoutingHistory(@Param("tenant") String tenant, @Param("topic") String topic,
                              @Param("partition") int partition, @Param("offsets") List<Long> offsets,
                              @Param("ids") Set<String> ids);

    Optional<DetectionRouteSourceEntity>
    findFirstByTenantIdAndSourceEventIdAndStatusInOrderByCreatedAtAsc(
            String tenantId, String sourceEventId, List<String> statuses);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(value = "delete from t_detection_route_source where id in ("
            + "select id from t_detection_route_source "
            + "where status in ('ROUTED','DUPLICATE') and created_at < :cutoff "
            + "order by created_at asc limit :batchSize)", nativeQuery = true)
    int deleteRoutedBatchBefore(@Param("cutoff") Instant cutoff,
                                @Param("batchSize") int batchSize);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(value = "delete from t_detection_route_source where id in ("
            + "select id from t_detection_route_source "
            + "where status = 'DEAD' and created_at < :cutoff "
            + "order by created_at asc limit :batchSize)", nativeQuery = true)
    int deleteDeadBatchBefore(@Param("cutoff") Instant cutoff,
                              @Param("batchSize") int batchSize);
}
