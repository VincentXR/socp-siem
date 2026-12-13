package com.socp.alert.service;

import com.socp.alert.domain.Alarm;


import com.fasterxml.jackson.databind.ObjectMapper;
import com.socp.alert.config.ClickHouseProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Writes alarm detail rows to ClickHouse for reporting. */
@Component
public class CkReporter {

    private static final Logger log = LoggerFactory.getLogger(CkReporter.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    // ClickHouse parses zone-less strings with the server/session timezone (UTC on every
    // baseline here). Format in fixed UTC so writer, today()/toDate() readers and the
    // Java degradation path share one timezone authority regardless of JVM default.
    static final DateTimeFormatter CK_TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(java.time.ZoneOffset.UTC);

    private final ClickHouseProperties properties;
    private final HttpClient httpClient;

    public CkReporter() {
        this(new ClickHouseProperties());
    }

    @Autowired
    public CkReporter(ClickHouseProperties properties) {
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    /** Compatibility API for non-durable callers. */
    public void reportAlarm(Alarm alarm) {
        if (!properties.isEnabled() || alarm == null) return;
        Thread.startVirtualThread(() -> doReportBatch(List.of(alarm)));
    }

    /** Blocking acknowledgement used by the durable delivery worker. */
    public boolean reportAlarmAndAwait(Alarm alarm) {
        // A disabled sink is not a durable acknowledgement.  Returning true
        // here would let AlarmDeliveryPublisher mark the CLICKHOUSE outbox
        // row DELIVERED and lose the event if reporting is enabled later.
        if (!properties.isEnabled()) {
            log.warn("ClickHouse alarm detail delivery is disabled; keeping the outbox row pending");
            return false;
        }
        return alarm != null && doReportBatch(List.of(alarm));
    }

    /** Blocking batch acknowledgement to avoid single-row MergeTree part amplification. */
    public boolean reportAlarmsAndAwait(List<Alarm> alarms) {
        if (alarms == null || alarms.isEmpty()) return false;
        if (alarms.size() == 1) return reportAlarmAndAwait(alarms.getFirst());
        if (!properties.isEnabled()) {
            log.warn("ClickHouse alarm detail delivery is disabled; keeping the outbox rows pending");
            return false;
        }
        List<Alarm> nonNull = new ArrayList<>(alarms.size());
        for (Alarm alarm : alarms) {
            if (alarm == null) return false;
            nonNull.add(alarm);
        }
        return doReportBatch(nonNull);
    }

    private boolean doReportBatch(List<Alarm> alarms) {
        try {
            String sql = buildInsertSql(alarms);
            String token = deduplicationToken(alarms);
            String separator = properties.getUrl().contains("?") ? "&" : "?";
            String endpoint = properties.getUrl() + separator + "insert_deduplication_token=" + token;
            String auth = Base64.getEncoder().encodeToString(
                    (properties.getUser() + ":" + properties.getPassword()).getBytes(StandardCharsets.UTF_8));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "text/plain; charset=utf-8")
                    .header("Authorization", "Basic " + auth)
                    .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = response.statusCode();
            if (code >= 200 && code < 300) {
                log.debug("ClickHouse alarm detail acknowledged count={} firstAlarmId={} HTTP={}",
                        alarms.size(), alarms.getFirst().getId(), code);
                return true;
            }
            String body = response.body() == null ? "" : response.body();
            if (body.length() > 512) body = body.substring(0, 512);
            log.warn("ClickHouse alarm detail rejected count={} firstAlarmId={} HTTP={} body={}",
                    alarms.size(), alarms.getFirst().getId(), code, body);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("ClickHouse alarm detail delivery interrupted count={} firstAlarmId={}",
                    alarms.size(), alarms.getFirst().getId());
        } catch (Exception failure) {
            log.warn("ClickHouse alarm detail delivery failed count={} firstAlarmId={}: {}",
                    alarms.size(), alarms.getFirst().getId(), failure.getMessage());
        }
        return false;
    }

    static String buildInsertSql(List<Alarm> alarms) throws Exception {
        StringBuilder sql = new StringBuilder(64 + alarms.size() * 256);
        sql.append("INSERT INTO alert_agg.alarm_detail FORMAT JSONEachRow\n");
        for (Alarm alarm : alarms) {
            String ts = CK_TS.format(alarm.getOccurredAt() == null ? java.time.Instant.now() : alarm.getOccurredAt());
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("tenant_id", alarm.getTenantId());
            values.put("alarm_id", alarm.getId());
            values.put("ts", ts);
            values.put("severity", alarm.getSeverity() == null ? "" : alarm.getSeverity().name());
            values.put("rule_id", alarm.getRuleId());
            values.put("rule_name", alarm.getRuleName());
            values.put("title", alarm.getTitle());
            values.put("entity", alarm.getEntity());
            values.put("row_version", 1L);
            sql.append(MAPPER.writeValueAsString(values)).append('\n');
        }
        return sql.toString();
    }

    static String deduplicationToken(List<Alarm> alarms) {
        // ClickHouse is intentionally at-least-once at the transport boundary.
        // The stable token lets replicated installations suppress an identical
        // retry; ReplacingMergeTree + logical uniqExact queries cover legacy
        // MergeTree installations where server-side insert dedup is unavailable.
        if (alarms.size() == 1) {
            Alarm single = alarms.getFirst();
            return URLEncoder.encode(single.getTenantId() + "\u0000" + single.getId(), StandardCharsets.UTF_8);
        }
        List<String> keys = new ArrayList<>(alarms.size());
        for (Alarm alarm : alarms) {
            keys.add(alarm.getTenantId() + "\u0000" + alarm.getId());
        }
        keys.sort(String::compareTo);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String key : keys) {
                digest.update(key.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return "batch:" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

}
