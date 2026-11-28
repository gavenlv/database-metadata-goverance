package dev.clickhouse.metrics.service;

import dev.clickhouse.metrics.api.dto.ClusterTotals;
import dev.clickhouse.metrics.api.dto.Health;
import dev.clickhouse.metrics.api.dto.History;
import dev.clickhouse.metrics.api.dto.NodeHistory;
import dev.clickhouse.metrics.api.dto.NodeMetrics;
import dev.clickhouse.metrics.api.dto.QueryRow;
import dev.clickhouse.metrics.api.dto.Snapshot;
import dev.clickhouse.metrics.api.dto.TableStat;
import dev.clickhouse.metrics.clickhouse.ClickHouseClient;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Collects metrics from every configured ClickHouse node in the background, keeps a short
 * in-memory history and builds the payloads served by the REST API.
 */
@Service
public class MetricsService {

    private static final Logger log = LoggerFactory.getLogger(MetricsService.class);

    private static final String OVERVIEW_SQL = "SELECT hostName(), version(), uptime()";

    private static final String METRICS_SQL = """
            SELECT 'metric' AS kind, metric AS name, toString(value) AS value FROM system.metrics
            UNION ALL
            SELECT 'event' AS kind, event AS name, toString(value) AS value FROM system.events
            UNION ALL
            SELECT 'async' AS kind, metric AS name, toString(value) AS value FROM system.asynchronous_metrics
            """;

    private static final String DISKS_SQL = """
            SELECT name, path, total_space, free_space FROM system.disks WHERE total_space > 0
            """;

    private static final String PROCESSES_SQL = """
            SELECT query_id, user, address, elapsed, memory_usage, read_rows, read_bytes, query
            FROM system.processes
            WHERE query NOT LIKE '%system.processes%'
              AND query NOT LIKE '%system.metrics%'
              AND query NOT LIKE '%system.events%'
            ORDER BY elapsed DESC
            LIMIT 30
            """;

    private static final String TABLES_SQL = """
            SELECT database, `table`, sum(bytes_on_disk) AS bytes, sum(rows) AS rows, count() AS parts
            FROM system.parts
            WHERE active AND database NOT IN ('system', 'information_schema', 'INFORMATION_SCHEMA')
            GROUP BY database, `table`
            ORDER BY bytes DESC
            LIMIT 50
            """;

    private static final long META_TTL_MS = 10_000L;
    private static final long TABLES_TTL_MS = 15_000L;

    private final ClickHouseClient client;
    private final ClickHouseProperties properties;
    private final ConcurrentLinkedDeque<Sample> samples = new ConcurrentLinkedDeque<>();
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();
    private final Map<String, Long> internalQueries = new ConcurrentHashMap<>();
    private final Map<String, CachedMeta> metaCache = new ConcurrentHashMap<>();
    private final Set<String> offlineNodes = ConcurrentHashMap.newKeySet();
    private final AtomicReference<TableCache> tableCache = new AtomicReference<>(new TableCache(List.of(), 0));

    private volatile Snapshot snapshot;

    public MetricsService(ClickHouseClient client, ClickHouseProperties properties) {
        this.client = client;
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
        List<NodeSample> nodeSamples = new ArrayList<>();
        List<QueryRow> queries = new ArrayList<>();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ProbeResult>> futures = properties.nodes().stream()
                    .map(node -> executor.submit(() -> probe(node, now)))
                    .toList();

            for (int i = 0; i < futures.size(); i++) {
                String name = properties.nodes().get(i).name();
                try {
                    ProbeResult result = futures.get(i).get(15, TimeUnit.SECONDS);
                    nodeSamples.add(result.sample());
                    queries.addAll(result.queries());
                } catch (Exception e) {
                    nodeSamples.add(NodeSample.offline(name, rootMessage(e)));
                }
            }
        }

        queries.sort(Comparator.comparingDouble(QueryRow::elapsedSeconds).reversed());
        List<QueryRow> activeQueries = queries.size() > 30
                ? List.copyOf(queries.subList(0, 30))
                : List.copyOf(queries);

        samples.addLast(new Sample(now, List.copyOf(nodeSamples)));
        trim(now);

        snapshot = new Snapshot(
                now,
                nodeSamples.stream().map(MetricsService::toNodeMetrics).toList(),
                totals(nodeSamples),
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
            totalLatency.add(weightedLatency(point.nodes()));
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

    public List<TableStat> tables(int limit) {
        int clampedLimit = Math.clamp(limit, 1, 50);
        long now = System.currentTimeMillis();
        TableCache cache = tableCache.get();
        if (now - cache.at() < TABLES_TTL_MS) {
            return slice(cache.tables(), clampedLimit);
        }

        List<TableStat> fetched = null;
        for (ClickHouseProperties.Node node : properties.nodes()) {
            try {
                fetched = client.query(node, TABLES_SQL).stream()
                        .filter(row -> row.size() >= 5)
                        .map(row -> new TableStat(
                                cell(row, 0),
                                cell(row, 1),
                                parseLong(cell(row, 2)),
                                parseLong(cell(row, 3)),
                                parseLong(cell(row, 4))))
                        .toList();
                break;
            } catch (Exception ignored) {
                // try the next node
            }
        }

        if (fetched == null) {
            return slice(cache.tables(), clampedLimit);
        }
        tableCache.set(new TableCache(fetched, now));
        return slice(fetched, clampedLimit);
    }

    private ProbeResult probe(ClickHouseProperties.Node node, long now) {
        // Every request of this application is counted by ClickHouse itself. Track them so the
        // derived query rate reflects real workload instead of the monitoring overhead.
        AtomicLong requests = new AtomicLong(internalQueries.getOrDefault(node.name(), 0L));
        try {
            CachedMeta meta = metaCache.get(node.name());
            if (meta == null || now - meta.at() > META_TTL_MS) {
                List<List<String>> overview = counted(node, OVERVIEW_SQL, requests);
                List<List<String>> disks = counted(node, DISKS_SQL, requests);

                long diskTotal = 0;
                long diskFree = 0;
                for (List<String> row : disks) {
                    if (row.size() < 4) {
                        continue;
                    }
                    long total = parseLong(cell(row, 2));
                    if (total <= 0) {
                        continue;
                    }
                    diskTotal += total;
                    diskFree += parseLong(cell(row, 3));
                }

                List<String> first = overview.isEmpty() ? List.of() : overview.getFirst();
                meta = new CachedMeta(
                        cell(first, 0),
                        cell(first, 1),
                        parseLong(cell(first, 2)),
                        diskTotal,
                        diskFree,
                        now);
                metaCache.put(node.name(), meta);
            }

            Map<String, String> values = new HashMap<>(768);
            for (List<String> row : counted(node, METRICS_SQL, requests)) {
                if (row.size() >= 3) {
                    values.put(row.get(0) + ':' + row.get(1), row.get(2));
                }
            }

            long runningQueries = value(values, "metric:Query");
            long tcp = value(values, "metric:TCPConnection");
            long http = value(values, "metric:HTTPConnection");
            long memoryTracking = value(values, "metric:MemoryTracking");
            long memoryResident = value(values, "async:MemoryResident");
            long totalQueries = value(values, "event:Query");
            long failedQueries = value(values, "event:FailedQuery");
            long queryTimeMicros = value(values, "event:QueryTimeMicroseconds");

            Counter previous = counters.get(node.name());
            Double queryRate = null;
            Double failedRate = null;
            Double latencyMs = null;
            if (previous != null) {
                double elapsedSeconds = (now - previous.ts()) / 1000.0;
                if (elapsedSeconds >= 0.2) {
                    long deltaQueries = totalQueries - previous.totalQueries();
                    long deltaFailed = failedQueries - previous.failedQueries();
                    long deltaTimeMicros = queryTimeMicros - previous.queryTimeMicros();
                    long deltaInternal = Math.max(0, requests.get() - previous.internalQueries());
                    if (deltaQueries >= 0) {
                        queryRate = Math.max(0, deltaQueries - deltaInternal) / elapsedSeconds;
                    }
                    if (deltaFailed >= 0) {
                        failedRate = deltaFailed / elapsedSeconds;
                    }
                    if (deltaQueries > 0 && deltaTimeMicros >= 0) {
                        latencyMs = (deltaTimeMicros / 1000.0) / deltaQueries;
                    }
                }
            }
            counters.put(node.name(),
                    new Counter(now, totalQueries, failedQueries, queryTimeMicros, requests.get()));

            long diskUsed = Math.max(0, meta.diskTotal() - meta.diskFree());
            long uptime = meta.uptime() + Math.max(0, (now - meta.at()) / 1000L);

            List<QueryRow> queries = new ArrayList<>();
            for (List<String> row : counted(node, PROCESSES_SQL, requests)) {
                if (row.size() < 8) {
                    continue;
                }
                queries.add(new QueryRow(
                        node.name(),
                        cell(row, 0),
                        cell(row, 1),
                        cell(row, 2),
                        parseDouble(cell(row, 3)),
                        parseLong(cell(row, 4)),
                        parseLong(cell(row, 5)),
                        parseLong(cell(row, 6)),
                        cell(row, 7)));
            }

            NodeSample sample = new NodeSample(
                    node.name(),
                    meta.host(),
                    true,
                    meta.version(),
                    uptime,
                    queryRate,
                    failedRate,
                    latencyMs,
                    runningQueries,
                    tcp,
                    http,
                    memoryTracking,
                    memoryResident,
                    totalQueries,
                    failedQueries,
                    meta.diskTotal(),
                    meta.diskFree(),
                    diskUsed,
                    null);

            return new ProbeResult(sample, queries);
        } catch (Exception e) {
            return new ProbeResult(NodeSample.offline(node.name(), rootMessage(e)), List.of());
        }
    }

    private List<List<String>> counted(ClickHouseProperties.Node node, String sql, AtomicLong requests) {
        List<List<String>> rows = client.query(node, sql);
        internalQueries.put(node.name(), requests.incrementAndGet());
        return rows;
    }

    private void trim(long now) {
        long cutoff = now - properties.retentionMinutes() * 60_000L;
        while (!samples.isEmpty() && samples.peekFirst().ts() < cutoff) {
            samples.pollFirst();
        }
        while (samples.size() > 4000) {
            samples.pollFirst();
        }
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

    private static NodeMetrics toNodeMetrics(NodeSample sample) {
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

    private ClusterTotals totals(List<NodeSample> nodes) {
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

        return new ClusterTotals(online, properties.nodes().size(), queryRate, failedRate, latency,
                running, tcp, http, connections, memoryTracking, memoryResident, totalQueries,
                failedQueries, diskTotal, diskUsed, diskPercent);
    }

    private static Double weightedLatency(List<NodeSample> nodes) {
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

    private static List<TableStat> slice(List<TableStat> tables, int limit) {
        return tables.size() <= limit ? tables : List.copyOf(tables.subList(0, limit));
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

    private static Double toDouble(Long value) {
        return value == null ? null : value.doubleValue();
    }

    private static long nullSafe(Long value) {
        return value == null ? 0 : value;
    }

    private static long value(Map<String, String> values, String key) {
        return parseLong(values.get(key));
    }

    private static String cell(List<String> row, int index) {
        return row != null && index < row.size() ? row.get(index) : "";
    }

    private static long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            try {
                return (long) Double.parseDouble(value.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
    }

    private static double parseDouble(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String rootMessage(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        if (message == null || message.isBlank()) {
            message = root.getClass().getSimpleName();
        }
        message = message.replace('\n', ' ').strip();
        return message.length() > 220 ? message.substring(0, 220) + "..." : message;
    }

    private record Counter(long ts, long totalQueries, long failedQueries, long queryTimeMicros,
                           long internalQueries) {
    }

    private record CachedMeta(String host, String version, long uptime, long diskTotal, long diskFree, long at) {
    }

    private record TableCache(List<TableStat> tables, long at) {
    }

    private record ProbeResult(NodeSample sample, List<QueryRow> queries) {
    }

    private record Sample(long ts, List<NodeSample> nodes) {
        NodeSample node(String name) {
            for (NodeSample node : nodes) {
                if (node.name().equals(name)) {
                    return node;
                }
            }
            return null;
        }
    }

    private record NodeSample(
            String name,
            String host,
            boolean online,
            String version,
            Long uptimeSeconds,
            Double queryRate,
            Double failedQueryRate,
            Double latencyMs,
            Long runningQueries,
            Long tcpConnections,
            Long httpConnections,
            Long memoryTrackingBytes,
            Long memoryResidentBytes,
            Long totalQueries,
            Long failedQueries,
            Long diskTotal,
            Long diskFree,
            Long diskUsed,
            String error
    ) {
        static NodeSample offline(String name, String error) {
            return new NodeSample(name, null, false, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, error);
        }
    }
}
