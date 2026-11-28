package dev.clickhouse.metrics.service.metrics;

import dev.clickhouse.metrics.api.dto.QueryRow;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.util.Rows;
import dev.clickhouse.metrics.util.TtlCache;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Probes one ClickHouse node: host metadata, counters, disks and currently running queries.
 *
 * <p>The probe keeps the per-node rate counters and the metadata cache, so the collector itself
 * stays stateless.
 */
@Component
public class NodeProbe {

    private static final long META_TTL_MS = 10_000L;

    private final QueryGateway gateway;
    private final TtlCache<String, CachedMeta> metaCache;
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();
    private final Map<String, Long> internalQueries = new ConcurrentHashMap<>();

    public NodeProbe(QueryGateway gateway) {
        this.gateway = gateway;
        this.metaCache = new TtlCache<>(Duration.ofMillis(META_TTL_MS));
    }

    public ProbeResult probe(ClickHouseProperties.Node node, long now) {
        // Every request of this application is counted by ClickHouse itself. Track them so the
        // derived query rate reflects real workload instead of the monitoring overhead.
        AtomicLong requests = new AtomicLong(internalQueries.getOrDefault(node.name(), 0L));
        try {
            CachedMeta meta = metadata(node, now, requests);

            Map<String, String> values = new HashMap<>(768);
            for (List<String> row : counted(node, MetricsSql.METRICS_SQL, requests)) {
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
            for (List<String> row : counted(node, MetricsSql.PROCESSES_SQL, requests)) {
                if (row.size() < 8) {
                    continue;
                }
                queries.add(new QueryRow(
                        node.name(),
                        Rows.cell(row, 0),
                        Rows.cell(row, 1),
                        Rows.cell(row, 2),
                        Rows.parseDouble(Rows.cell(row, 3)),
                        Rows.parseLong(Rows.cell(row, 4)),
                        Rows.parseLong(Rows.cell(row, 5)),
                        Rows.parseLong(Rows.cell(row, 6)),
                        Rows.cell(row, 7)));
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
            return new ProbeResult(NodeSample.offline(node.name(), Rows.rootMessage(e)), List.of());
        }
    }

    private CachedMeta metadata(ClickHouseProperties.Node node, long now, AtomicLong requests) {
        TtlCache.Entry<CachedMeta> entry = metaCache.entry(node.name(), now);
        if (entry != null) {
            return entry.value();
        }

        List<List<String>> overview = counted(node, MetricsSql.OVERVIEW_SQL, requests);
        List<List<String>> disks = counted(node, MetricsSql.DISKS_SQL, requests);

        long diskTotal = 0;
        long diskFree = 0;
        for (List<String> row : disks) {
            if (row.size() < 4) {
                continue;
            }
            long total = Rows.parseLong(Rows.cell(row, 2));
            if (total <= 0) {
                continue;
            }
            diskTotal += total;
            diskFree += Rows.parseLong(Rows.cell(row, 3));
        }

        List<String> first = overview.isEmpty() ? List.of() : overview.getFirst();
        CachedMeta meta = new CachedMeta(
                Rows.cell(first, 0),
                Rows.cell(first, 1),
                Rows.parseLong(Rows.cell(first, 2)),
                diskTotal,
                diskFree,
                now);
        metaCache.put(node.name(), meta, now);
        return meta;
    }

    private List<List<String>> counted(ClickHouseProperties.Node node, String sql, AtomicLong requests) {
        List<List<String>> rows = gateway.query(node, sql);
        internalQueries.put(node.name(), requests.incrementAndGet());
        return rows;
    }

    private static long value(Map<String, String> values, String key) {
        return Rows.parseLong(values.get(key));
    }

    public record ProbeResult(NodeSample sample, List<QueryRow> queries) {
    }

    private record Counter(long ts, long totalQueries, long failedQueries, long queryTimeMicros,
                           long internalQueries) {
    }

    private record CachedMeta(String host, String version, long uptime, long diskTotal, long diskFree, long at) {
    }
}
