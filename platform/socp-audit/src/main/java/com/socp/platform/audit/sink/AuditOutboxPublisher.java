package com.socp.platform.audit.sink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.springframework.kafka.support.SendResult;

/** Claims durable audit rows and publishes them with replay-safe event IDs as Kafka keys. */
public final class AuditOutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(AuditOutboxPublisher.class);
    private static final Duration STALE_RECOVERY_INTERVAL = Duration.ofSeconds(30);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;
    private final int batchSize;
    private final int maxAttempts;
    private final Duration claimTimeout;
    private volatile Instant nextStaleRecoveryAt = Instant.EPOCH;

    public AuditOutboxPublisher(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                KafkaTemplate<String, String> kafka, String topic,
                                int batchSize, int maxAttempts, Duration claimTimeout) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.kafka = kafka;
        this.topic = topic;
        this.batchSize = Math.max(1, Math.min(batchSize, 1000));
        this.maxAttempts = Math.max(0, maxAttempts);
        this.claimTimeout = claimTimeout == null || claimTimeout.isNegative() || claimTimeout.isZero()
                ? Duration.ofMinutes(5) : claimTimeout;
    }

    public void publishPending() {
        List<Claim> claims = claimBatch();
        if (claims.isEmpty()) return;
        List<InFlight> inFlight = new ArrayList<>(claims.size());
        for (Claim claim : claims) {
            try {
                CompletableFuture<SendResult<String, String>> future = kafka.send(topic, claim.eventId(), claim.payload());
                inFlight.add(new InFlight(claim, future));
            } catch (RuntimeException failure) {
                release(claim, failure);
            }
        }
        List<Claim> succeeded = new ArrayList<>(inFlight.size());
        for (InFlight entry : inFlight) {
            try {
                entry.future().get(5, TimeUnit.SECONDS);
                succeeded.add(entry.claim());
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                release(entry.claim(), failure);
            }
        }
        if (succeeded.isEmpty()) return;
        Timestamp publishedAt = Timestamp.from(Instant.now());
        List<Object[]> ackArgs = new ArrayList<>(succeeded.size());
        for (Claim claim : succeeded) {
            ackArgs.add(new Object[]{publishedAt, claim.eventId(), claim.token()});
        }
        int[] counts = jdbc.batchUpdate("""
                UPDATE t_audit_outbox
                   SET status='PUBLISHED', published_at=?, claim_token=NULL,
                       claimed_at=NULL, last_error=NULL
                 WHERE event_id=? AND status='PROCESSING' AND claim_token=?
                """, ackArgs);
        for (int i = 0; i < succeeded.size(); i++) {
            int updated = i < counts.length ? counts[i] : 0;
            if (updated != 1 && updated != Statement.SUCCESS_NO_INFO) {
                log.warn("Audit outbox acknowledgement lost claim eventId={}", succeeded.get(i).eventId());
            }
        }
    }

    List<Claim> claimBatch() {
        List<Claim> claimed = transactions.execute(status -> {
            Instant now = Instant.now();
            Timestamp nowTs = Timestamp.from(now);
            List<Row> rows = new ArrayList<>();
            // Run periodic stale-claim recovery independently of pending page
            // saturation so expired claims cannot starve behind full pages.
            if (!now.isBefore(nextStaleRecoveryAt)) {
                rows.addAll(jdbc.query("""
                        SELECT event_id, payload, attempt_count
                          FROM t_audit_outbox
                         WHERE status='PROCESSING' AND claimed_at < ?
                         ORDER BY claimed_at, created_at
                         LIMIT ?
                         FOR UPDATE SKIP LOCKED
                        """, (rs, rowNum) -> new Row(
                                rs.getString("event_id"), rs.getString("payload"),
                                rs.getInt("attempt_count")),
                        Timestamp.from(now.minus(claimTimeout)), batchSize));
                nextStaleRecoveryAt = now.plus(STALE_RECOVERY_INTERVAL);
            }
            int remaining = batchSize - rows.size();
            if (remaining > 0) {
                rows.addAll(jdbc.query("""
                        SELECT event_id, payload, attempt_count
                          FROM t_audit_outbox
                         WHERE status='PENDING' AND next_attempt_at <= ?
                         ORDER BY next_attempt_at, created_at
                         LIMIT ?
                         FOR UPDATE SKIP LOCKED
                        """, (rs, rowNum) -> new Row(
                                rs.getString("event_id"), rs.getString("payload"),
                                rs.getInt("attempt_count")),
                        nowTs, remaining));
            }
            if (rows.isEmpty()) return List.of();
            List<Claim> candidates = new ArrayList<>(rows.size());
            List<Object[]> claimArgs = new ArrayList<>(rows.size());
            for (Row row : rows) {
                String token = UUID.randomUUID().toString();
                candidates.add(new Claim(row.eventId(), row.payload(), row.attempts(), token));
                claimArgs.add(new Object[]{token, nowTs, row.eventId()});
            }
            int[] counts = jdbc.batchUpdate("""
                    UPDATE t_audit_outbox
                       SET status='PROCESSING', claim_token=?, claimed_at=?
                     WHERE event_id=?
                    """, claimArgs);
            List<Claim> result = new ArrayList<>(candidates.size());
            for (int i = 0; i < candidates.size(); i++) {
                int updated = i < counts.length ? counts[i] : 0;
                if (updated == 1 || updated == Statement.SUCCESS_NO_INFO) {
                    result.add(candidates.get(i));
                }
            }
            return result;
        });
        return claimed == null ? List.of() : List.copyOf(claimed);
    }

    private void release(Claim claim, Exception failure) {
        int attempts = claim.attempts() + 1;
        boolean dead = maxAttempts > 0 && attempts >= maxAttempts;
        Instant next = Instant.now().plusSeconds(Math.min(300L, 1L << Math.min(attempts, 8)));
        String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        if (message.length() > 1000) message = message.substring(0, 1000);
        jdbc.update("""
                UPDATE t_audit_outbox
                   SET status=?, attempt_count=?, next_attempt_at=?, claim_token=NULL,
                       claimed_at=NULL, last_error=?
                 WHERE event_id=? AND status='PROCESSING' AND claim_token=?
                """, dead ? "DEAD" : "PENDING", attempts, Timestamp.from(next), message,
                claim.eventId(), claim.token());
        log.warn("Audit outbox delivery failed eventId={} attempt={} terminal={}: {}",
                claim.eventId(), attempts, dead, message);
    }

    record Claim(String eventId, String payload, int attempts, String token) {
    }

    private record InFlight(Claim claim, CompletableFuture<SendResult<String, String>> future) {
    }

    private record Row(String eventId, String payload, int attempts) {
    }
}
