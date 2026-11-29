package dev.clickhouse.metrics.service.metadata;

import dev.clickhouse.metrics.api.dto.MetadataObject;
import dev.clickhouse.metrics.api.dto.MetadataObjectDetail;
import dev.clickhouse.metrics.api.dto.MetadataObjectReport;
import dev.clickhouse.metrics.api.dto.MetadataOverview;
import dev.clickhouse.metrics.clickhouse.ParallelClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.config.MetadataProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MetadataServiceTest {

    private QueryGateway gateway;
    private MetadataService service;

    @BeforeEach
    void setUp() {
        gateway = mock(QueryGateway.class);
        service = new MetadataService(gateway, new ParallelClusterQueryExecutor(),
                clickHouseProperties(), new MetadataProperties(null, 100, Duration.ofSeconds(30)));
    }

    @Test
    void buildsOverviewWithGovernanceCountersAndUsers() {
        answer(defaultAnswer(true));

        MetadataOverview overview = service.overview(24);

        assertThat(overview.databaseCount()).isEqualTo(1);
        assertThat(overview.tableCount()).isEqualTo(1);
        assertThat(overview.viewCount()).isEqualTo(1);
        assertThat(overview.dictionaryCount()).isZero();
        assertThat(overview.columnCount()).isEqualTo(3);
        assertThat(overview.totalRows()).isEqualTo(100_000);
        assertThat(overview.totalBytes()).isEqualTo(5_000_000);
        assertThat(overview.namingViolations()).isEqualTo(1);
        assertThat(overview.missingTableComments()).isEqualTo(1);
        assertThat(overview.missingColumnComments()).isEqualTo(2);
        assertThat(overview.alertCount()).isEqualTo(4);
        assertThat(overview.error()).isNull();

        assertThat(overview.databases()).hasSize(1);
        assertThat(overview.databases().getFirst().database()).isEqualTo("analytics");
        assertThat(overview.databases().getFirst().tables()).isEqualTo(1);
        assertThat(overview.databases().getFirst().views()).isEqualTo(1);

        assertThat(overview.usageAvailable()).isTrue();
        assertThat(overview.usageError()).isNull();
        assertThat(overview.users()).hasSize(1);
        assertThat(overview.users().getFirst().user()).isEqualTo("alice");
        assertThat(overview.users().getFirst().objects()).isEqualTo(2);
    }

    @Test
    void filtersObjectsByTypeAndSearch() {
        answer(defaultAnswer(true));

        MetadataObjectReport tables = service.objects("analytics", "table", null, 10);
        assertThat(tables.total()).isEqualTo(1);
        assertThat(tables.objects()).extracting(MetadataObject::name).containsExactly("events");

        MetadataObjectReport views = service.objects("analytics", "view", null, 10);
        assertThat(views.total()).isEqualTo(1);
        assertThat(views.objects()).extracting(MetadataObject::name).containsExactly("user_events");

        MetadataObjectReport search = service.objects(null, "all", "user", 10);
        assertThat(search.total()).isEqualTo(1);
        assertThat(search.objects().getFirst().name()).isEqualTo("user_events");
        assertThat(search.objects().getFirst().missingTableComment()).isTrue();
    }

    @Test
    void returnsDetailWithDdlColumnsAndAlerts() {
        answer(defaultAnswer(true));

        MetadataObjectDetail detail = service.object("analytics", "events").orElseThrow();

        assertThat(detail.database()).isEqualTo("analytics");
        assertThat(detail.name()).isEqualTo("events");
        assertThat(detail.type()).isEqualTo("table");
        assertThat(detail.engine()).isEqualTo("MergeTree");
        assertThat(detail.createTableQuery()).contains("CREATE TABLE");
        assertThat(detail.namingOk()).isFalse();
        assertThat(detail.columns()).hasSize(2);
        assertThat(detail.columns().get(1).name()).isEqualTo("BadName");
        assertThat(detail.columns().get(1).namingOk()).isFalse();
        assertThat(detail.alerts()).hasSize(2);
        assertThat(detail.alerts()).extracting(alert -> alert.type())
                .containsExactly("naming", "missing_column_comment");
        assertThat(detail.error()).isNull();
    }

    @Test
    void returnsEmptyDetailForUnknownObject() {
        answer(defaultAnswer(true));

        Optional<MetadataObjectDetail> detail = service.object("analytics", "missing");

        assertThat(detail).isEmpty();
    }

    @Test
    void keepsInventoryWhenQueryLogIsMissing() {
        answer(defaultAnswer(false));

        MetadataOverview overview = service.overview(24);

        assertThat(overview.tableCount()).isEqualTo(1);
        assertThat(overview.alertCount()).isEqualTo(4);
        assertThat(overview.usageAvailable()).isFalse();
        assertThat(overview.usageError()).contains("query_log");
        assertThat(overview.users()).isEmpty();
        assertThat(overview.error()).isNull();
    }

    private void answer(Answer<List<List<String>>> answer) {
        when(gateway.query(any(), anyString())).thenAnswer(answer);
    }

    private static Answer<List<List<String>>> defaultAnswer(boolean queryLogAvailable) {
        return invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("create_table_query")) {
                return List.of(
                        List.of("analytics", "events", "MergeTree", "100000", "5000000",
                                "event log", "2026-11-28 10:00:00",
                                "CREATE TABLE analytics.events (`id` UInt64) ENGINE = MergeTree"),
                        List.of("analytics", "user_events", "View", "0", "0", "",
                                "2026-11-28 10:00:00",
                                "CREATE VIEW analytics.user_events AS SELECT * FROM analytics.events"));
            }
            if (sql.contains("FROM system.columns")) {
                return List.of(
                        List.of("analytics", "events", "id", "UInt64", "primary key", "1", "", "", "1", "1"),
                        List.of("analytics", "events", "BadName", "String", "", "2", "", "", "0", "0"),
                        List.of("analytics", "user_events", "id", "UInt64", "", "1", "", "", "0", "0"));
            }
            if (sql.contains("arrayJoin(tables)")) {
                if (!queryLogAvailable) {
                    throw new IllegalStateException("Table system.query_log doesn't exist");
                }
                return List.of(List.of("alice", "2", "1", "10", "2026-11-28 10:00:00"));
            }
            return List.of();
        };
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
