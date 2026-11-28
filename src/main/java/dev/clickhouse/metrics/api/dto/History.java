package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Down-sampled history used by the dashboard charts.
 */
public record History(
        List<Long> timestamps,
        List<Double> totalQueryRate,
        List<Double> totalLatencyMs,
        List<Double> totalMemoryBytes,
        List<Double> totalRunningQueries,
        List<Double> totalTcpConnections,
        List<Double> totalHttpConnections,
        List<NodeHistory> nodes
) {
}
