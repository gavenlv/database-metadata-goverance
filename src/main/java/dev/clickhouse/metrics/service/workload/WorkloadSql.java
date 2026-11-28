package dev.clickhouse.metrics.service.workload;

/**
 * SQL used by the workload breakdowns.
 */
final class WorkloadSql {

    static final String EXCLUDED_DATABASES =
            "database NOT IN ('system', 'information_schema', 'INFORMATION_SCHEMA')";

    static final String ACTIVE_USERS_SQL = """
            SELECT user,
                   count() AS activeQueries,
                   uniqExact(address) AS activeAddresses,
                   sum(memory_usage) AS activeMemoryBytes,
                   max(elapsed) AS longestQuerySeconds,
                   sum(read_rows) AS activeReadRows
            FROM system.processes
            WHERE query NOT LIKE '%system.processes%'
            GROUP BY user
            """;

    static final String CONFIGURED_USERS_SQL = """
            SELECT name FROM system.users
            """;

    static final String USER_USAGE_SQL = """
            SELECT user,
                   count() AS totalQueries,
                   countIf(type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')) AS failedQueries,
                   sum(query_duration_ms) AS totalTimeMs,
                   max(query_duration_ms) AS maxDurationMs,
                   sum(read_rows) AS readRows,
                   sum(written_rows) AS writtenRows,
                   max(memory_usage) AS peakMemoryBytes,
                   max(event_time) AS lastSeen
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('QueryFinish', 'ExceptionWhileProcessing', 'ExceptionBeforeStart')
            GROUP BY user
            ORDER BY totalQueries DESC
            LIMIT 100
            """;

    static final String STORAGE_SQL = """
            SELECT database,
                   uniqExact(`table`) AS tables,
                   count() AS parts,
                   sum(bytes_on_disk) AS storageBytes,
                   sum(rows) AS storageRows
            FROM system.parts
            WHERE active AND :excluded
            GROUP BY database
            """;

    static final String DATABASE_USAGE_SQL = """
            SELECT database,
                   count() AS totalQueries,
                   countIf(type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')) AS failedQueries,
                   sum(query_duration_ms) AS totalTimeMs,
                   sum(read_rows) AS readRows,
                   sum(written_rows) AS writtenRows,
                   uniqExact(user) AS users,
                   max(event_time) AS lastSeen
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('QueryFinish', 'ExceptionWhileProcessing', 'ExceptionBeforeStart')
              AND :excluded
            GROUP BY database
            ORDER BY totalTimeMs DESC
            LIMIT 100
            """;

    static final String ACTIVE_DATABASES_SQL = """
            SELECT current_database AS database, count() AS activeQueries
            FROM system.processes
            WHERE query NOT LIKE '%system.processes%'
            GROUP BY current_database
            """;

    static final String LOW_PERF_SQL = """
            SELECT event_time, database, user, query_duration_ms, read_rows, result_rows,
                   read_bytes, memory_usage, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Select'
              AND read_rows >= :minReadRows
              AND result_rows <= read_rows * :maxRatio
              AND :excluded
              :dbFilter
            ORDER BY read_rows DESC
            LIMIT :limit
            """;

    static final String USER_DATABASE_SQL = """
            SELECT database,
                   count() AS totalQueries,
                   countIf(type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')) AS failedQueries,
                   sum(query_duration_ms) AS totalTimeMs,
                   sum(read_rows) AS readRows,
                   max(event_time) AS lastSeen
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND user = :user
              AND type IN ('QueryFinish', 'ExceptionWhileProcessing', 'ExceptionBeforeStart')
              AND :excluded
            GROUP BY database
            ORDER BY totalTimeMs DESC
            LIMIT 50
            """;

    static final String USER_SLOW_SQL = """
            SELECT event_time, database, query_duration_ms, memory_usage, read_rows, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND user = :user
              AND type = 'QueryFinish'
            ORDER BY query_duration_ms DESC
            LIMIT :limit
            """;

    private WorkloadSql() {
    }

    static String dbFilter(String database) {
        if (database == null) {
            return "";
        }
        return "AND database = '" + escape(database) + "'";
    }

    static String userFilter(String user) {
        return "'" + escape(user) + "'";
    }

    /**
     * Replaces the raw ClickHouse error with an actionable message when query_log is not enabled.
     */
    static String historyError(String raw) {
        if (raw == null) {
            return null;
        }
        if (raw.contains("query_log")) {
            return "system.query_log is not enabled on this server; historical counters are unavailable.";
        }
        return raw;
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }
}
