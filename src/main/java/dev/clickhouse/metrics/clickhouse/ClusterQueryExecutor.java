package dev.clickhouse.metrics.clickhouse;

import dev.clickhouse.metrics.config.ClickHouseProperties;

import java.time.Duration;
import java.util.List;
import java.util.function.Function;

/**
 * Runs one task per configured node and returns the outcome of every node in configuration order.
 *
 * <p>This removes the repeated virtual-thread fan-out loop from the services.
 */
public interface ClusterQueryExecutor {

    Duration DEFAULT_TIMEOUT = Duration.ofSeconds(20);

    default <T> List<NodeResult<T>> execute(List<ClickHouseProperties.Node> nodes,
                                            Function<ClickHouseProperties.Node, T> work) {
        return execute(nodes, work, DEFAULT_TIMEOUT);
    }

    <T> List<NodeResult<T>> execute(List<ClickHouseProperties.Node> nodes,
                                    Function<ClickHouseProperties.Node, T> work,
                                    Duration timeout);
}
