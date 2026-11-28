package dev.clickhouse.metrics.service;

import dev.clickhouse.metrics.api.dto.ClusterTotals;
import dev.clickhouse.metrics.api.dto.Health;
import dev.clickhouse.metrics.api.dto.History;
import dev.clickhouse.metrics.api.dto.NodeMetrics;
import dev.clickhouse.metrics.api.dto.QueryRow;
import dev.clickhouse.metrics.api.dto.Snapshot;
import dev.clickhouse.metrics.api.dto.TableStat;
import dev.clickhouse.metrics.clickhouse.ClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.NodeResult;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.service.metrics.HistoryStore;
import dev.clickhouse.metrics.service.metrics.NodeProbe;
import dev.clickhouse.metrics.service.metrics.NodeSample;
import dev.clickhouse.metrics.service.metrics.Sample;
import dev.clickhouse.metrics.service.metrics.SnapshotAssembler;
import dev.clickhouse.metrics.service.metrics.TableService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Facade of the metrics API. It schedules the sampling, delegates the per-node probing to
 * {@link NodeProbe}, keeps history in {@link HistoryStore} and serves the REST payloads.
 */
@Service
public class MetricsService {

    private static final Logger log = LoggerFactory.getLogger(MetricsService.class);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_ACTIVE_QUERIES = 30;

    private final NodeProbe probe;
    private final HistoryStore historyStore;
    private final TableService tableService;
    private final ClusterQueryExecutor runner;
    private final ClickHouseProperties properties;
    private final Set<String> offlineNodes = ConcurrentHashMap.newKeySet();

    private volatile Snapshot snapshot;

    public MetricsService(NodeProbe probe, HistoryStore historyStore, TableService tableService,
                          ClusterQueryExecutor runner, ClickHouseProperties properties) {
        this.probe = probe;
        this.historyStore = historyStore;
        this.tableService = tableService;
        this.runner = runner;
        this.properties = properties;
        this.snapshot = new Snapshot(System.currentTimeMillis(), List.of(),
                new ClusterTotals(0, properties.nodes().size(), null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null),
                List.of());
    }

    @Scheduled(fixedDelayString = "${clickhouse.sample-interval-ms:3000}", initialDelayString = "1200")
    public void scheduledCollect() {
        collect();
    }

    /**
     * Takes two quick samples on startup so rates are available as soon as the dashboard opens.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void primeHistory() {
        Thread.ofVirtual().name("metrics-prime").start(() -> {
            collect();
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            collect();
        });
    }

    public synchronized void collect() {
        long now = System.currentTimeMillis();
        List<NodeResult<NodeProbe.ProbeResult>> results = runner.execute(properties.nodes(),
                node -> probe.probe(node, now), PROBE_TIMEOUT);

        List<NodeSample> nodeSamples = new ArrayList<>(results.size());
        List<QueryRow> queries = new ArrayList<>();
        for (NodeResult<NodeProbe.ProbeResult> result : results) {
            if (result.ok()) {
                nodeSamples.add(result.value().sample());
                queries.addAll(result.value().queries());
            } else {
                nodeSamples.add(NodeSample.offline(result.node().name(), result.error()));
            }
        }

        queries.sort(Comparator.comparingDouble(QueryRow::elapsedSeconds).reversed());
        List<QueryRow> activeQueries = queries.size() > MAX_ACTIVE_QUERIES
                ? List.copyOf(queries.subList(0, MAX_ACTIVE_QUERIES))
                : List.copyOf(queries);

        historyStore.record(new Sample(now, List.copyOf(nodeSamples)));
        snapshot = new Snapshot(
                now,
                nodeSamples.stream().map(SnapshotAssembler::toNodeMetrics).toList(),
                SnapshotAssembler.totals(nodeSamples),
                activeQueries);

        logTransitions(nodeSamples);
    }

    public Snapshot snapshot() {
        return snapshot;
    }

    public Health health() {
        Snapshot current = snapshot;
        int online = (int) current.nodes().stream().filter(NodeMetrics::online).count();
        int total = current.nodes().size();
        return new Health(online > 0 ? "UP" : "DOWN", online, total);
    }

    public History history(int minutes, int maxPoints) {
        return historyStore.history(minutes, maxPoints);
    }

    public List<TableStat> tables(int limit) {
        return tableService.tables(limit);
    }

    private void logTransitions(List<NodeSample> nodeSamples) {
        for (NodeSample node : nodeSamples) {
            if (!node.online()) {
                if (offlineNodes.add(node.name())) {
                    log.warn("ClickHouse node {} is unreachable: {}", node.name(), node.error());
                }
            } else if (offlineNodes.remove(node.name())) {
                log.info("ClickHouse node {} is reachable again", node.name());
            }
        }
    }
}
