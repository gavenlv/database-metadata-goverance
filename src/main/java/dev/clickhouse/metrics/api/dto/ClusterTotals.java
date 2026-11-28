package dev.clickhouse.metrics.api.dto;

/**
 * Aggregated cluster metrics across all configured nodes.
 */
public record ClusterTotals(
        int nodesOnline,
        int nodesTotal,
        Double queryRate,
        Double failedQueryRate,
        Double avgQueryLatencyMs,
        Long runningQueries,
        Long tcpConnections,
        Long httpConnections,
        Long connections,
        Long memoryTrackingBytes,
        Long memoryResidentBytes,
        Long totalQueries,
        Long failedQueries,
        Long diskTotalBytes,
        Long diskUsedBytes,
        Double diskUsedPercent
) {
}
