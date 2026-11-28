package dev.clickhouse.metrics.api.dto;

/**
 * Usage and on-disk footprint of one database.
 */
public record DatabaseUsage(
        String database,
        long tables,
        long parts,
        long storageBytes,
        long storageRows,
        long activeQueries,
        long totalQueries,
        long failedQueries,
        long totalTimeMs,
        Double avgDurationMs,
        long readRows,
        long writtenRows,
        long users,
        String lastSeen
) {
}
