package dev.clickhouse.metrics.service;

import dev.clickhouse.metrics.api.dto.AnomalyDetail;
import dev.clickhouse.metrics.api.dto.AnomalyRuleInfo;
import dev.clickhouse.metrics.api.dto.AnomalySummary;
import dev.clickhouse.metrics.api.dto.AnomalyTimeseries;
import dev.clickhouse.metrics.clickhouse.ParallelClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.AnomalyProperties;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.service.anomaly.AnomalyRuleRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AnomalyServiceTest {

    private QueryGateway gateway;
    private AnomalyService service;

    @BeforeEach
    void setUp() {
        gateway = mock(QueryGateway.class);
        AnomalyProperties config = anomalyProperties(5);
        service = new AnomalyService(gateway, new ParallelClusterQueryExecutor(),
                new AnomalyRuleRegistry(config), clickHouseProperties(), config);
    }

    @Test
    void aggregatesRulesByDatabaseAndFlagsBreaches() {
        answer(defaultAnswer());

        AnomalySummary summary = service.summary();

        assertThat(summary.windowHours()).isEqualTo(24);
        assertThat(summary.rules()).hasSize(6);

        AnomalyRuleInfo slow = summary.rules().get(0);
        assertThat(slow.key()).isEqualTo("slow_sql");
        assertThat(slow.count()).isEqualTo(2);
        assertThat(slow.threshold()).isEqualTo(5);
        assertThat(slow.breached()).isFalse();
        assertThat(slow.historyAvailable()).isTrue();
        assertThat(slow.byDatabase().getFirst().database()).isEqualTo("analytics");
        assertThat(slow.byDatabase().getFirst().count()).isEqualTo(2);

        assertThat(summary.rules().get(1).count()).isEqualTo(1);
        assertThat(summary.rules().get(1).breached()).isTrue();
        assertThat(summary.rules().get(2).count()).isEqualTo(60);
        assertThat(summary.rules().get(2).breached()).isTrue();
        assertThat(summary.rules().get(3).count()).isEqualTo(3);
        assertThat(summary.rules().get(3).historyAvailable()).isFalse();
        assertThat(summary.rules().get(3).breached()).isTrue();
        assertThat(summary.rules().get(4).count()).isEqualTo(51);
        assertThat(summary.rules().get(4).breached()).isTrue();

        AnomalyRuleInfo largeJoin = summary.rules().get(5);
        assertThat(largeJoin.key()).isEqualTo("large_join");
        assertThat(largeJoin.count()).isEqualTo(2);
        assertThat(largeJoin.breached()).isTrue();
        assertThat(largeJoin.historyAvailable()).isTrue();

        assertThat(summary.rules()).allSatisfy(rule -> assertThat(rule.error()).isNull());
    }

    @Test
    void parsesLargeJoinDetailsAndFlagsFactToFactJoins() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("arrayStringConcat(tables")) {
                return rows(List.of("2026-11-28 10:00:00", "analytics", "alice", "30000",
                        "5000000", "5000000", "analytics.fact_orders, analytics.fact_items",
                        "SELECT * FROM analytics.fact_orders o JOIN analytics.fact_items i ON o.id = i.id"));
            }
            if (sql.contains("system.query_log")) {
                return rows(List.of("large_join", "analytics", "2"));
            }
            return List.of();
        });

        AnomalyDetail detail = service.detail("large_join", null, 24, 10);

        assertThat(detail.items()).hasSize(1);
        assertThat(detail.items().getFirst().readRows()).isEqualTo(5_000_000);
        assertThat(detail.items().getFirst().table()).contains("fact_orders").contains("fact_items");
        assertThat(detail.items().getFirst().factJoin()).isTrue();
    }

    @Test
    void reportsTableRuleErrorOnlyFromTablesQueries() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("system.tables")) {
                return rows(List.of("non_replicated_table", "analytics", "3"));
            }
            if (sql.contains("system.query_log")) {
                throw new IllegalStateException("Table system.query_log doesn't exist");
            }
            return List.of();
        });

        AnomalySummary summary = service.summary();

        AnomalyRuleInfo slow = summary.rules().getFirst();
        assertThat(slow.count()).isZero();
        assertThat(slow.error()).contains("query_log");

        AnomalyRuleInfo tables = summary.rules().get(3);
        assertThat(tables.count()).isEqualTo(3);
        assertThat(tables.error()).isNull();
    }

    @Test
    void cachesTheSummaryForTheConfiguredTtl() {
        answer(defaultAnswer());

        service.summary();
        service.summary();

        // One aggregate query for query_log plus one for system.tables per node.
        verify(gateway, times(2)).query(any(), anyString());
    }

    @Test
    void rejectsUnknownRulesWithNotFound() {
        ResponseStatusException error = catchThrowableOfType(
                () -> service.detail("unknown_rule", null, 24, 10),
                ResponseStatusException.class);

        assertThat(error).isNotNull();
        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void clampsDetailWindowAndLimitAndFiltersDatabase() {
        answer(defaultAnswer());

        AnomalyDetail detail = service.detail("slow_sql", "analytics", 999, 9999);

        assertThat(detail.total()).isEqualTo(2);
        assertThat(detail.windowHours()).isEqualTo(168);
        assertThat(detail.database()).isEqualTo("analytics");
        assertThat(detail.items()).hasSize(1);
        assertThat(detail.items().getFirst().node()).isEqualTo("clickhouse1");
        assertThat(detail.items().getFirst().durationSeconds()).isEqualTo(90.0);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(gateway, times(2)).query(any(), sql.capture());
        String detailSql = sql.getAllValues().stream()
                .filter(value -> value.contains("ORDER BY query_duration_ms DESC"))
                .findFirst()
                .orElseThrow();

        assertThat(detailSql)
                .contains("INTERVAL 168 HOUR")
                .contains("LIMIT 500")
                .contains("database = 'analytics'");
    }

    @Test
    void fillsTimeseriesBucketsAndSumsCounts() {
        long bucket = Math.floorDiv(System.currentTimeMillis() / 1000, 3600) * 3600;
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("intDiv(toUnixTimestamp")) {
                return rows(List.of("slow_sql", Long.toString(bucket), "3"));
            }
            return List.of();
        });

        AnomalyTimeseries timeseries = service.timeseries(null, 24, 60);

        assertThat(timeseries.error()).isNull();
        assertThat(timeseries.buckets()).hasSize(25);
        assertThat(timeseries.series()).hasSize(5);
        assertThat(timeseries.series().getFirst().rule()).isEqualTo("slow_sql");
        assertThat(timeseries.series().getFirst().counts()).hasSize(25);
        assertThat(timeseries.series().getFirst().counts().stream().mapToLong(Long::longValue).sum())
                .isEqualTo(3);
        assertThat(timeseries.series().get(1).counts().stream().mapToLong(Long::longValue).sum())
                .isZero();
    }

    @Test
    void reportsErrorWhenTimeseriesQueryLogIsUnavailable() {
        answer(invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("system.query_log")) {
                throw new IllegalStateException("Table system.query_log doesn't exist");
            }
            return List.of();
        });

        AnomalyTimeseries timeseries = service.timeseries("analytics", 24, 60);

        assertThat(timeseries.error()).contains("query_log");
        assertThat(timeseries.buckets()).hasSize(25);
        assertThat(timeseries.series()).allSatisfy(series ->
                assertThat(series.counts().stream().mapToLong(Long::longValue).sum()).isZero());
    }

    private void answer(Answer<List<List<String>>> answer) {
        when(gateway.query(any(), anyString())).thenAnswer(answer);
    }

    private static Answer<List<List<String>>> defaultAnswer() {
        return invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("system.tables")) {
                if (sql.contains("count() AS cnt")) {
                    return rows(List.of("non_replicated_table", "analytics", "3"));
                }
                return rows(List.of("analytics", "events", "MergeTree", "50", "100000"));
            }
            if (sql.contains("system.query_log")) {
                if (sql.contains("intDiv(toUnixTimestamp")) {
                    long bucket = Math.floorDiv(System.currentTimeMillis() / 1000, 3600) * 3600;
                    return rows(List.of("slow_sql", Long.toString(bucket), "3"));
                }
                if (sql.contains("UNION ALL")) {
                    return rows(
                            List.of("slow_sql", "analytics", "2"),
                            List.of("error_sql", "analytics", "1"),
                            List.of("mutation", "analytics", "60"),
                            List.of("final_sql", "logs", "51"),
                            List.of("large_join", "analytics", "2"));
                }
                if (sql.contains("exception_code")) {
                    return rows(List.of("2026-11-28 10:00:00", "analytics", "alice", "47",
                            "Unknown identifier", "SELECT bad_column FROM analytics.events"));
                }
                if (sql.contains("query_kind, query_duration_ms")) {
                    return rows(List.of("2026-11-28 10:00:00", "analytics", "alice", "Mutation",
                            "100", "ALTER TABLE analytics.events DELETE WHERE 1"));
                }
                if (sql.contains("ORDER BY query_duration_ms DESC")) {
                    return rows(List.of("2026-11-28 10:00:00", "analytics", "alice", "90000",
                            "1000", "100", "SELECT * FROM analytics.events WHERE id = 1"));
                }
            }
            return List.of();
        };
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

    private static AnomalyProperties anomalyProperties(long slowThreshold) {
        return new AnomalyProperties(24, 60_000L, slowThreshold, 0L, 50L, 0L, 50L,
                0L, 2, 1_000_000L, Duration.ofSeconds(30));
    }
}
