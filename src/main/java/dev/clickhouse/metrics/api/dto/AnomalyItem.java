package dev.clickhouse.metrics.api.dto;

/**
 * One underlying item of an anomaly rule (query, mutation or table).
 */
public record AnomalyItem(
        String node,
        String database,
        String user,
        String eventTime,
        String queryKind,
        Double durationSeconds,
        Long memoryBytes,
        Long readRows,
        String exception,
        String table,
        String engine,
        Long tableRows,
        Long tableBytes,
        String query,
        Boolean factJoin
) {
}
