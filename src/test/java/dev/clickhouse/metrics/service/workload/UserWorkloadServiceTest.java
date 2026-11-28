package dev.clickhouse.metrics.service.workload;

import dev.clickhouse.metrics.api.dto.UserUsage;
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

class UserWorkloadServiceTest {

    private QueryGateway gateway;
    private UserWorkloadService service;

    @BeforeEach
    void setUp() {
        gateway = mock(QueryGateway.class);
        service = new UserWorkloadService(gateway, new ParallelClusterQueryExecutor(),
                clickHouseProperties(), workloadProperties());
    }

    @Test
    void mergesActiveAndHistoricalCountersPerUser() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("system.processes")) {
                return rows(List.of("alice", "2", "1", "4096", "3.5", "20"));
            }
            if (sql.contains("GROUP BY user")) {
                return rows(List.of("alice", "3", "1", "3000", "2000", "100", "0", "500",
                        "2026-11-28 10:00:00"));
            }
            return List.of();
        });

        var report = service.users();

        assertThat(report.historyAvailable()).isTrue();
        assertThat(report.error()).isNull();
        assertThat(report.users()).hasSize(1);

        UserUsage alice = report.users().getFirst();
        assertThat(alice.user()).isEqualTo("alice");
        assertThat(alice.activeQueries()).isEqualTo(2);
        assertThat(alice.activeConnections()).isEqualTo(1);
        assertThat(alice.activeMemoryBytes()).isEqualTo(4096L);
        assertThat(alice.longestQuerySeconds()).isEqualTo(3.5);
        assertThat(alice.activeReadRows()).isEqualTo(20L);
        assertThat(alice.totalQueries()).isEqualTo(3);
        assertThat(alice.failedQueries()).isEqualTo(1);
        assertThat(alice.totalTimeMs()).isEqualTo(3000);
        assertThat(alice.avgDurationMs()).isEqualTo(1000.0);
        assertThat(alice.maxDurationMs()).isEqualTo(2000.0);
        assertThat(alice.readRows()).isEqualTo(100);
        assertThat(alice.peakMemoryBytes()).isEqualTo(500L);
        assertThat(alice.lastSeen()).isEqualTo("2026-11-28 10:00:00");
    }

    @Test
    void keepsActiveUsersWhenQueryLogIsUnavailable() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("system.processes")) {
                return rows(List.of("alice", "2", "1", "4096", "3.5", "20"));
            }
            if (sql.contains("FROM system.users")) {
                return rows(List.of("reporter"));
            }
            if (sql.contains("system.query_log")) {
                throw new IllegalStateException("Table system.query_log doesn't exist");
            }
            return List.of();
        });

        var report = service.users();

        assertThat(report.historyAvailable()).isFalse();
        assertThat(report.error()).contains("query_log");
        assertThat(report.users()).hasSize(2);
        assertThat(report.users().getFirst().activeQueries()).isEqualTo(2);
        assertThat(report.users().getFirst().totalQueries()).isZero();
        assertThat(report.users().getFirst().avgDurationMs()).isNull();
        assertThat(report.users().get(1).user()).isEqualTo("reporter");
        assertThat(report.users().get(1).totalQueries()).isZero();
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
