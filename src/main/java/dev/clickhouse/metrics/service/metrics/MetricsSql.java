package dev.clickhouse.metrics.service.metrics;

/**
 * SQL executed by the metrics collector.
 */
final class MetricsSql {

    static final String OVERVIEW_SQL = "SELECT hostName(), version(), uptime()";

    static final String METRICS_SQL = """
            SELECT 'metric' AS kind, metric AS name, toString(value) AS value FROM system.metrics
            UNION ALL
            SELECT 'event' AS kind, event AS name, toString(value) AS value FROM system.events
            UNION ALL
            SELECT 'async' AS kind, metric AS name, toString(value) AS value FROM system.asynchronous_metrics
            """;

    static final String DISKS_SQL = """
            SELECT name, path, total_space, free_space FROM system.disks WHERE total_space > 0
            """;

    static final String PROCESSES_SQL = """
            SELECT query_id, user, address, elapsed, memory_usage, read_rows, read_bytes, query
            FROM system.processes
            WHERE query NOT LIKE '%system.processes%'
              AND query NOT LIKE '%system.metrics%'
              AND query NOT LIKE '%system.events%'
            ORDER BY elapsed DESC
            LIMIT 30
            """;

    static final String TABLES_SQL = """
            SELECT database, `table`, sum(bytes_on_disk) AS bytes, sum(rows) AS rows, count() AS parts
            FROM system.parts
            WHERE active AND database NOT IN ('system', 'information_schema', 'INFORMATION_SCHEMA')
            GROUP BY database, `table`
            ORDER BY bytes DESC
            LIMIT 50
            """;

    private MetricsSql() {
    }
}
