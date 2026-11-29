package dev.clickhouse.metrics.service.anomaly;

import dev.clickhouse.metrics.api.dto.AnomalyItem;
import dev.clickhouse.metrics.config.AnomalyProperties;
import dev.clickhouse.metrics.util.Rows;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * MergeTree tables that are not replicated.
 */
public final class NonReplicatedTableRule implements AnomalyRule {

    private static final String AGGREGATE_SQL = """
            SELECT 'non_replicated_table' AS rule, database, count() AS cnt
            FROM system.tables
            WHERE engine LIKE '%MergeTree'
              AND engine NOT LIKE 'Replicated%'
              AND is_temporary = 0
              AND :excluded
              :dbFilter
            GROUP BY database
            """;

    private static final String DETAIL_SQL = """
            SELECT database, name, engine, ifNull(total_rows, 0) AS rows, ifNull(total_bytes, 0) AS bytes
            FROM system.tables
            WHERE engine LIKE '%MergeTree'
              AND engine NOT LIKE 'Replicated%'
              AND is_temporary = 0
              AND :excluded
              :dbFilter
            ORDER BY bytes DESC
            LIMIT :limit
            """;

    private final AnomalyProperties config;

    public NonReplicatedTableRule(AnomalyProperties config) {
        this.config = config;
    }

    @Override
    public String key() {
        return "non_replicated_table";
    }

    @Override
    public String title() {
        return "Non-replicated tables";
    }

    @Override
    public String description() {
        return "MergeTree tables without replication (alert > "
                + config.nonReplicatedThreshold() + ")";
    }

    @Override
    public String unit() {
        return "tables";
    }

    @Override
    public long threshold() {
        return config.nonReplicatedThreshold();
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
    public List<AnomalyItem> parseItems(String node, List<List<String>> rows) {
        List<AnomalyItem> items = new ArrayList<>();
        for (List<String> row : rows) {
            if (row.size() >= 5) {
                items.add(new AnomalyItem(node, AnomalySql.databaseName(Rows.cell(row, 0)), null, null,
                        null, null, null, null, null, Rows.cell(row, 1), Rows.cell(row, 2),
                        Rows.parseLong(Rows.cell(row, 3)), Rows.parseLong(Rows.cell(row, 4)), null, null));
            }
        }
        return items;
    }

    @Override
    public Comparator<AnomalyItem> detailOrder() {
        return Comparator.comparing(AnomalyItem::tableBytes,
                Comparator.nullsLast(Comparator.reverseOrder()));
    }
}
