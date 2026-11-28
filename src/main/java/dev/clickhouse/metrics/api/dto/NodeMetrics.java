package dev.clickhouse.metrics.api.dto;

/**
 * Point-in-time metrics of a single ClickHouse node.
 */
public record NodeMetrics(
        String name,
        String host,
        boolean online,
        String version,
        Long uptimeSeconds,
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
        Long diskFreeBytes,
        Long diskUsedBytes,
        Double diskUsedPercent,
        String error
) {
}
