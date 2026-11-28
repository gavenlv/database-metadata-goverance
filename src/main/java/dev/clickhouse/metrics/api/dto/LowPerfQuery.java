package dev.clickhouse.metrics.api.dto;

/**
 * A query that scanned many rows but returned very few of them.
 */
public record LowPerfQuery(
        String node,
        String eventTime,
        String database,
        String user,
        double durationSeconds,
        long readRows,
        long resultRows,
        long readBytes,
        long memoryBytes,
        double resultRatio,
        String query
) {
}
