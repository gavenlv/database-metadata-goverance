package dev.clickhouse.metrics.service.workload;

import dev.clickhouse.metrics.api.dto.LowPerfQuery;
import dev.clickhouse.metrics.clickhouse.ParallelClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.config.WorkloadProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LowPerformanceServiceTest {

    private QueryGateway gateway;
    private LowPerformanceService service;

    @BeforeEach
    void setUp() {
        gateway = mock(QueryGateway.class);
        service = new LowPerformanceService(gateway, new ParallelClusterQueryExecutor(),
                clickHouseProperties(), workloadProperties());
    }

    @Test
    void sortsQueriesByScannedRowsAndComputesRatio() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("result_rows")) {
                return rows(
                        List.of("2026-11-28 10:00:00", "analytics", "alice", "5000", "2000000",
                                "10", "64000000", "1200000", "SELECT * FROM analytics.events"),
                        List.of("2026-11-28 10:01:00", "logs", "bob", "8000", "3000000",
                                "3", "96000000", "800000", "SELECT * FROM logs.raw"));
            }
            return List.of();
        });

        var report = service.lowPerformance(null, 24, 10);

        assertThat(report.error()).isNull();
        assertThat(report.total()).isEqualTo(2);
        assertThat(report.items()).hasSize(2);

        LowPerfQuery first = report.items().getFirst();
        assertThat(first.readRows()).isEqualTo(3_000_000);
        assertThat(first.resultRows()).isEqualTo(3);
        assertThat(first.durationSeconds()).isEqualTo(8.0);
        assertThat(first.resultRatio()).isEqualTo(0.000001);
        assertThat(first.database()).isEqualTo("logs");
    }

    @Test
    void escapesDatabaseFilterAndClampsWindowAndLimit() {
        answer(invocation -> List.of());

        service.lowPerformance("weird'db", 999, 9999);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(gateway).query(any(), sql.capture());

        assertThat(sql.getValue())
                .contains("INTERVAL 168 HOUR")
                .contains("LIMIT 500")
                .contains("database = 'weird\\'db'")
                .contains("system.query_log");
    }

    @Test
    void reportsErrorWhenScanCannotReadQueryLog() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("system.query_log")) {
                throw new IllegalStateException("Table system.query_log doesn't exist");
            }
            return List.of();
        });

        var report = service.lowPerformance(null, 24, 10);

        assertThat(report.error()).contains("query_log");
        assertThat(report.total()).isZero();
        assertThat(report.items()).isEmpty();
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
