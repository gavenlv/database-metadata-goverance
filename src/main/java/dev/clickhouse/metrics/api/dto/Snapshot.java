package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Latest collected state of the whole cluster.
 */
public record Snapshot(
        long timestamp,
        List<NodeMetrics> nodes,
        ClusterTotals totals,
        List<QueryRow> queries
) {
}
