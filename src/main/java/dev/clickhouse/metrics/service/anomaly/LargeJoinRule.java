package dev.clickhouse.metrics.service.anomaly;

import dev.clickhouse.metrics.api.dto.AnomalyItem;
import dev.clickhouse.metrics.config.AnomalyProperties;
import dev.clickhouse.metrics.util.Rows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * SELECT queries that join two or more tables and scan a large amount of rows.
 *
 * <p>Large fact-to-fact joins are flagged separately: they usually belong to an ETL job rather
 * than to an interactive dashboard query.
 */
public final class LargeJoinRule implements HistoryAnomalyRule {

    private static final String AGGREGATE_SQL = """
            SELECT 'large_join' AS rule, database, count() AS cnt
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Select'
              AND length(tables) >= :largeJoinMinTables
              AND read_rows >= :largeJoinMinReadRows
              AND :excluded
              :dbFilter
            GROUP BY database
            """;

    private static final String DETAIL_SQL = """
            SELECT event_time, database, user, query_duration_ms, memory_usage, read_rows,
                   arrayStringConcat(tables, ', ') AS joined_tables, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Select'
              AND length(tables) >= :largeJoinMinTables
              AND read_rows >= :largeJoinMinReadRows
              AND :excluded
              :dbFilter
            ORDER BY read_rows DESC
            LIMIT :limit
            """;

    private static final String TIMESERIES_SQL = """
            SELECT 'large_join' AS rule,
                   intDiv(toUnixTimestamp(event_time), :bucketSeconds) * :bucketSeconds AS bucket,
                   count() AS cnt
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Select'
              AND length(tables) >= :largeJoinMinTables
              AND read_rows >= :largeJoinMinReadRows
              AND :excluded
              :dbFilter
            GROUP BY bucket
            """;

    private final AnomalyProperties config;

    public LargeJoinRule(AnomalyProperties config) {
        this.config = config;
    }

    @Override
    public String key() {
        return "large_join";
    }

    @Override
    public String title() {
        return "Large joins";
    }

    @Override
    public String description() {
        return "SELECT joins of >= " + config.largeJoinMinTables() + " tables scanning >= "
                + config.largeJoinMinReadRows() + " rows · past " + AnomalySql.windowLabel(config)
                + " (alert > " + config.largeJoinThreshold() + ")";
    }

    @Override
    public String unit() {
        return "queries";
    }

    @Override
    public long threshold() {
        return config.largeJoinThreshold();
    }

    @Override
    public String aggregateSql(AnomalyScope scope) {
        return fill(AGGREGATE_SQL, scope);
    }

    @Override
    public String detailSql(AnomalyScope scope) {
        return fill(DETAIL_SQL, scope);
    }

    @Override
    public String timeseriesSql(AnomalyScope scope, int bucketSeconds) {
        return fill(TIMESERIES_SQL, scope)
                .replace(":bucketSeconds", Integer.toString(bucketSeconds));
    }

    private String fill(String template, AnomalyScope scope) {
        return AnomalySql.fill(template, scope, config.slowSqlMs(), 0)
                .replace(":largeJoinMinTables", Integer.toString(config.largeJoinMinTables()))
                .replace(":largeJoinMinReadRows", Long.toString(config.largeJoinMinReadRows()));
    }

    @Override
    public List<AnomalyItem> parseItems(String node, List<List<String>> rows) {
        List<AnomalyItem> items = new ArrayList<>();
        for (List<String> row : rows) {
            if (row.size() >= 8) {
                String tables = Rows.cell(row, 6);
                items.add(new AnomalyItem(node, AnomalySql.databaseName(Rows.cell(row, 1)),
                        Rows.cell(row, 2), Rows.cell(row, 0), null,
                        Rows.parseLong(Rows.cell(row, 3)) / 1000.0,
                        Rows.parseLong(Rows.cell(row, 4)), Rows.parseLong(Rows.cell(row, 5)),
                        null, Rows.truncate(tables, 500), null, null, null,
                        Rows.truncate(Rows.cell(row, 7), 2000), isFactToFact(tables)));
            }
        }
        return items;
    }

    @Override
    public Comparator<AnomalyItem> detailOrder() {
        return Comparator.comparing(AnomalyItem::readRows,
                Comparator.nullsLast(Comparator.reverseOrder()));
    }

    /**
     * True when every joined table looks like a fact table. Such joins are expected in ETL only.
     */
    static boolean isFactToFact(String joinedTables) {
        if (joinedTables == null || joinedTables.isBlank()) {
            return false;
        }
        List<String> tables = Arrays.stream(joinedTables.split(","))
                .map(String::trim)
                .filter(name -> !name.isEmpty())
                .toList();
        return tables.size() >= 2 && tables.stream().allMatch(LargeJoinRule::isFactTable);
    }

    private static boolean isFactTable(String qualifiedName) {
        String name = qualifiedName;
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            name = name.substring(dot + 1);
        }
        name = name.toLowerCase(Locale.ROOT);
        return name.startsWith("fact") || name.startsWith("fct") || name.contains("_fact_");
    }
}
