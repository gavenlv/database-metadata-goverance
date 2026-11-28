package dev.clickhouse.metrics.api.dto;

/**
 * One of the slowest queries executed by a user.
 */
public record UserSlowQuery(
        String eventTime,
        String database,
        double durationSeconds,
        long memoryBytes,
        long readRows,
        String query
) {
}
