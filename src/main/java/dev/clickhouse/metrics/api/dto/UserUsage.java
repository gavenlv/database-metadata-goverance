package dev.clickhouse.metrics.api.dto;

/**
 * Usage of one ClickHouse user over the configured window.
 */
public record UserUsage(
        String user,
        long activeQueries,
        long activeConnections,
        long totalQueries,
        long failedQueries,
        long totalTimeMs,
        Double avgDurationMs,
        Double maxDurationMs,
        long readRows,
        long writtenRows,
        Long peakMemoryBytes,
        String lastSeen
) {
}
