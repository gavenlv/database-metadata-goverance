package dev.clickhouse.metrics.clickhouse;

import dev.clickhouse.metrics.config.ClickHouseProperties;

/**
 * Outcome of a per-node task. Either {@code value} is set or {@code error} describes the failure.
 */
public record NodeResult<T>(ClickHouseProperties.Node node, T value, String error) {

    public static <T> NodeResult<T> ok(ClickHouseProperties.Node node, T value) {
        return new NodeResult<>(node, value, null);
    }

    public static <T> NodeResult<T> failed(ClickHouseProperties.Node node, String error) {
        return new NodeResult<>(node, null, error);
    }

    public boolean ok() {
        return error == null;
    }
}
