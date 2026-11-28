package dev.clickhouse.metrics.service.workload;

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

class UserDrilldownServiceTest {

    private QueryGateway gateway;
    private UserDrilldownService service;

    @BeforeEach
    void setUp() {
        gateway = mock(QueryGateway.class);
        ClickHouseProperties clickHouse = clickHouseProperties();
        WorkloadProperties config = workloadProperties();
        ParallelClusterQueryExecutor runner = new ParallelClusterQueryExecutor();
        UserWorkloadService users = new UserWorkloadService(gateway, runner, clickHouse, config);
        service = new UserDrilldownService(gateway, runner, clickHouse, users);
    }

    @Test
    void breaksTheUserDownByDatabaseAndSlowQueries() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("system.processes")) {
                return rows(List.of("alice", "2", "1", "4096", "3.5", "20"));
            }
            if (sql.contains("AND user = 'alice'")) {
                if (sql.contains("GROUP BY database")) {
                    return rows(
                            List.of("analytics", "9", "1", "9000", "900", "2026-11-28 10:00:00"),
                            List.of("logs", "2", "0", "500", "20", "2026-11-28 09:00:00"));
                }
                return rows(
                        List.of("2026-11-28 10:00:00", "analytics", "1500", "2048", "42",
                                "SELECT 1"),
                        List.of("2026-11-28 10:01:00", "analytics", "9000", "4096", "100",
                                "SELECT 2"));
            }
            if (sql.contains("GROUP BY user")) {
                return rows(List.of("alice", "10", "1", "10000", "5000", "1000", "0", "9000",
                        "2026-11-28 10:00:00"));
            }
            return List.of();
        });

        var drilldown = service.drilldown("alice", 24, 10);

        assertThat(drilldown.historyAvailable()).isTrue();
        assertThat(drilldown.error()).isNull();
        assertThat(drilldown.user()).isEqualTo("alice");
        assertThat(drilldown.summary()).isNotNull();
        assertThat(drilldown.summary().activeMemoryBytes()).isEqualTo(4096L);

        assertThat(drilldown.databases()).hasSize(2);
        assertThat(drilldown.databases().getFirst().database()).isEqualTo("analytics");
        assertThat(drilldown.databases().getFirst().totalQueries()).isEqualTo(9);
        assertThat(drilldown.databases().getFirst().failedQueries()).isEqualTo(1);
        assertThat(drilldown.databases().getFirst().totalTimeMs()).isEqualTo(9000);

        assertThat(drilldown.slowQueries()).hasSize(2);
        assertThat(drilldown.slowQueries().getFirst().durationSeconds()).isEqualTo(9.0);
        assertThat(drilldown.slowQueries().getFirst().query()).isEqualTo("SELECT 2");
    }

    @Test
    void keepsLiveCountersWhenQueryLogIsUnavailable() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("system.processes")) {
                return rows(List.of("alice", "2", "1", "4096", "3.5", "20"));
            }
            if (sql.contains("system.query_log")) {
                throw new IllegalStateException("Table system.query_log doesn't exist");
            }
            return List.of();
        });

        var drilldown = service.drilldown("alice", 24, 10);

        assertThat(drilldown.historyAvailable()).isFalse();
        assertThat(drilldown.error()).contains("query_log");
        assertThat(drilldown.databases()).isEmpty();
        assertThat(drilldown.slowQueries()).isEmpty();
        assertThat(drilldown.summary()).isNotNull();
        assertThat(drilldown.summary().activeQueries()).isEqualTo(2);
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
