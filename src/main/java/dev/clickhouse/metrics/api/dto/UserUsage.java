package dev.clickhouse.metrics.api.dto;

/**
 * Usage of one ClickHouse user over the configured window.
 *
 * <p>The {@code active*} fields come from {@code system.processes} and are always available.
 * The remaining counters come from {@code system.query_log} and are zeroed when history is
 * unavailable.
 */
public record UserUsage(
        String user,
        long activeQueries,
        long activeConnections,
        Long activeMemoryBytes,
        Double longestQuerySeconds,
        long activeReadRows,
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
