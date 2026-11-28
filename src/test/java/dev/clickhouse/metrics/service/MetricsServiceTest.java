package dev.clickhouse.metrics.service;

import dev.clickhouse.metrics.api.dto.History;
import dev.clickhouse.metrics.api.dto.NodeMetrics;
import dev.clickhouse.metrics.api.dto.Snapshot;
import dev.clickhouse.metrics.api.dto.TableStat;
import dev.clickhouse.metrics.clickhouse.ParallelClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.service.metrics.HistoryStore;
import dev.clickhouse.metrics.service.metrics.NodeProbe;
import dev.clickhouse.metrics.service.metrics.TableService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MetricsServiceTest {

    private QueryGateway gateway;
    private MetricsService service;

    @BeforeEach
    void setUp() {
        gateway = mock(QueryGateway.class);
        ClickHouseProperties properties = clickHouseProperties();
        service = new MetricsService(
                new NodeProbe(gateway),
                new HistoryStore(properties),
                new TableService(gateway, properties),
                new ParallelClusterQueryExecutor(),
                properties);
    }

    @Test
    void buildsSnapshotAndClusterTotalsFromOneNode() {
        answer(defaultAnswer());

        service.collect();

        Snapshot snapshot = service.snapshot();
        assertThat(snapshot.nodes()).hasSize(1);

        NodeMetrics node = snapshot.nodes().getFirst();
        assertThat(node.name()).isEqualTo("clickhouse1");
        assertThat(node.host()).isEqualTo("node-1");
        assertThat(node.version()).isEqualTo("25.12.1.1");
        assertThat(node.online()).isTrue();
        assertThat(node.runningQueries()).isEqualTo(2);
        assertThat(node.tcpConnections()).isEqualTo(3);
        assertThat(node.httpConnections()).isEqualTo(4);
        assertThat(node.memoryTrackingBytes()).isEqualTo(5_000_000);
        assertThat(node.memoryResidentBytes()).isEqualTo(6_000_000);

        assertThat(snapshot.totals().nodesOnline()).isEqualTo(1);
        assertThat(snapshot.totals().totalQueries()).isEqualTo(100);
        assertThat(snapshot.totals().failedQueries()).isEqualTo(1);
        assertThat(snapshot.totals().diskTotalBytes()).isEqualTo(1_000_000);
        assertThat(snapshot.totals().diskUsedBytes()).isEqualTo(750_000);

        assertThat(snapshot.queries()).hasSize(1);
        assertThat(snapshot.queries().getFirst().query()).isEqualTo("SELECT 1");
        assertThat(service.health().status()).isEqualTo("UP");
        assertThat(service.health().nodesOnline()).isEqualTo(1);
    }

    @Test
    void exposesCollectedSamplesThroughHistory() {
        answer(defaultAnswer());

        service.collect();
        History history = service.history(15, 180);

        assertThat(history.timestamps()).hasSize(1);
        assertThat(history.nodes()).hasSize(1);
        assertThat(history.nodes().getFirst().name()).isEqualTo("clickhouse1");
        assertThat(history.totalRunningQueries().getFirst()).isEqualTo(2.0);
        assertThat(history.totalTcpConnections().getFirst()).isEqualTo(3.0);
        assertThat(history.totalHttpConnections().getFirst()).isEqualTo(4.0);
    }

    @Test
    void servesTablesFromCacheAndAppliesTheLimit() {
        answer(defaultAnswer());

        List<TableStat> first = service.tables(1);
        List<TableStat> second = service.tables(5);

        assertThat(first).hasSize(1);
        assertThat(first.getFirst().database()).isEqualTo("analytics");
        assertThat(first.getFirst().bytes()).isEqualTo(100_000);
        assertThat(second).hasSize(1);
        verify(gateway, times(1)).query(any(), contains("system.parts"));
    }

    @Test
    void marksNodeOfflineAndReportsDownWhenClickHouseIsUnreachable() {
        when(gateway.query(any(), anyString()))
                .thenThrow(new IllegalStateException("connection refused"));

        service.collect();

        Snapshot snapshot = service.snapshot();
        assertThat(snapshot.nodes()).hasSize(1);
        assertThat(snapshot.nodes().getFirst().online()).isFalse();
        assertThat(snapshot.nodes().getFirst().error()).contains("connection refused");
        assertThat(snapshot.queries()).isEmpty();
        assertThat(service.health().status()).isEqualTo("DOWN");
        assertThat(service.health().nodesOnline()).isZero();
    }

    private void answer(Answer<List<List<String>>> answer) {
        when(gateway.query(any(), anyString())).thenAnswer(answer);
    }

    private static Answer<List<List<String>>> defaultAnswer() {
        return invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("hostName()")) {
                return rows(List.of("node-1", "25.12.1.1", "3600"));
            }
            if (sql.contains("system.disks")) {
                return rows(List.of("default", "/var/lib/clickhouse", "1000000", "250000"));
            }
            if (sql.contains("FROM system.metrics")) {
                return rows(
                        List.of("metric", "Query", "2"),
                        List.of("metric", "TCPConnection", "3"),
                        List.of("metric", "HTTPConnection", "4"),
                        List.of("metric", "MemoryTracking", "5000000"),
                        List.of("async", "MemoryResident", "6000000"),
                        List.of("event", "Query", "100"),
                        List.of("event", "FailedQuery", "1"),
                        List.of("event", "QueryTimeMicroseconds", "200000"));
            }
            if (sql.contains("system.processes")) {
                return rows(List.of("q1", "alice", "127.0.0.1:5000", "2.0", "1024", "10",
                        "2048", "SELECT 1"));
            }
            if (sql.contains("system.parts")) {
                return rows(List.of("analytics", "events", "100000", "50", "3"));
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
}
