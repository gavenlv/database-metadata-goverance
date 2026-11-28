package dev.clickhouse.metrics.api.dto;

/**
 * A query currently running on one of the nodes.
 */
public record QueryRow(
        String node,
        String queryId,
        String user,
        String address,
        double elapsedSeconds,
        long memoryBytes,
        long readRows,
        long readBytes,
        String query
) {
}
