package dev.clickhouse.metrics.api.dto;

/**
 * Lightweight liveness summary.
 */
public record Health(
        String status,
        int nodesOnline,
        int nodesTotal
) {
}
