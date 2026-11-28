package dev.clickhouse.metrics.service.workload;

import dev.clickhouse.metrics.api.dto.DatabaseUsage;
import dev.clickhouse.metrics.clickhouse.ParallelClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.config.WorkloadProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DatabaseWorkloadServiceTest {

    private QueryGateway gateway;
    private DatabaseWorkloadService service;

    @BeforeEach
    void setUp() {
        gateway = mock(QueryGateway.class);
        service = new DatabaseWorkloadService(gateway, new ParallelClusterQueryExecutor(),
                clickHouseProperties(), workloadProperties());
    }

    @Test
    void mergesStorageAndQueryLoadPerDatabase() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("current_database")) {
                return rows(List.of("analytics", "1"));
            }
            if (sql.contains("system.parts")) {
                return rows(List.of("analytics", "2", "5", "1000", "50"));
            }
            if (sql.contains("GROUP BY database")) {
                return rows(List.of("analytics", "4", "1", "4000", "200", "0", "2",
                        "2026-11-28 11:00:00"));
            }
            return List.of();
        });

        var report = service.databases();

        assertThat(report.historyAvailable()).isTrue();
        assertThat(report.databases()).hasSize(1);

        DatabaseUsage usage = report.databases().getFirst();
        assertThat(usage.database()).isEqualTo("analytics");
        assertThat(usage.tables()).isEqualTo(2);
        assertThat(usage.parts()).isEqualTo(5);
        assertThat(usage.storageBytes()).isEqualTo(1000);
        assertThat(usage.storageRows()).isEqualTo(50);
        assertThat(usage.activeQueries()).isEqualTo(1);
        assertThat(usage.totalQueries()).isEqualTo(4);
        assertThat(usage.failedQueries()).isEqualTo(1);
        assertThat(usage.totalTimeMs()).isEqualTo(4000);
        assertThat(usage.avgDurationMs()).isEqualTo(1000.0);
        assertThat(usage.readRows()).isEqualTo(200);
        assertThat(usage.users()).isEqualTo(2);
        assertThat(usage.lastSeen()).isEqualTo("2026-11-28 11:00:00");
    }

    private void answer(Answer<List<List<String>>> answer) {
        when(gateway.query(any(), anyString())).thenAnswer(answer);
    }

    @SafeVarargs
    private static List<List<String>> rows(List<String>... rows) {
        return List.of(rows);
    }

    private static ClickHouseProperties clickHouseProperties() {
        return new ClickHouseProperties(
                List.of(new ClickHouseProperties.Node("clickhouse1", "http://localhost:8123", "default", "")),
                Duration.ofSeconds(2),
                30,
                null,
                Duration.ofSeconds(15));
    }

    private static WorkloadProperties workloadProperties() {
        return new WorkloadProperties(24, 1_000_000L, 0.01, Duration.ofSeconds(30));
    }
}
