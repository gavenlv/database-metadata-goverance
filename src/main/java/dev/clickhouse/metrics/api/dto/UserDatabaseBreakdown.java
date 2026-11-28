package dev.clickhouse.metrics.api.dto;

/**
 * Query-log counters of one user restricted to a single database.
 */
public record UserDatabaseBreakdown(
        String database,
        long totalQueries,
        long failedQueries,
        long totalTimeMs,
        long readRows,
        String lastSeen
) {
}
