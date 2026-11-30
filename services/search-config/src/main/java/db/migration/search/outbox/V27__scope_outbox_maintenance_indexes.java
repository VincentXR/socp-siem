package db.migration.search.outbox;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Restrict maintenance indexes to their work so they cannot attract routing-key probes. */
public class V27__scope_outbox_maintenance_indexes extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return 270001; }

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        String product = connection.getMetaData().getDatabaseProductName();
        if ("H2".equals(product)) return;
        if (!"PostgreSQL".equals(product)) {
            throw new IllegalStateException("Unsupported outbox database: " + product);
        }
        try (var statement = connection.createStatement()) {
            statement.execute("create index idx_ingestion_outbox_terminal_admin on t_ingestion_outbox "
                    + "(tenant_id,status,updated_at) where status in ('DEAD','DISCARDED')");
            statement.execute("create index idx_ingestion_outbox_retention_time on t_ingestion_outbox "
                    + "(status,published_at) where published_at is not null");
            statement.execute("create index idx_ingestion_outbox_lease_time on t_ingestion_outbox "
                    + "(status,claimed_at) where claimed_at is not null");
            statement.execute("create index idx_ingestion_outbox_pending_age on t_ingestion_outbox "
                    + "(status,created_at) where status='PENDING'");
            statement.execute("drop index idx_ingestion_outbox_tenant_terminal, idx_ingestion_outbox_published_retention, "
                    + "idx_ingestion_outbox_claim, idx_ingestion_outbox_pending");
        }
    }
}
