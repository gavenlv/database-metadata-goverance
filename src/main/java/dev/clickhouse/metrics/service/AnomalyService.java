package dev.clickhouse.metrics.service;

import dev.clickhouse.metrics.api.dto.AnomalyDetail;
import dev.clickhouse.metrics.api.dto.AnomalyItem;
import dev.clickhouse.metrics.api.dto.AnomalyRuleInfo;
import dev.clickhouse.metrics.api.dto.AnomalySummary;
import dev.clickhouse.metrics.api.dto.AnomalyTimeseries;
import dev.clickhouse.metrics.api.dto.DatabaseCount;
import dev.clickhouse.metrics.api.dto.RuleSeries;
import dev.clickhouse.metrics.clickhouse.ClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.NodeResult;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.AnomalyProperties;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.service.anomaly.AnomalyRule;
import dev.clickhouse.metrics.service.anomaly.AnomalyRuleRegistry;
import dev.clickhouse.metrics.service.anomaly.AnomalyScope;
import dev.clickhouse.metrics.service.anomaly.HistoryAnomalyRule;
import dev.clickhouse.metrics.util.Rows;
import dev.clickhouse.metrics.util.TtlCache;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregates the anomaly rules, resolves their drill-downs and builds the time series.
 *
 * <p>The rule definitions and their SQL live in {@code service.anomaly}; this service only
 * orchestrates collection, caching and the JSON payload assembly.
 */
@Service
public class AnomalyService {

    private static final String SUMMARY_KEY = "summary";

    private final QueryGateway gateway;
    private final ClusterQueryExecutor runner;
    private final AnomalyRuleRegistry registry;
    private final ClickHouseProperties properties;
    private final AnomalyProperties config;
    private final TtlCache<String, AnomalySummary> cache;

    public AnomalyService(QueryGateway gateway, ClusterQueryExecutor runner, AnomalyRuleRegistry registry,
                          ClickHouseProperties properties, AnomalyProperties config) {
        this.gateway = gateway;
        this.runner = runner;
        this.registry = registry;
        this.properties = properties;
        this.config = config;
        this.cache = new TtlCache<>(config.cacheTtl());
    }

    public AnomalySummary summary() {
        return cache.getOrLoad(SUMMARY_KEY, this::loadSummary);
    }

    public AnomalyDetail detail(String ruleKey, String database, int hours, int limit) {
        AnomalyRule rule = registry.find(ruleKey)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Unknown anomaly rule: " + ruleKey));

        int clampedHours = Math.clamp(hours, 1, 168);
        int clampedLimit = Math.clamp(limit, 1, 500);
        String db = Rows.blankToNull(database);
        AnomalyScope scope = new AnomalyScope(clampedHours, db, clampedLimit);

        String aggregateSql = rule.historyAvailable()
                ? registry.historyAggregateSql(scope)
                : registry.tableAggregateSql(scope);
        String detailSql = rule.detailSql(scope);

        List<NodeResult<NodeDetail>> results = runner.execute(properties.nodes(),
                node -> collectDetail(node, rule, aggregateSql, detailSql));

        Map<String, Long> byDb = new HashMap<>();
        List<AnomalyItem> items = new ArrayList<>();
        boolean aggregateOk = false;
        boolean detailOk = false;
        String firstError = null;

        for (NodeResult<NodeDetail> result : results) {
            if (!result.ok()) {
                if (firstError == null) {
                    firstError = result.error();
                }
                continue;
            }
            NodeDetail detail = result.value();
            detail.byDatabase().forEach((name, count) -> byDb.merge(name, count, Long::sum));
            items.addAll(detail.items());
            aggregateOk |= detail.aggregateOk();
            detailOk |= detail.detailOk();
            if (firstError == null) {
                firstError = detail.error();
            }
        }

        items.sort(rule.detailOrder());
        if (items.size() > clampedLimit) {
            items = new ArrayList<>(items.subList(0, clampedLimit));
        }

        List<DatabaseCount> byDatabase = byDb.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(entry -> new DatabaseCount(entry.getKey(), entry.getValue()))
                .toList();
        long total = byDb.values().stream().mapToLong(Long::longValue).sum();

        String error = aggregateOk && (detailOk || total == 0) ? null : firstError;
        return new AnomalyDetail(rule.key(), rule.title(), db, clampedHours, total, rule.historyAvailable(),
                byDatabase, List.copyOf(items), error);
    }

    public AnomalyTimeseries timeseries(String database, int hours, int bucketMinutes) {
        int clampedHours = Math.clamp(hours, 1, 168);
        int clampedBucket = Math.clamp(bucketMinutes, 5, 240);
        String db = Rows.blankToNull(database);

        long bucketMillis = clampedBucket * 60_000L;
        long end = System.currentTimeMillis();
        long start = end - clampedHours * 3_600_000L;
        long first = Math.floorDiv(start, bucketMillis) * bucketMillis;
        int size = (int) ((end - first) / bucketMillis) + 1;

        List<Long> buckets = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            buckets.add(first + i * bucketMillis);
        }

        Map<String, long[]> series = new LinkedHashMap<>();
        for (HistoryAnomalyRule rule : registry.historyRules()) {
            series.put(rule.key(), new long[size]);
        }

        int bucketSeconds = clampedBucket * 60;
        String sql = registry.timeseriesSql(new AnomalyScope(clampedHours, db, 0), bucketSeconds);
        List<NodeResult<List<List<String>>>> results =
                runner.execute(properties.nodes(), node -> gateway.query(node, sql));

        boolean ok = false;
        String firstError = null;
        for (NodeResult<List<List<String>>> result : results) {
            if (!result.ok()) {
                if (firstError == null) {
                    firstError = result.error();
                }
                continue;
            }
            accumulateSeries(series, result.value(), first, size, bucketMillis);
            ok = true;
        }

        List<RuleSeries> ruleSeries = series.entrySet().stream()
                .map(entry -> new RuleSeries(entry.getKey(),
                        Arrays.stream(entry.getValue()).boxed().toList()))
                .toList();

        return new AnomalyTimeseries(db, clampedHours, clampedBucket, List.copyOf(buckets), ruleSeries,
                ok ? null : firstError);
    }

    private AnomalySummary loadSummary() {
        AnomalyScope scope = new AnomalyScope(config.windowHours(), null, 0);
        String historySql = registry.historyAggregateSql(scope);
        String tableSql = registry.tableAggregateSql(scope);

        List<NodeResult<NodeCounts>> results = runner.execute(properties.nodes(),
                node -> collectCounts(node, historySql, tableSql));

        Map<String, Map<String, Long>> counts = new HashMap<>();
        boolean queryLogOk = false;
        boolean tablesOk = false;
        String queryLogError = null;
        String tablesError = null;

        for (NodeResult<NodeCounts> result : results) {
            if (!result.ok()) {
                if (queryLogError == null) {
                    queryLogError = result.error();
                }
                continue;
            }
            NodeCounts nodeCounts = result.value();
            mergeCountMaps(counts, nodeCounts.counts());
            queryLogOk |= nodeCounts.queryLogOk();
            tablesOk |= nodeCounts.tablesOk();
            if (queryLogError == null) {
                queryLogError = nodeCounts.queryLogError();
            }
            if (tablesError == null) {
                tablesError = nodeCounts.tablesError();
            }
        }

        long ts = System.currentTimeMillis();
        String queryLogIssue = queryLogOk ? null : queryLogError;
        String tablesIssue = tablesOk ? null : tablesError;

        List<AnomalyRuleInfo> rules = new ArrayList<>();
        for (AnomalyRule rule : registry.rules()) {
            String error = rule.historyAvailable() ? queryLogIssue : tablesIssue;
            rules.add(ruleInfo(rule, counts.getOrDefault(rule.key(), Map.of()), error));
        }
        return new AnomalySummary(ts, config.windowHours(), List.copyOf(rules));
    }

    private NodeCounts collectCounts(ClickHouseProperties.Node node, String historySql, String tableSql) {
        Map<String, Map<String, Long>> counts = new HashMap<>();
        boolean queryLogOk = false;
        boolean tablesOk = false;
        String queryLogError = null;
        String tablesError = null;

        try {
            mergeCounts(counts, gateway.query(node, historySql));
            queryLogOk = true;
        } catch (Exception e) {
            queryLogError = Rows.rootMessage(e);
        }
        try {
            mergeCounts(counts, gateway.query(node, tableSql));
            tablesOk = true;
        } catch (Exception e) {
            tablesError = Rows.rootMessage(e);
        }
        return new NodeCounts(counts, queryLogOk, tablesOk, queryLogError, tablesError);
    }

    private NodeDetail collectDetail(ClickHouseProperties.Node node, AnomalyRule rule,
                                     String aggregateSql, String detailSql) {
        Map<String, Long> byDb = new HashMap<>();
        List<AnomalyItem> items = new ArrayList<>();
        boolean aggregateOk = false;
        boolean detailOk = false;
        String error = null;

        try {
            for (List<String> row : gateway.query(node, aggregateSql)) {
                if (row.size() >= 3 && rule.key().equals(Rows.cell(row, 0))) {
                    byDb.merge(databaseName(Rows.cell(row, 1)), Rows.parseLong(Rows.cell(row, 2)), Long::sum);
                }
            }
            aggregateOk = true;
        } catch (Exception e) {
            error = Rows.rootMessage(e);
        }

        try {
            items.addAll(rule.parseItems(node.name(), gateway.query(node, detailSql)));
            detailOk = true;
        } catch (Exception e) {
            if (error == null) {
                error = Rows.rootMessage(e);
            }
        }
        return new NodeDetail(byDb, items, aggregateOk, detailOk, error);
    }

    private static void accumulateSeries(Map<String, long[]> series, List<List<String>> rows,
                                         long first, int size, long bucketMillis) {
        for (List<String> row : rows) {
            if (row.size() < 3) {
                continue;
            }
            long[] values = series.get(Rows.cell(row, 0));
            if (values == null) {
                continue;
            }
            long bucketMillisFromDb = Rows.parseLong(Rows.cell(row, 1)) * 1000L;
            int index = (int) ((bucketMillisFromDb - first) / bucketMillis);
            if (index >= 0 && index < size) {
                values[index] += Rows.parseLong(Rows.cell(row, 2));
            }
        }
    }

    private static AnomalyRuleInfo ruleInfo(AnomalyRule rule, Map<String, Long> counts, String error) {
        List<DatabaseCount> byDatabase = counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(entry -> new DatabaseCount(entry.getKey(), entry.getValue()))
                .toList();
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        return new AnomalyRuleInfo(rule.key(), rule.title(), rule.description(), rule.unit(),
                rule.threshold(), total, total > rule.threshold(), rule.historyAvailable(),
                byDatabase, error);
    }

    private static void mergeCounts(Map<String, Map<String, Long>> target, List<List<String>> rows) {
        for (List<String> row : rows) {
            if (row.size() < 3) {
                continue;
            }
            target.computeIfAbsent(Rows.cell(row, 0), key -> new HashMap<>())
                    .merge(databaseName(Rows.cell(row, 1)), Rows.parseLong(Rows.cell(row, 2)), Long::sum);
        }
    }

    private static void mergeCountMaps(Map<String, Map<String, Long>> target,
                                       Map<String, Map<String, Long>> source) {
        source.forEach((rule, values) -> {
            Map<String, Long> destination = target.computeIfAbsent(rule, key -> new HashMap<>());
            values.forEach((database, count) -> destination.merge(database, count, Long::sum));
        });
    }

    private static String databaseName(String value) {
        return value == null || value.isEmpty() ? "-" : value;
    }

    private record NodeCounts(Map<String, Map<String, Long>> counts, boolean queryLogOk, boolean tablesOk,
                              String queryLogError, String tablesError) {
    }

    private record NodeDetail(Map<String, Long> byDatabase, List<AnomalyItem> items,
                              boolean aggregateOk, boolean detailOk, String error) {
    }
}
