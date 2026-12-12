package com.socp.search.config.service;

import com.socp.platform.error.exception.ApiException;
import com.socp.platform.tenant.persistence.TenantSystemJob;
import com.socp.search.config.config.IngestRuntimeProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class IngestionBackpressureTest {

    private static IngestionBackpressure guard(long limit, JdbcTemplate jdbc) {
        var properties = new IngestRuntimeProperties();
        properties.getBackpressure().setPendingLimit(limit);
        return new IngestionBackpressure(jdbc, properties, new SimpleMeterRegistry());
    }

    @Test
    void rejectsWhenBacklogReachesLimit() {
        var jdbc = mock(JdbcTemplate.class);
        given(jdbc.queryForObject(eq(IngestionBackpressure.PENDING_COUNT_SQL), eq(Long.class)))
                .willReturn(10L);
        var guard = guard(10, jdbc);
        guard.sample();
        assertThat(guard.lastSampledPending()).isEqualTo(10L);
        assertThatThrownBy(guard::check)
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getCode())
                .isEqualTo(503);
    }

    @Test
    void allowsBelowLimit() {
        var jdbc = mock(JdbcTemplate.class);
        given(jdbc.queryForObject(eq(IngestionBackpressure.PENDING_COUNT_SQL), eq(Long.class)))
                .willReturn(9L);
        var guard = guard(10, jdbc);
        guard.sample();
        assertThatCode(guard::check).doesNotThrowAnyException();
    }

    @Test
    void zeroLimitDisablesAdmissionControl() {
        var jdbc = mock(JdbcTemplate.class);
        given(jdbc.queryForObject(eq(IngestionBackpressure.PENDING_COUNT_SQL), eq(Long.class)))
                .willReturn(999_999L);
        var guard = guard(0, jdbc);
        guard.sample();
        assertThatCode(guard::check).doesNotThrowAnyException();
    }

    @Test
    void failedSampleFailsOpen() {
        var jdbc = mock(JdbcTemplate.class);
        given(jdbc.queryForObject(eq(IngestionBackpressure.PENDING_COUNT_SQL), eq(Long.class)))
                .willThrow(new IllegalStateException("database unavailable"));
        var guard = guard(1, jdbc);
        guard.sample();
        assertThatCode(guard::check).doesNotThrowAnyException();
    }

    @Test
    void samplerRunsUnderSystemRlsScopeAndUsesActiveIndexPredicate() throws Exception {
        var sample = IngestionBackpressure.class.getDeclaredMethod("sample");
        assertThat(sample.isAnnotationPresent(TenantSystemJob.class)).isTrue();
        assertThat(IngestionBackpressure.PENDING_COUNT_SQL)
                .contains("coalesce(status,'') <> 'PUBLISHED'");
    }
}
