package dev.clickhouse.metrics.service.metrics;

import java.util.List;

/**
 * Snapshot of all nodes at one point in time, kept by the history store.
 */
public record Sample(long ts, List<NodeSample> nodes) {

    public NodeSample node(String name) {
        for (NodeSample node : nodes) {
            if (node.name().equals(name)) {
                return node;
            }
        }
        return null;
    }
}
