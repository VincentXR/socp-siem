package db.migration.search.outbox;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Limit exhaustion checks to pending publications which have already been attempted. */
public class V28__pending_outbox_retry_index extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return 280001; }

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        String product = connection.getMetaData().getDatabaseProductName();
        if ("H2".equals(product)) return;
        if (!"PostgreSQL".equals(product)) {
            throw new IllegalStateException("Unsupported outbox database: " + product);
        }
        try (var statement = connection.createStatement()) {
            statement.execute("create index idx_ingestion_outbox_pending_retry on t_ingestion_outbox "
                    + "(attempts,updated_at,id) where status='PENDING' and attempts>0");
        }
    }
}
