package dev.clickhouse.metrics.service.metrics;

import dev.clickhouse.metrics.api.dto.History;
import dev.clickhouse.metrics.api.dto.NodeHistory;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.Function;

/**
 * In-memory ring of samples bounded by the configured retention window and a hard size cap.
 */
@Component
public class HistoryStore {

    private static final int MAX_SAMPLES = 4000;

    private final ConcurrentLinkedDeque<Sample> samples = new ConcurrentLinkedDeque<>();
    private final ClickHouseProperties properties;

    public HistoryStore(ClickHouseProperties properties) {
        this.properties = properties;
    }

    public void record(Sample sample) {
        samples.addLast(sample);
        trim(sample.ts());
    }

    public History history(int minutes, int maxPoints) {
        int clampedMinutes = Math.clamp(minutes, 1, properties.retentionMinutes());
        int clampedPoints = Math.clamp(maxPoints, 10, 600);
        long cutoff = System.currentTimeMillis() - clampedMinutes * 60_000L;

        List<Sample> filtered = samples.stream().filter(s -> s.ts() >= cutoff).toList();
        List<Sample> points = downsample(filtered, clampedPoints);

        List<Long> timestamps = points.stream().map(Sample::ts).toList();
        List<Double> totalQueryRate = new ArrayList<>(points.size());
        List<Double> totalLatency = new ArrayList<>(points.size());
        List<Double> totalMemory = new ArrayList<>(points.size());
        List<Double> totalRunning = new ArrayList<>(points.size());
        List<Double> totalTcp = new ArrayList<>(points.size());
        List<Double> totalHttp = new ArrayList<>(points.size());

        for (Sample point : points) {
            totalQueryRate.add(sumDouble(point.nodes(), NodeSample::queryRate));
            totalLatency.add(SnapshotAssembler.weightedLatency(point.nodes()));
            totalMemory.add(sumDouble(point.nodes(), n -> toDouble(n.memoryTrackingBytes())));
            totalRunning.add(sumDouble(point.nodes(), n -> toDouble(n.runningQueries())));
            totalTcp.add(sumDouble(point.nodes(), n -> toDouble(n.tcpConnections())));
            totalHttp.add(sumDouble(point.nodes(), n -> toDouble(n.httpConnections())));
        }

        List<NodeHistory> nodes = properties.nodes().stream().map(node -> {
            List<Double> queryRate = new ArrayList<>(points.size());
            List<Double> latency = new ArrayList<>(points.size());
            List<Double> memory = new ArrayList<>(points.size());
            List<Double> running = new ArrayList<>(points.size());
            for (Sample point : points) {
                NodeSample sample = point.node(node.name());
                if (sample == null) {
                    queryRate.add(null);
                    latency.add(null);
                    memory.add(null);
                    running.add(null);
                } else {
                    queryRate.add(sample.queryRate());
                    latency.add(sample.latencyMs());
                    memory.add(toDouble(sample.memoryTrackingBytes()));
                    running.add(toDouble(sample.runningQueries()));
                }
            }
            return new NodeHistory(node.name(), queryRate, latency, memory, running);
        }).toList();

        return new History(timestamps, totalQueryRate, totalLatency, totalMemory, totalRunning,
                totalTcp, totalHttp, nodes);
    }

    private void trim(long now) {
        long cutoff = now - properties.retentionMinutes() * 60_000L;
        while (!samples.isEmpty() && samples.peekFirst().ts() < cutoff) {
            samples.pollFirst();
        }
        while (samples.size() > MAX_SAMPLES) {
            samples.pollFirst();
        }
    }

    private static List<Sample> downsample(List<Sample> source, int maxPoints) {
        if (source.size() <= maxPoints || maxPoints < 2) {
            return source;
        }
        List<Sample> out = new ArrayList<>(maxPoints);
        double step = (source.size() - 1) / (double) (maxPoints - 1);
        for (int i = 0; i < maxPoints; i++) {
            out.add(source.get((int) Math.round(i * step)));
        }
        return out;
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

    private static Double toDouble(Long value) {
        return value == null ? null : value.doubleValue();
    }
}
