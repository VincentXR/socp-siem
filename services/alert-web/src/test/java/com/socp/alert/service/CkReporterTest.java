package com.socp.alert.service;

import com.socp.alert.config.ClickHouseProperties;
import com.socp.alert.domain.Alarm;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CkReporterTest {

    @Test
    void disabledClickHouseIsNotReportedAsDurableAcknowledgement() {
        ClickHouseProperties properties = new ClickHouseProperties();
        properties.setEnabled(false);

        Alarm alarm = new Alarm();
        alarm.setId("alarm-1");

        CkReporter reporter = new CkReporter(properties);
        assertFalse(reporter.reportAlarmAndAwait(alarm));
        assertFalse(reporter.reportAlarmsAndAwait(List.of(alarm, alarm)));
        assertFalse(reporter.reportAlarmsAndAwait(List.of()));
    }

    @Test
    void alarmTimestampIsFormattedInUtcRegardlessOfJvmZone() {
        java.util.TimeZone previous = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"));
            assertEquals("2026-08-23 10:00:00.000",
                    CkReporter.CK_TS.format(Instant.parse("2026-08-23T10:00:00Z")));
        } finally {
            java.util.TimeZone.setDefault(previous);
        }
    }

    @Test
    void batchInsertFormatsMultiRowJsonEachRowWithOrderIndependentToken() throws Exception {
        Alarm first = new Alarm();
        first.setId("alarm-1");
        first.setTenantId("tenant-a");
        first.setRuleId("R-1");
        first.setOccurredAt(Instant.parse("2026-08-23T10:00:00Z"));
        Alarm second = new Alarm();
        second.setId("alarm-2");
        second.setTenantId("tenant-a");
        second.setRuleId("R-2");
        second.setOccurredAt(Instant.parse("2026-08-23T10:00:01Z"));

        String sql = CkReporter.buildInsertSql(List.of(first, second));
        String[] lines = sql.split("\n");
        assertEquals(3, lines.length);
        assertEquals("INSERT INTO alert_agg.alarm_detail FORMAT JSONEachRow", lines[0]);
        assertTrue(lines[1].contains("\"alarm_id\":\"alarm-1\""));
        assertTrue(lines[2].contains("\"alarm_id\":\"alarm-2\""));

        String tokenForward = CkReporter.deduplicationToken(List.of(first, second));
        String tokenReverse = CkReporter.deduplicationToken(List.of(second, first));
        assertTrue(tokenForward.startsWith("batch:"));
        assertEquals(tokenForward, tokenReverse);
    }
}
