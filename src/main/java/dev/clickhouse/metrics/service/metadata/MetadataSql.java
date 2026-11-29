package dev.clickhouse.metrics.service.metadata;

/**
 * SQL used by the metadata governance views.
 */
final class MetadataSql {

    static final String EXCLUDED_DATABASES =
            "database NOT IN ('system', 'information_schema', 'INFORMATION_SCHEMA')";

    static final String TABLES_SQL = """
            SELECT database, name, engine,
                   ifNull(total_rows, 0) AS rows,
                   ifNull(total_bytes, 0) AS bytes,
                   comment,
                   metadata_modification_time,
                   create_table_query
            FROM system.tables
            WHERE :excluded
              :dbFilter
              :objectFilter
            ORDER BY database, name
            LIMIT :limit
            """;

    static final String COLUMNS_SQL = """
            SELECT database, `table`, name, type, comment, position,
                   default_kind, default_expression, is_in_primary_key, is_in_sorting_key
            FROM system.columns
            WHERE :excluded
              :dbFilter
              :objectFilter
            ORDER BY database, `table`, position
            LIMIT :limit
            """;

    /**
     * Distinct objects each user touched in the window. ClickHouse has no object ownership, so
     * this usage view is the closest answer to "objects per user".
     */
    static final String OBJECTS_BY_USER_SQL = """
            SELECT user,
                   uniqExact(arrayJoin(tables)) AS objects,
                   uniqExact(database) AS databases,
                   count() AS queries,
                   max(event_time) AS lastSeen
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND length(tables) > 0
            GROUP BY user
            ORDER BY objects DESC
            LIMIT 100
            """;

    private MetadataSql() {
    }

    static String tablesSql(String database, String table, int limit) {
        return TABLES_SQL
                .replace(":excluded", EXCLUDED_DATABASES)
                .replace(":dbFilter", dbFilter(database))
                .replace(":objectFilter", table == null ? "" : "AND name = '" + escape(table) + "'")
                .replace(":limit", Integer.toString(limit));
    }

    static String columnsSql(String database, String table, int limit) {
        return COLUMNS_SQL
                .replace(":excluded", EXCLUDED_DATABASES)
                .replace(":dbFilter", dbFilter(database))
                .replace(":objectFilter", table == null ? "" : "AND `table` = '" + escape(table) + "'")
                .replace(":limit", Integer.toString(limit));
    }

    static String objectsByUserSql(int hours) {
        return OBJECTS_BY_USER_SQL.replace(":hours", Integer.toString(hours));
    }

    private static String dbFilter(String database) {
        if (database == null || database.isBlank()) {
            return "";
        }
        return "AND database = '" + escape(database) + "'";
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }

    /**
     * Replaces the raw ClickHouse error with an actionable message when query_log is not enabled.
     */
    static String historyError(String raw) {
        if (raw == null) {
            return null;
        }
        if (raw.contains("query_log")) {
            return "system.query_log is not enabled on this server; per-user object usage is unavailable.";
        }
        return raw;
    }
}
