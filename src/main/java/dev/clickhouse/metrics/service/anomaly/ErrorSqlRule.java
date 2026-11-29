package dev.clickhouse.metrics.service.anomaly;

import dev.clickhouse.metrics.api.dto.AnomalyItem;
import dev.clickhouse.metrics.config.AnomalyProperties;
import dev.clickhouse.metrics.util.Rows;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Queries that ended with an exception.
 */
public final class ErrorSqlRule implements HistoryAnomalyRule {

    private static final String AGGREGATE_SQL = """
            SELECT 'error_sql' AS rule, database, count() AS cnt
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')
              AND :excluded
              :dbFilter
            GROUP BY database
            """;

    private static final String DETAIL_SQL = """
            SELECT event_time, database, user, exception_code, exception, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')
              AND :excluded
              :dbFilter
            ORDER BY event_time DESC
            LIMIT :limit
            """;

    private static final String TIMESERIES_SQL = """
            SELECT 'error_sql' AS rule,
                   intDiv(toUnixTimestamp(event_time), :bucketSeconds) * :bucketSeconds AS bucket,
                   count() AS cnt
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')
              AND :excluded
              :dbFilter
            GROUP BY bucket
            """;

    private final AnomalyProperties config;

    public ErrorSqlRule(AnomalyProperties config) {
        this.config = config;
    }

    @Override
    public String key() {
        return "error_sql";
    }

    @Override
    public String title() {
        return "Failed queries";
    }

    @Override
    public String description() {
        return "Queries that ended with an error · past " + AnomalySql.windowLabel(config);
    }

    @Override
    public String unit() {
        return "queries";
    }

    @Override
    public long threshold() {
        return config.errorSqlThreshold();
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
                String exception = Rows.cell(row, 3) + ": " + Rows.cell(row, 4);
                items.add(new AnomalyItem(node, AnomalySql.databaseName(Rows.cell(row, 1)), Rows.cell(row, 2),
                        Rows.cell(row, 0), null, null, null, null,
                        Rows.truncate(exception, 500), null, null, null, null,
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
