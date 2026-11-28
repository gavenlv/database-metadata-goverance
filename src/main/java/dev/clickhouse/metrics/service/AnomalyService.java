package dev.clickhouse.metrics.service;

import dev.clickhouse.metrics.api.dto.AnomalyDetail;
import dev.clickhouse.metrics.api.dto.AnomalyItem;
import dev.clickhouse.metrics.api.dto.AnomalyRuleInfo;
import dev.clickhouse.metrics.api.dto.AnomalySummary;
import dev.clickhouse.metrics.api.dto.AnomalyTimeseries;
import dev.clickhouse.metrics.api.dto.DatabaseCount;
import dev.clickhouse.metrics.api.dto.RuleSeries;
import dev.clickhouse.metrics.clickhouse.ClickHouseClient;
import dev.clickhouse.metrics.config.AnomalyProperties;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Detects operational anomalies by database:
 * slow queries, failed queries, mutations, non-replicated tables and FINAL queries.
 *
 * <p>Query based rules read {@code system.query_log}; the non-replicated rule reads
 * {@code system.tables}. If a node does not have query_log enabled the affected rules are
 * reported with an {@code error} instead of failing the whole dashboard.
 */
@Service
public class AnomalyService {

    public static final String SLOW_SQL = "slow_sql";
    public static final String ERROR_SQL = "error_sql";
    public static final String MUTATION = "mutation";
    public static final String NON_REPLICATED_TABLE = "non_replicated_table";
    public static final String FINAL_SQL = "final_sql";

    private static final List<String> QUERY_LOG_RULES = List.of(SLOW_SQL, ERROR_SQL, MUTATION, FINAL_SQL);
    private static final String EXCLUDED_DATABASES =
            "database NOT IN ('system', 'information_schema', 'INFORMATION_SCHEMA')";

    private static final String QUERY_LOG_AGGREGATE_SQL = """
            SELECT 'slow_sql' AS rule, database, count() AS cnt
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_duration_ms >= :slowMs
              AND :excluded
              :dbFilter
            GROUP BY database
            UNION ALL
            SELECT 'error_sql', database, count()
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')
              AND :excluded
              :dbFilter
            GROUP BY database
            UNION ALL
            SELECT 'mutation', database, count()
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Mutation'
              AND :excluded
              :dbFilter
            GROUP BY database
            UNION ALL
            SELECT 'final_sql', database, count()
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND Settings['final'] = '1'
              AND :excluded
              :dbFilter
            GROUP BY database
            """;

    private static final String TABLES_AGGREGATE_SQL = """
            SELECT 'non_replicated_table' AS rule, database, count() AS cnt
            FROM system.tables
            WHERE engine LIKE '%MergeTree'
              AND engine NOT LIKE 'Replicated%'
              AND is_temporary = 0
              AND :excluded
              :dbFilter
            GROUP BY database
            """;

    private static final String SLOW_DETAIL_SQL = """
            SELECT event_time, database, user, query_duration_ms, memory_usage, read_rows, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_duration_ms >= :slowMs
              AND :excluded
              :dbFilter
            ORDER BY query_duration_ms DESC
            LIMIT :limit
            """;

    private static final String ERROR_DETAIL_SQL = """
            SELECT event_time, database, user, exception_code, exception, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')
              AND :excluded
              :dbFilter
            ORDER BY event_time DESC
            LIMIT :limit
            """;

    private static final String MUTATION_DETAIL_SQL = """
            SELECT event_time, database, user, query_kind, query_duration_ms, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Mutation'
              AND :excluded
              :dbFilter
            ORDER BY event_time DESC
            LIMIT :limit
            """;

    private static final String FINAL_DETAIL_SQL = """
            SELECT event_time, database, user, query_duration_ms, memory_usage, read_rows, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND Settings['final'] = '1'
              AND :excluded
              :dbFilter
            ORDER BY query_duration_ms DESC
            LIMIT :limit
            """;

    private static final String TABLES_DETAIL_SQL = """
            SELECT database, name, engine, ifNull(total_rows, 0) AS rows, ifNull(total_bytes, 0) AS bytes
            FROM system.tables
            WHERE engine LIKE '%MergeTree'
              AND engine NOT LIKE 'Replicated%'
              AND is_temporary = 0
              AND :excluded
              :dbFilter
            ORDER BY bytes DESC
            LIMIT :limit
            """;

    private static final String TIMESERIES_SQL = """
            SELECT 'slow_sql' AS rule,
                   intDiv(toUnixTimestamp(event_time), :bucketSeconds) * :bucketSeconds AS bucket,
                   count() AS cnt
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_duration_ms >= :slowMs
              AND :excluded
              :dbFilter
            GROUP BY bucket
            UNION ALL
            SELECT 'error_sql',
                   intDiv(toUnixTimestamp(event_time), :bucketSeconds) * :bucketSeconds AS bucket,
                   count()
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')
              AND :excluded
              :dbFilter
            GROUP BY bucket
            UNION ALL
            SELECT 'mutation',
                   intDiv(toUnixTimestamp(event_time), :bucketSeconds) * :bucketSeconds AS bucket,
                   count()
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Mutation'
              AND :excluded
              :dbFilter
            GROUP BY bucket
            UNION ALL
            SELECT 'final_sql',
                   intDiv(toUnixTimestamp(event_time), :bucketSeconds) * :bucketSeconds AS bucket,
                   count()
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND Settings['final'] = '1'
              AND :excluded
              :dbFilter
            GROUP BY bucket
            """;

    private final ClickHouseClient client;
    private final ClickHouseProperties properties;
    private final AnomalyProperties config;
    private volatile CachedSummary cache;

    public AnomalyService(ClickHouseClient client, ClickHouseProperties properties, AnomalyProperties config) {
        this.client = client;
        this.properties = properties;
        this.config = config;
    }

    public AnomalySummary summary() {
        long now = System.currentTimeMillis();
        CachedSummary cached = cache;
        if (cached != null && now - cached.at() < config.cacheTtl().toMillis()) {
            return cached.summary();
        }
        synchronized (this) {
            cached = cache;
            if (cached != null && now - cached.at() < config.cacheTtl().toMillis()) {
                return cached.summary();
            }

            Map<String, Map<String, Long>> counts = new HashMap<>();
            boolean[] queryLogOk = {false};
            boolean[] tablesOk = {false};
            String[] queryLogError = {null};
            String[] tablesError = {null};

            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<NodeCounts>> futures = properties.nodes().stream()
                        .map(node -> executor.submit(() -> collectCounts(node)))
                        .toList();
                for (Future<NodeCounts> future : futures) {
                    try {
                        NodeCounts nodeCounts = future.get(20, TimeUnit.SECONDS);
                        mergeCountMaps(counts, nodeCounts.counts());
                        queryLogOk[0] |= nodeCounts.queryLogOk();
                        tablesOk[0] |= nodeCounts.tablesOk();
                        if (queryLogError[0] == null) {
                            queryLogError[0] = nodeCounts.queryLogError();
                        }
                        if (tablesError[0] == null) {
                            tablesError[0] = nodeCounts.tablesError();
                        }
                    } catch (Exception e) {
                        if (queryLogError[0] == null) {
                            queryLogError[0] = rootMessage(e);
                        }
                    }
                }
            }

            long ts = System.currentTimeMillis();
            String queryLogIssue = queryLogOk[0] ? null : queryLogError[0];
            String tablesIssue = tablesOk[0] ? null : tablesError[0];

            List<AnomalyRuleInfo> rules = new ArrayList<>();
            for (RuleDef def : ruleDefs()) {
                String error = def.historyAvailable() ? queryLogIssue : tablesIssue;
                rules.add(ruleInfo(def, counts.getOrDefault(def.key(), Map.of()), error));
            }

            AnomalySummary summary = new AnomalySummary(ts, config.windowHours(), List.copyOf(rules));
            cache = new CachedSummary(summary, ts);
            return summary;
        }
    }

    public AnomalyDetail detail(String ruleKey, String database, int hours, int limit) {
        RuleDef def = ruleDefs().stream()
                .filter(rule -> rule.key().equals(ruleKey))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Unknown anomaly rule: " + ruleKey));

        int clampedHours = Math.clamp(hours, 1, 168);
        int clampedLimit = Math.clamp(limit, 1, 500);
        String db = blankToNull(database);

        Map<String, Long> byDb = new HashMap<>();
        List<AnomalyItem> items = new ArrayList<>();
        boolean[] aggregateOk = {false};
        boolean[] detailOk = {false};
        String[] firstError = {null};

        for (ClickHouseProperties.Node node : properties.nodes()) {
            try {
                String aggregateSql = def.historyAvailable()
                        ? queryLogAggregateSql(clampedHours, db)
                        : tablesAggregateSql(db);
                for (List<String> row : client.query(node, aggregateSql)) {
                    if (row.size() >= 3 && def.key().equals(cell(row, 0))) {
                        String name = databaseName(cell(row, 1));
                        byDb.merge(name, parseLong(cell(row, 2)), Long::sum);
                    }
                }
                aggregateOk[0] = true;
            } catch (Exception e) {
                if (firstError[0] == null) {
                    firstError[0] = rootMessage(e);
                }
            }

            try {
                String detailSql = detailSql(def, clampedHours, db, clampedLimit);
                items.addAll(parseItems(def, node.name(), client.query(node, detailSql)));
                detailOk[0] = true;
            } catch (Exception e) {
                if (firstError[0] == null) {
                    firstError[0] = rootMessage(e);
                }
            }
        }

        sortItems(def, items);
        if (items.size() > clampedLimit) {
            items = new ArrayList<>(items.subList(0, clampedLimit));
        }

        List<DatabaseCount> byDatabase = byDb.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(entry -> new DatabaseCount(entry.getKey(), entry.getValue()))
                .toList();
        long total = byDb.values().stream().mapToLong(Long::longValue).sum();

        String error = aggregateOk[0] && (detailOk[0] || total == 0) ? null : firstError[0];
        return new AnomalyDetail(def.key(), def.title(), db, clampedHours, total, def.historyAvailable(),
                byDatabase, List.copyOf(items), error);
    }

    public AnomalyTimeseries timeseries(String database, int hours, int bucketMinutes) {
        int clampedHours = Math.clamp(hours, 1, 168);
        int clampedBucket = Math.clamp(bucketMinutes, 5, 240);
        String db = blankToNull(database);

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
        for (String rule : QUERY_LOG_RULES) {
            series.put(rule, new long[size]);
        }

        boolean[] ok = {false};
        String[] firstError = {null};
        int bucketSeconds = clampedBucket * 60;
        String sql = TIMESERIES_SQL
                .replace(":bucketSeconds", Integer.toString(bucketSeconds))
                .replace(":hours", Integer.toString(clampedHours))
                .replace(":slowMs", Long.toString(config.slowSqlMs()))
                .replace(":excluded", EXCLUDED_DATABASES)
                .replace(":dbFilter", dbFilter(db));

        for (ClickHouseProperties.Node node : properties.nodes()) {
            try {
                for (List<String> row : client.query(node, sql)) {
                    if (row.size() < 3) {
                        continue;
                    }
                    long[] values = series.get(cell(row, 0));
                    if (values == null) {
                        continue;
                    }
                    long bucketMillisFromDb = parseLong(cell(row, 1)) * 1000L;
                    int index = (int) ((bucketMillisFromDb - first) / bucketMillis);
                    if (index >= 0 && index < size) {
                        values[index] += parseLong(cell(row, 2));
                    }
                }
                ok[0] = true;
            } catch (Exception e) {
                if (firstError[0] == null) {
                    firstError[0] = rootMessage(e);
                }
            }
        }

        List<RuleSeries> ruleSeries = series.entrySet().stream()
                .map(entry -> new RuleSeries(entry.getKey(),
                        Arrays.stream(entry.getValue()).boxed().toList()))
                .toList();

        return new AnomalyTimeseries(db, clampedHours, clampedBucket, List.copyOf(buckets), ruleSeries,
                ok[0] ? null : firstError[0]);
    }

    private NodeCounts collectCounts(ClickHouseProperties.Node node) {
        Map<String, Map<String, Long>> counts = new HashMap<>();
        boolean queryLogOk = false;
        boolean tablesOk = false;
        String queryLogError = null;
        String tablesError = null;

        try {
            mergeCounts(counts, client.query(node, queryLogAggregateSql(config.windowHours(), null)));
            queryLogOk = true;
        } catch (Exception e) {
            queryLogError = rootMessage(e);
        }
        try {
            mergeCounts(counts, client.query(node, tablesAggregateSql(null)));
            tablesOk = true;
        } catch (Exception e) {
            tablesError = rootMessage(e);
        }
        return new NodeCounts(counts, queryLogOk, tablesOk, queryLogError, tablesError);
    }

    private List<RuleDef> ruleDefs() {
        String hours = config.windowHours() + " h";
        String slowSeconds = config.slowSqlMs() % 1000 == 0
                ? (config.slowSqlMs() / 1000) + " s"
                : config.slowSqlMs() + " ms";
        return List.of(
                new RuleDef(SLOW_SQL, "Slow queries",
                        "Queries slower than " + slowSeconds + " · past " + hours,
                        "queries", config.slowSqlThreshold(), true),
                new RuleDef(ERROR_SQL, "Failed queries",
                        "Queries that ended with an error · past " + hours,
                        "queries", config.errorSqlThreshold(), true),
                new RuleDef(MUTATION, "Mutations",
                        "ALTER UPDATE/DELETE mutations · past " + hours + " (alert > " + config.mutationThreshold() + ")",
                        "mutations", config.mutationThreshold(), true),
                new RuleDef(NON_REPLICATED_TABLE, "Non-replicated tables",
                        "MergeTree tables without replication (alert > " + config.nonReplicatedThreshold() + ")",
                        "tables", config.nonReplicatedThreshold(), false),
                new RuleDef(FINAL_SQL, "FINAL queries",
                        "Queries using FINAL · past " + hours + " (alert > " + config.finalSqlThreshold() + ")",
                        "queries", config.finalSqlThreshold(), true)
        );
    }

    private static AnomalyRuleInfo ruleInfo(RuleDef def, Map<String, Long> counts, String error) {
        List<DatabaseCount> byDatabase = counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(entry -> new DatabaseCount(entry.getKey(), entry.getValue()))
                .toList();
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        return new AnomalyRuleInfo(def.key(), def.title(), def.description(), def.unit(), def.threshold(),
                total, total > def.threshold(), def.historyAvailable(), byDatabase, error);
    }

    private String queryLogAggregateSql(int hours, String database) {
        return QUERY_LOG_AGGREGATE_SQL
                .replace(":hours", Integer.toString(hours))
                .replace(":slowMs", Long.toString(config.slowSqlMs()))
                .replace(":excluded", EXCLUDED_DATABASES)
                .replace(":dbFilter", dbFilter(database));
    }

    private static String tablesAggregateSql(String database) {
        return TABLES_AGGREGATE_SQL
                .replace(":excluded", EXCLUDED_DATABASES)
                .replace(":dbFilter", dbFilter(database));
    }

    private String detailSql(RuleDef def, int hours, String database, int limit) {
        String template = switch (def.key()) {
            case SLOW_SQL -> SLOW_DETAIL_SQL;
            case ERROR_SQL -> ERROR_DETAIL_SQL;
            case MUTATION -> MUTATION_DETAIL_SQL;
            case FINAL_SQL -> FINAL_DETAIL_SQL;
            case NON_REPLICATED_TABLE -> TABLES_DETAIL_SQL;
            default -> throw new IllegalArgumentException("Unsupported rule: " + def.key());
        };
        return template
                .replace(":hours", Integer.toString(hours))
                .replace(":slowMs", Long.toString(config.slowSqlMs()))
                .replace(":excluded", EXCLUDED_DATABASES)
                .replace(":dbFilter", dbFilter(database))
                .replace(":limit", Integer.toString(limit));
    }

    private List<AnomalyItem> parseItems(RuleDef def, String node, List<List<String>> rows) {
        List<AnomalyItem> items = new ArrayList<>();
        for (List<String> row : rows) {
            switch (def.key()) {
                case SLOW_SQL, FINAL_SQL -> {
                    if (row.size() >= 7) {
                        items.add(new AnomalyItem(node, databaseName(cell(row, 1)), cell(row, 2),
                                cell(row, 0), null, parseLong(cell(row, 3)) / 1000.0,
                                parseLong(cell(row, 4)), parseLong(cell(row, 5)), null, null, null,
                                null, null, truncate(cell(row, 6), 2000)));
                    }
                }
                case ERROR_SQL -> {
                    if (row.size() >= 6) {
                        String exception = cell(row, 3) + ": " + cell(row, 4);
                        items.add(new AnomalyItem(node, databaseName(cell(row, 1)), cell(row, 2),
                                cell(row, 0), null, null, null, null,
                                truncate(exception, 500), null, null, null, null,
                                truncate(cell(row, 5), 2000)));
                    }
                }
                case MUTATION -> {
                    if (row.size() >= 6) {
                        items.add(new AnomalyItem(node, databaseName(cell(row, 1)), cell(row, 2),
                                cell(row, 0), cell(row, 3), parseLong(cell(row, 4)) / 1000.0,
                                null, null, null, null, null, null, null,
                                truncate(cell(row, 5), 2000)));
                    }
                }
                case NON_REPLICATED_TABLE -> {
                    if (row.size() >= 5) {
                        items.add(new AnomalyItem(node, databaseName(cell(row, 0)), null, null,
                                null, null, null, null, null, cell(row, 1), cell(row, 2),
                                parseLong(cell(row, 3)), parseLong(cell(row, 4)), null));
                    }
                }
                default -> {
                }
            }
        }
        return items;
    }

    private static void sortItems(RuleDef def, List<AnomalyItem> items) {
        switch (def.key()) {
            case SLOW_SQL, FINAL_SQL -> items.sort(Comparator.comparing(AnomalyItem::durationSeconds,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            case ERROR_SQL, MUTATION -> items.sort(Comparator.comparing(AnomalyItem::eventTime,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            case NON_REPLICATED_TABLE -> items.sort(Comparator.comparing(AnomalyItem::tableBytes,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            default -> {
            }
        }
    }

    private static void mergeCounts(Map<String, Map<String, Long>> target, List<List<String>> rows) {
        for (List<String> row : rows) {
            if (row.size() < 3) {
                continue;
            }
            target.computeIfAbsent(cell(row, 0), key -> new HashMap<>())
                    .merge(databaseName(cell(row, 1)), parseLong(cell(row, 2)), Long::sum);
        }
    }

    private static void mergeCountMaps(Map<String, Map<String, Long>> target,
                                       Map<String, Map<String, Long>> source) {
        source.forEach((rule, values) -> {
            Map<String, Long> destination = target.computeIfAbsent(rule, key -> new HashMap<>());
            values.forEach((database, count) -> destination.merge(database, count, Long::sum));
        });
    }

    private static String dbFilter(String database) {
        if (database == null || database.isBlank()) {
            return "";
        }
        return "AND database = '" + database.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    private static String databaseName(String value) {
        return value == null || value.isEmpty() ? "-" : value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String cell(List<String> row, int index) {
        return row != null && index < row.size() ? row.get(index) : "";
    }

    private static long parseLong(String value) {
        if (value == null || value.isBlank() || "\\N".equals(value)) {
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

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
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

    private record RuleDef(String key, String title, String description, String unit, long threshold,
                           boolean historyAvailable) {
    }

    private record NodeCounts(Map<String, Map<String, Long>> counts, boolean queryLogOk, boolean tablesOk,
                              String queryLogError, String tablesError) {
    }

    private record CachedSummary(AnomalySummary summary, long at) {
    }
}
