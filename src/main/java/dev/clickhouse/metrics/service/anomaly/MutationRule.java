package dev.clickhouse.metrics.service.anomaly;

import dev.clickhouse.metrics.api.dto.AnomalyItem;
import dev.clickhouse.metrics.config.AnomalyProperties;
import dev.clickhouse.metrics.util.Rows;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * ALTER UPDATE/DELETE mutations executed against the cluster.
 */
public final class MutationRule implements HistoryAnomalyRule {

    private static final String AGGREGATE_SQL = """
            SELECT 'mutation' AS rule, database, count() AS cnt
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Mutation'
              AND :excluded
              :dbFilter
            GROUP BY database
            """;

    private static final String DETAIL_SQL = """
            SELECT event_time, database, user, query_kind, query_duration_ms, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Mutation'
              AND :excluded
              :dbFilter
            ORDER BY event_time DESC
            LIMIT :limit
            """;

    private static final String TIMESERIES_SQL = """
            SELECT 'mutation' AS rule,
                   intDiv(toUnixTimestamp(event_time), :bucketSeconds) * :bucketSeconds AS bucket,
                   count() AS cnt
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Mutation'
              AND :excluded
              :dbFilter
            GROUP BY bucket
            """;

    private final AnomalyProperties config;

    public MutationRule(AnomalyProperties config) {
        this.config = config;
    }

    @Override
    public String key() {
        return "mutation";
    }

    @Override
    public String title() {
        return "Mutations";
    }

    @Override
    public String description() {
        return "ALTER UPDATE/DELETE mutations · past " + AnomalySql.windowLabel(config)
                + " (alert > " + config.mutationThreshold() + ")";
    }

    @Override
    public String unit() {
        return "mutations";
    }

    @Override
    public long threshold() {
        return config.mutationThreshold();
    }

    @Override
    public String aggregateSql(AnomalyScope scope) {
        return AnomalySql.fill(AGGREGATE_SQL, scope, config.slowSqlMs(), 0);
    }

    @Override
    public String detailSql(AnomalyScope scope) {
        return AnomalySql.fill(DETAIL_SQL, scope, config.slowSqlMs(), 0);
    }

    @Override
    public String timeseriesSql(AnomalyScope scope, int bucketSeconds) {
        return AnomalySql.fill(TIMESERIES_SQL, scope, config.slowSqlMs(), bucketSeconds);
    }

    @Override
    public List<AnomalyItem> parseItems(String node, List<List<String>> rows) {
        List<AnomalyItem> items = new ArrayList<>();
        for (List<String> row : rows) {
            if (row.size() >= 6) {
                items.add(new AnomalyItem(node, AnomalySql.databaseName(Rows.cell(row, 1)), Rows.cell(row, 2),
                        Rows.cell(row, 0), Rows.cell(row, 3), Rows.parseLong(Rows.cell(row, 4)) / 1000.0,
                        null, null, null, null, null, null, null,
                        Rows.truncate(Rows.cell(row, 5), 2000), null));
            }
        }
        return items;
    }

    @Override
    public Comparator<AnomalyItem> detailOrder() {
        return Comparator.comparing(AnomalyItem::eventTime,
                Comparator.nullsLast(Comparator.reverseOrder()));
    }
}
