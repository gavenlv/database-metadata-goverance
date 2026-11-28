package dev.clickhouse.metrics.service.metrics;

import dev.clickhouse.metrics.api.dto.ClusterTotals;
import dev.clickhouse.metrics.api.dto.NodeMetrics;

import java.util.List;
import java.util.function.Function;

/**
 * Turns raw {@link NodeSample}s into the API DTOs and computes cluster totals.
 */
public final class SnapshotAssembler {

    private SnapshotAssembler() {
    }

    public static NodeMetrics toNodeMetrics(NodeSample sample) {
        Long connections = sample.tcpConnections() == null && sample.httpConnections() == null
                ? null
                : nullSafe(sample.tcpConnections()) + nullSafe(sample.httpConnections());
        double diskPercent = sample.diskTotal() != null && sample.diskTotal() > 0 && sample.diskUsed() != null
                ? sample.diskUsed() * 100.0 / sample.diskTotal()
                : 0;

        return new NodeMetrics(
                sample.name(),
                sample.host(),
                sample.online(),
                sample.version(),
                sample.uptimeSeconds(),
                sample.queryRate(),
                sample.failedQueryRate(),
                sample.latencyMs(),
                sample.runningQueries(),
                sample.tcpConnections(),
                sample.httpConnections(),
                connections,
                sample.memoryTrackingBytes(),
                sample.memoryResidentBytes(),
                sample.totalQueries(),
                sample.failedQueries(),
                sample.diskTotal(),
                sample.diskFree(),
                sample.diskUsed(),
                sample.diskTotal() == null ? null : diskPercent,
                sample.error());
    }

    public static ClusterTotals totals(List<NodeSample> nodes) {
        int online = (int) nodes.stream().filter(NodeSample::online).count();

        Long running = sumLong(nodes, NodeSample::runningQueries);
        Long tcp = sumLong(nodes, NodeSample::tcpConnections);
        Long http = sumLong(nodes, NodeSample::httpConnections);
        Long connections = tcp == null && http == null ? null : nullSafe(tcp) + nullSafe(http);
        Long memoryTracking = sumLong(nodes, NodeSample::memoryTrackingBytes);
        Long memoryResident = sumLong(nodes, NodeSample::memoryResidentBytes);
        Long totalQueries = sumLong(nodes, NodeSample::totalQueries);
        Long failedQueries = sumLong(nodes, NodeSample::failedQueries);
        Long diskTotal = sumLong(nodes, NodeSample::diskTotal);
        Long diskUsed = sumLong(nodes, NodeSample::diskUsed);

        Double queryRate = sumDouble(nodes, NodeSample::queryRate);
        Double failedRate = sumDouble(nodes, NodeSample::failedQueryRate);
        Double latency = weightedLatency(nodes);
        Double diskPercent = diskTotal == null || diskTotal <= 0 || diskUsed == null
                ? null
                : diskUsed * 100.0 / diskTotal;

        return new ClusterTotals(online, nodes.size(), queryRate, failedRate, latency,
                running, tcp, http, connections, memoryTracking, memoryResident, totalQueries,
                failedQueries, diskTotal, diskUsed, diskPercent);
    }

    public static Double weightedLatency(List<NodeSample> nodes) {
        double weight = 0;
        double weighted = 0;
        for (NodeSample node : nodes) {
            if (node.latencyMs() != null && node.queryRate() != null && node.queryRate() > 0) {
                weight += node.queryRate();
                weighted += node.latencyMs() * node.queryRate();
            }
        }
        return weight > 0 ? weighted / weight : null;
    }

    private static Double sumDouble(List<NodeSample> nodes, Function<NodeSample, Double> extractor) {
        double sum = 0;
        boolean any = false;
        for (NodeSample node : nodes) {
            Double value = extractor.apply(node);
            if (value != null) {
                sum += value;
                any = true;
            }
        }
        return any ? sum : null;
    }

    private static Long sumLong(List<NodeSample> nodes, Function<NodeSample, Long> extractor) {
        long sum = 0;
        boolean any = false;
        for (NodeSample node : nodes) {
            Long value = extractor.apply(node);
            if (value != null) {
                sum += value;
                any = true;
            }
        }
        return any ? sum : null;
    }

    private static long nullSafe(Long value) {
        return value == null ? 0 : value;
    }
}
