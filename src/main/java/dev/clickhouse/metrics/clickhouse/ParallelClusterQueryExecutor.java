package dev.clickhouse.metrics.clickhouse;

import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.util.Rows;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Virtual-thread based {@link ClusterQueryExecutor}: every node is queried in parallel and the
 * caller receives successes and failures without handling futures itself.
 */
@Component
public class ParallelClusterQueryExecutor implements ClusterQueryExecutor {

    @Override
    public <T> List<NodeResult<T>> execute(List<ClickHouseProperties.Node> nodes,
                                           Function<ClickHouseProperties.Node, T> work,
                                           Duration timeout) {
        List<NodeResult<T>> results = new ArrayList<>(nodes.size());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> futures = nodes.stream()
                    .map(node -> executor.submit(() -> work.apply(node)))
                    .toList();
            for (int i = 0; i < futures.size(); i++) {
                ClickHouseProperties.Node node = nodes.get(i);
                try {
                    T value = futures.get(i).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                    results.add(NodeResult.ok(node, value));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    results.add(NodeResult.failed(node, Rows.rootMessage(e)));
                } catch (Exception e) {
                    results.add(NodeResult.failed(node, Rows.rootMessage(e)));
                }
            }
        }
        return results;
    }
}
