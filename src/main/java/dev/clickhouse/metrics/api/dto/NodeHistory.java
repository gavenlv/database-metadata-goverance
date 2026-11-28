package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Time series of one node. Values may be null when the node was unreachable or no rate
 * could be derived yet.
 */
public record NodeHistory(
        String name,
        List<Double> queryRate,
        List<Double> latencyMs,
        List<Double> memoryBytes,
        List<Double> runningQueries
) {
}
