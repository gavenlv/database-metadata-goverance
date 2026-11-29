package dev.clickhouse.metrics.service.metadata;

import dev.clickhouse.metrics.api.dto.MetadataAlertItem;
import dev.clickhouse.metrics.api.dto.MetadataAlertReport;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
                clickHouseProperties(), new MetadataProperties(null, null, null, null, null,
                        100, Duration.ofSeconds(30)));
    }

    @Test
    void buildsOverviewWithGovernanceCountersAndUsers() {
        answer(defaultAnswer(true));

        MetadataOverview overview = service.overview(24);

        assertThat(overview.databaseCount()).isEqualTo(2);
        assertThat(overview.tableCount()).isEqualTo(2);
        assertThat(overview.viewCount()).isEqualTo(3);
        assertThat(overview.dictionaryCount()).isZero();
        assertThat(overview.columnCount()).isEqualTo(6);
        assertThat(overview.totalRows()).isEqualTo(100_050);
        assertThat(overview.totalBytes()).isEqualTo(5_000_100);
        assertThat(overview.namingViolations()).isEqualTo(3);
        assertThat(overview.namingPrefixViolations()).isEqualTo(1);
        assertThat(overview.namingSuffixViolations()).isEqualTo(1);
        assertThat(overview.missingTableComments()).isEqualTo(1);
        assertThat(overview.missingColumnComments()).isEqualTo(2);
        assertThat(overview.alertCount()).isEqualTo(6);
        assertThat(overview.namingRule()).contains("stg_", "_v", "_mv", "_rmt");
        assertThat(overview.error()).isNull();

        assertThat(overview.databases()).hasSize(2);
        assertThat(overview.databases().getFirst().database()).isEqualTo("analytics");
        assertThat(overview.databases().getFirst().tables()).isEqualTo(2);
        assertThat(overview.databases().getFirst().views()).isEqualTo(1);
        assertThat(overview.databases().getFirst().namingPrefixViolations()).isEqualTo(1);
        assertThat(overview.databases().getFirst().alertCount()).isEqualTo(5);
        assertThat(overview.databases().get(1).database()).isEqualTo("raw");
        assertThat(overview.databases().get(1).namingSuffixViolations()).isEqualTo(1);
        assertThat(overview.databases().get(1).alertCount()).isEqualTo(1);

        assertThat(overview.usageAvailable()).isTrue();
        assertThat(overview.usageError()).isNull();
        assertThat(overview.users()).hasSize(1);
        assertThat(overview.users().getFirst().user()).isEqualTo("alice");
        assertThat(overview.users().getFirst().objects()).isEqualTo(2);
    }

    @Test
    void filtersObjectsByDatabaseTypeAndSearch() {
        answer(defaultAnswer(true));

        MetadataObjectReport analytics = service.objects("analytics", "all", null, 10);
        assertThat(analytics.total()).isEqualTo(3);
        assertThat(analytics.alertCount()).isEqualTo(5);

        MetadataObjectReport raw = service.objects("raw", "all", null, 10);
        assertThat(raw.total()).isEqualTo(2);

        MetadataObjectReport tables = service.objects(null, "table", null, 10);
        assertThat(tables.total()).isEqualTo(2);
        assertThat(tables.objects()).extracting(MetadataObject::name)
                .containsExactlyInAnyOrder("dwd_events_rmt", "events");

        MetadataObjectReport views = service.objects(null, "view", null, 10);
        assertThat(views.total()).isEqualTo(3);

        MetadataObjectReport search = service.objects(null, "all", "user", 10);
        assertThat(search.total()).isEqualTo(1);
        assertThat(search.objects().getFirst().name()).isEqualTo("ads_user_events_v");
        assertThat(search.objects().getFirst().missingTableComment()).isTrue();
    }

    @Test
    void returnsDetailWithNamingAndDescriptionAlerts() {
        answer(defaultAnswer(true));

        MetadataObjectDetail compliant = service.object("analytics", "dwd_events_rmt").orElseThrow();
        assertThat(compliant.type()).isEqualTo("table");
        assertThat(compliant.engine()).isEqualTo("ReplicatedMergeTree");
        assertThat(compliant.namingOk()).isFalse();
        assertThat(compliant.columns()).hasSize(2);
        assertThat(compliant.columns().get(1).name()).isEqualTo("BadName");
        assertThat(compliant.columns().get(1).namingOk()).isFalse();
        assertThat(compliant.alerts()).extracting(alert -> alert.type())
                .containsExactly("naming", "missing_column_comment");
        assertThat(compliant.error()).isNull();

        MetadataObjectDetail view = service.object("analytics", "ads_user_events_v").orElseThrow();
        assertThat(view.type()).isEqualTo("view");
        assertThat(view.alerts()).extracting(alert -> alert.type())
                .containsExactly("missing_table_comment", "missing_column_comment");

        MetadataObjectDetail prefix = service.object("analytics", "events").orElseThrow();
        assertThat(prefix.alerts()).extracting(alert -> alert.type())
                .containsExactly("naming_prefix");
        assertThat(prefix.alerts().getFirst().message()).contains("layer prefix");
    }

    @Test
    void returnsEmptyDetailForUnknownObject() {
        answer(defaultAnswer(true));

        Optional<MetadataObjectDetail> detail = service.object("analytics", "missing");

        assertThat(detail).isEmpty();
    }

    @Test
    void listsAlertsByDatabaseAndType() {
        answer(defaultAnswer(true));

        MetadataAlertReport analytics = service.alerts("analytics", "all", 100);
        assertThat(analytics.total()).isEqualTo(5);
        assertThat(analytics.counts())
                .containsEntry("naming_prefix", 1L)
                .containsEntry("naming", 1L)
                .containsEntry("missing_table_comment", 1L)
                .containsEntry("missing_column_comment", 2L);
        assertThat(analytics.alerts()).extracting(MetadataAlertItem::database)
                .containsOnly("analytics");

        MetadataAlertReport naming = service.alerts(null, "naming", 100);
        assertThat(naming.total()).isEqualTo(3);
        assertThat(naming.alerts()).extracting(MetadataAlertItem::type)
                .contains("naming_prefix", "naming_suffix", "naming");

        MetadataAlertReport description = service.alerts(null, "description", 100);
        assertThat(description.total()).isEqualTo(3);

        MetadataAlertReport raw = service.alerts("raw", "all", 100);
        assertThat(raw.total()).isEqualTo(1);
        assertThat(raw.alerts().getFirst().object()).isEqualTo("dws_sales");
        assertThat(raw.alerts().getFirst().type()).isEqualTo("naming_suffix");
        assertThat(raw.error()).isNull();
    }

    @Test
    void keepsInventoryWhenQueryLogIsMissing() {
        answer(defaultAnswer(false));

        MetadataOverview overview = service.overview(24);

        assertThat(overview.tableCount()).isEqualTo(2);
        assertThat(overview.alertCount()).isEqualTo(6);
        assertThat(overview.usageAvailable()).isFalse();
        assertThat(overview.usageError()).contains("query_log");
        assertThat(overview.users()).isEmpty();
        assertThat(overview.error()).isNull();
    }

    private void answer(Answer<List<List<String>>> answer) {
        when(gateway.query(any(), anyString())).thenAnswer(answer);
    }

    private static final Pattern DB_FILTER = Pattern.compile("AND database = '([^']+)'");

    private static Answer<List<List<String>>> defaultAnswer(boolean queryLogAvailable) {
        return invocation -> {
            String sql = invocation.getArgument(1);
            if (sql.contains("create_table_query")) {
                return filterDatabase(sql, List.of(
                        List.of("analytics", "dwd_events_rmt", "ReplicatedMergeTree", "100000", "5000000",
                                "event log", "2026-11-28 10:00:00",
                                "CREATE TABLE analytics.dwd_events_rmt (`id` UInt64) "
                                        + "ENGINE = ReplicatedMergeTree('/ch/{shard}/events', '{replica}')"),
                        List.of("analytics", "ads_user_events_v", "View", "0", "0", "",
                                "2026-11-28 10:00:00",
                                "CREATE VIEW analytics.ads_user_events_v AS SELECT * FROM analytics.dwd_events_rmt"),
                        List.of("analytics", "events", "MergeTree", "50", "100", "event source",
                                "2026-11-28 10:00:00",
                                "CREATE TABLE analytics.events (`id` UInt64) ENGINE = MergeTree ORDER BY id"),
                        List.of("raw", "stg_orders_mv", "MaterializedView", "0", "0",
                                "order materialization", "2026-11-28 10:00:00",
                                "CREATE MATERIALIZED VIEW raw.stg_orders_mv ENGINE = MergeTree ORDER BY id AS SELECT 1"),
                        List.of("raw", "dws_sales", "View", "0", "0", "sales view",
                                "2026-11-28 10:00:00",
                                "CREATE VIEW raw.dws_sales AS SELECT 1")));
            }
            if (sql.contains("FROM system.columns")) {
                return filterDatabase(sql, List.of(
                        List.of("analytics", "dwd_events_rmt", "id", "UInt64", "primary key", "1", "", "", "1", "1"),
                        List.of("analytics", "dwd_events_rmt", "BadName", "String", "", "2", "", "", "0", "0"),
                        List.of("analytics", "ads_user_events_v", "id", "UInt64", "", "1", "", "", "0", "0"),
                        List.of("analytics", "events", "id", "UInt64", "identifier", "1", "", "", "1", "1"),
                        List.of("raw", "stg_orders_mv", "order_id", "UInt64", "order id", "1", "", "", "0", "0"),
                        List.of("raw", "dws_sales", "id", "UInt64", "id", "1", "", "", "0", "0")));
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

    private static List<List<String>> filterDatabase(String sql, List<List<String>> rows) {
        Matcher matcher = DB_FILTER.matcher(sql);
        if (!matcher.find()) {
            return rows;
        }
        String database = matcher.group(1);
        return rows.stream().filter(row -> database.equals(row.getFirst())).toList();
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
