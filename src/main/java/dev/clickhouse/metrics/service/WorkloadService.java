package dev.clickhouse.metrics.service;

import dev.clickhouse.metrics.api.dto.DatabaseUsage;
import dev.clickhouse.metrics.api.dto.DatabaseUsageReport;
import dev.clickhouse.metrics.api.dto.LowPerfQuery;
import dev.clickhouse.metrics.api.dto.LowPerfReport;
import dev.clickhouse.metrics.api.dto.UserUsage;
import dev.clickhouse.metrics.api.dto.UserUsageReport;
import dev.clickhouse.metrics.clickhouse.ClickHouseClient;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.config.WorkloadProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Builds workload breakdowns by user and by database, plus a low performance query scan.
 *
 * <p>Active counters come from {@code system.processes}; historical counters and the low
 * performance scan come from {@code system.query_log}. Storage comes from {@code system.parts}.
 * When query_log is not enabled the affected numbers are reported with an {@code error} and
 * {@code historyAvailable=false} instead of failing the whole response.
 */
@Service
public class WorkloadService {

    private static final Logger log = LoggerFactory.getLogger(WorkloadService.class);

    private static final String EXCLUDED_DATABASES =
            "database NOT IN ('system', 'information_schema', 'INFORMATION_SCHEMA')";
    private static final int MAX_GROUPS = 100;

    private static final String ACTIVE_USERS_SQL = """
            SELECT user, count() AS activeQueries, uniqExact(address) AS activeAddresses
            FROM system.processes
            WHERE query NOT LIKE '%system.processes%'
            GROUP BY user
            """;

    private static final String USER_USAGE_SQL = """
            SELECT user,
                   count() AS totalQueries,
                   countIf(type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')) AS failedQueries,
                   sum(query_duration_ms) AS totalTimeMs,
                   max(query_duration_ms) AS maxDurationMs,
                   sum(read_rows) AS readRows,
                   sum(written_rows) AS writtenRows,
                   max(memory_usage) AS peakMemoryBytes,
                   max(event_time) AS lastSeen
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('QueryFinish', 'ExceptionWhileProcessing', 'ExceptionBeforeStart')
            GROUP BY user
            ORDER BY totalQueries DESC
            LIMIT 100
            """;

    private static final String STORAGE_SQL = """
            SELECT database,
                   uniqExact(`table`) AS tables,
                   count() AS parts,
                   sum(bytes_on_disk) AS storageBytes,
                   sum(rows) AS storageRows
            FROM system.parts
            WHERE active AND :excluded
            GROUP BY database
            """;

    private static final String DATABASE_USAGE_SQL = """
            SELECT database,
                   count() AS totalQueries,
                   countIf(type IN ('ExceptionWhileProcessing', 'ExceptionBeforeStart')) AS failedQueries,
                   sum(query_duration_ms) AS totalTimeMs,
                   sum(read_rows) AS readRows,
                   sum(written_rows) AS writtenRows,
                   uniqExact(user) AS users,
                   max(event_time) AS lastSeen
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type IN ('QueryFinish', 'ExceptionWhileProcessing', 'ExceptionBeforeStart')
              AND :excluded
            GROUP BY database
            ORDER BY totalTimeMs DESC
            LIMIT 100
            """;

    private static final String ACTIVE_DATABASES_SQL = """
            SELECT current_database AS database, count() AS activeQueries
            FROM system.processes
            WHERE query NOT LIKE '%system.processes%'
            GROUP BY current_database
            """;

    private static final String LOW_PERF_SQL = """
            SELECT event_time, database, user, query_duration_ms, read_rows, result_rows,
                   read_bytes, memory_usage, query
            FROM system.query_log
            WHERE event_time >= now() - INTERVAL :hours HOUR
              AND type = 'QueryFinish'
              AND query_kind = 'Select'
              AND read_rows >= :minReadRows
              AND result_rows <= read_rows * :maxRatio
              AND :excluded
              :dbFilter
            ORDER BY read_rows DESC
            LIMIT :limit
            """;

    private final ClickHouseClient client;
    private final ClickHouseProperties properties;
    private final WorkloadProperties config;

    private volatile CachedUsers cachedUsers;
    private volatile CachedDatabases cachedDatabases;

    public WorkloadService(ClickHouseClient client, ClickHouseProperties properties, WorkloadProperties config) {
        this.client = client;
        this.properties = properties;
        this.config = config;
    }

    public UserUsageReport users() {
        long now = System.currentTimeMillis();
        CachedUsers cached = cachedUsers;
        if (cached != null && now - cached.at() < config.cacheTtl().toMillis()) {
            return cached.report();
        }
        synchronized (this) {
            cached = cachedUsers;
            if (cached != null && now - cached.at() < config.cacheTtl().toMillis()) {
                return cached.report();
            }

            Map<String, MutableUser> merged = new HashMap<>();
            boolean[] historyOk = {false};
            String[] historyError = {null};

            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<NodeUsers>> futures = properties.nodes().stream()
                        .map(node -> executor.submit(() -> collectUsers(node)))
                        .toList();
                for (Future<NodeUsers> future : futures) {
                    try {
                        NodeUsers nodeUsers = future.get(20, TimeUnit.SECONDS);
                        mergeActiveUsers(merged, nodeUsers.active());
                        mergeHistoryUsers(merged, nodeUsers.history());
                        historyOk[0] |= nodeUsers.historyOk();
                        if (historyError[0] == null) {
                            historyError[0] = nodeUsers.historyError();
                        }
                    } catch (Exception e) {
                        if (historyError[0] == null) {
                            historyError[0] = rootMessage(e);
                        }
                    }
                }
            }

            boolean available = historyOk[0];
            String error = available ? null : historyError[0];
            List<UserUsage> users = merged.values().stream()
                    .map(user -> user.toUsage(available))
                    .sorted(Comparator.comparingLong(UserUsage::totalQueries).reversed()
                            .thenComparing(Comparator.comparingLong(UserUsage::activeQueries).reversed())
                            .thenComparing(UserUsage::user))
                    .limit(MAX_GROUPS)
                    .toList();

            UserUsageReport report = new UserUsageReport(config.windowHours(), available, users, error);
            cachedUsers = new CachedUsers(report, now);
            return report;
        }
    }

    public DatabaseUsageReport databases() {
        long now = System.currentTimeMillis();
        CachedDatabases cached = cachedDatabases;
        if (cached != null && now - cached.at() < config.cacheTtl().toMillis()) {
            return cached.report();
        }
        synchronized (this) {
            cached = cachedDatabases;
            if (cached != null && now - cached.at() < config.cacheTtl().toMillis()) {
                return cached.report();
            }

            Map<String, MutableDatabase> merged = new HashMap<>();
            boolean[] historyOk = {false};
            String[] historyError = {null};

            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<NodeDatabases>> futures = properties.nodes().stream()
                        .map(node -> executor.submit(() -> collectDatabases(node)))
                        .toList();
                for (Future<NodeDatabases> future : futures) {
                    try {
                        NodeDatabases nodeDatabases = future.get(20, TimeUnit.SECONDS);
                        mergeStorage(merged, nodeDatabases.storage());
                        mergeActiveDatabases(merged, nodeDatabases.active());
                        mergeHistoryDatabases(merged, nodeDatabases.history());
                        historyOk[0] |= nodeDatabases.historyOk();
                        if (historyError[0] == null) {
                            historyError[0] = nodeDatabases.historyError();
                        }
                    } catch (Exception e) {
                        if (historyError[0] == null) {
                            historyError[0] = rootMessage(e);
                        }
                    }
                }
            }

            boolean available = historyOk[0];
            String error = available ? null : historyError[0];
            List<DatabaseUsage> databases = merged.values().stream()
                    .map(database -> database.toUsage(available))
                    .sorted(Comparator.comparingLong(DatabaseUsage::storageBytes).reversed()
                            .thenComparing(Comparator.comparingLong(DatabaseUsage::totalTimeMs).reversed())
                            .thenComparing(DatabaseUsage::database))
                    .limit(MAX_GROUPS)
                    .toList();

            DatabaseUsageReport report =
                    new DatabaseUsageReport(config.windowHours(), available, databases, error);
            cachedDatabases = new CachedDatabases(report, now);
            return report;
        }
    }

    public LowPerfReport lowPerformance(String database, int hours, int limit) {
        int clampedHours = Math.clamp(hours, 1, 168);
        int clampedLimit = Math.clamp(limit, 1, 500);
        String db = blankToNull(database);

        String sql = LOW_PERF_SQL
                .replace(":hours", Integer.toString(clampedHours))
                .replace(":minReadRows", Long.toString(config.lowPerfMinReadRows()))
                .replace(":maxRatio", Double.toString(config.lowPerfMaxResultRatio()))
                .replace(":excluded", EXCLUDED_DATABASES)
                .replace(":dbFilter", dbFilter(db))
                .replace(":limit", Integer.toString(clampedLimit));

        List<LowPerfQuery> items = new ArrayList<>();
        boolean[] ok = {false};
        String[] firstError = {null};

        for (ClickHouseProperties.Node node : properties.nodes()) {
            try {
                items.addAll(parseLowPerf(node.name(), client.query(node, sql)));
                ok[0] = true;
            } catch (Exception e) {
                if (firstError[0] == null) {
                    firstError[0] = rootMessage(e);
                }
            }
        }

        items.sort(Comparator.comparingLong(LowPerfQuery::readRows).reversed());
        if (items.size() > clampedLimit) {
            items = new ArrayList<>(items.subList(0, clampedLimit));
        }

        String error = ok[0] ? null : firstError[0];
        return new LowPerfReport(db, clampedHours, config.lowPerfMinReadRows(),
                config.lowPerfMaxResultRatio(), items.size(), List.copyOf(items), error);
    }

    /* ------------------------------------------------------------ collection */

    private NodeUsers collectUsers(ClickHouseProperties.Node node) {
        List<List<String>> activeRows = List.of();
        List<List<String>> historyRows = List.of();
        boolean historyOk = false;
        String historyError = null;

        try {
            activeRows = client.query(node, ACTIVE_USERS_SQL);
        } catch (Exception e) {
            log.debug("Active users unavailable on {}: {}", node.name(), rootMessage(e));
        }

        try {
            historyRows = client.query(node,
                    USER_USAGE_SQL.replace(":hours", Integer.toString(config.windowHours())));
            historyOk = true;
        } catch (Exception e) {
            historyError = rootMessage(e);
        }

        return new NodeUsers(parseActiveUsers(activeRows), parseHistoryUsers(historyRows), historyOk, historyError);
    }

    private NodeDatabases collectDatabases(ClickHouseProperties.Node node) {
        List<List<String>> storageRows = List.of();
        List<List<String>> activeRows = List.of();
        List<List<String>> historyRows = List.of();
        boolean historyOk = false;
        String historyError = null;

        try {
            storageRows = client.query(node, STORAGE_SQL.replace(":excluded", EXCLUDED_DATABASES));
        } catch (Exception e) {
            log.debug("Storage breakdown unavailable on {}: {}", node.name(), rootMessage(e));
        }

        try {
            activeRows = client.query(node, ACTIVE_DATABASES_SQL);
        } catch (Exception e) {
            log.debug("Active databases unavailable on {}: {}", node.name(), rootMessage(e));
        }

        try {
            historyRows = client.query(node, DATABASE_USAGE_SQL
                    .replace(":hours", Integer.toString(config.windowHours()))
                    .replace(":excluded", EXCLUDED_DATABASES));
            historyOk = true;
        } catch (Exception e) {
            historyError = rootMessage(e);
        }

        return new NodeDatabases(parseStorage(storageRows), parseActiveDatabases(activeRows),
                parseHistoryDatabases(historyRows), historyOk, historyError);
    }

    /* ------------------------------------------------------------ parsing */

    private static Map<String, long[]> parseActiveUsers(List<List<String>> rows) {
        Map<String, long[]> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 3) {
                continue;
            }
            String user = normalizeUser(cell(row, 0));
            long[] values = out.computeIfAbsent(user, key -> new long[2]);
            values[0] += parseLong(cell(row, 1));
            values[1] += parseLong(cell(row, 2));
        }
        return out;
    }

    private static Map<String, MutableUser> parseHistoryUsers(List<List<String>> rows) {
        Map<String, MutableUser> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 9) {
                continue;
            }
            MutableUser user = out.computeIfAbsent(normalizeUser(cell(row, 0)), MutableUser::new);
            user.totalQueries += parseLong(cell(row, 1));
            user.failedQueries += parseLong(cell(row, 2));
            user.totalTimeMs += parseLong(cell(row, 3));
            user.maxDurationMs = Math.max(user.maxDurationMs, parseLong(cell(row, 4)));
            user.readRows += parseLong(cell(row, 5));
            user.writtenRows += parseLong(cell(row, 6));
            user.peakMemoryBytes = Math.max(user.peakMemoryBytes, parseLong(cell(row, 7)));
            user.lastSeen = later(user.lastSeen, cell(row, 8));
        }
        return out;
    }

    private static Map<String, long[]> parseStorage(List<List<String>> rows) {
        Map<String, long[]> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 5) {
                continue;
            }
            String database = normalizeDatabase(cell(row, 0));
            long[] values = out.computeIfAbsent(database, key -> new long[4]);
            values[0] += parseLong(cell(row, 1));
            values[1] += parseLong(cell(row, 2));
            values[2] += parseLong(cell(row, 3));
            values[3] += parseLong(cell(row, 4));
        }
        return out;
    }

    private static Map<String, Long> parseActiveDatabases(List<List<String>> rows) {
        Map<String, Long> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 2) {
                continue;
            }
            out.merge(normalizeDatabase(cell(row, 0)), parseLong(cell(row, 1)), Long::sum);
        }
        return out;
    }

    private static Map<String, MutableDatabase> parseHistoryDatabases(List<List<String>> rows) {
        Map<String, MutableDatabase> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 8) {
                continue;
            }
            MutableDatabase database =
                    out.computeIfAbsent(normalizeDatabase(cell(row, 0)), MutableDatabase::new);
            database.totalQueries += parseLong(cell(row, 1));
            database.failedQueries += parseLong(cell(row, 2));
            database.totalTimeMs += parseLong(cell(row, 3));
            database.readRows += parseLong(cell(row, 4));
            database.writtenRows += parseLong(cell(row, 5));
            database.users = Math.max(database.users, parseLong(cell(row, 6)));
            database.lastSeen = later(database.lastSeen, cell(row, 7));
        }
        return out;
    }

    private static List<LowPerfQuery> parseLowPerf(String node, List<List<String>> rows) {
        List<LowPerfQuery> out = new ArrayList<>();
        for (List<String> row : rows) {
            if (row.size() < 9) {
                continue;
            }
            long readRows = parseLong(cell(row, 4));
            long resultRows = parseLong(cell(row, 5));
            double ratio = readRows > 0 ? (double) resultRows / readRows : 0;
            out.add(new LowPerfQuery(
                    node,
                    cell(row, 0),
                    normalizeDatabase(cell(row, 1)),
                    normalizeUser(cell(row, 2)),
                    parseLong(cell(row, 3)) / 1000.0,
                    readRows,
                    resultRows,
                    parseLong(cell(row, 6)),
                    parseLong(cell(row, 7)),
                    ratio,
                    cell(row, 8)));
        }
        return out;
    }

    /* ------------------------------------------------------------ merging */

    private static void mergeActiveUsers(Map<String, MutableUser> merged, Map<String, long[]> active) {
        active.forEach((user, values) -> {
            MutableUser target = merged.computeIfAbsent(user, MutableUser::new);
            target.activeQueries += values[0];
            target.activeConnections += values[1];
        });
    }

    private static void mergeHistoryUsers(Map<String, MutableUser> merged, Map<String, MutableUser> history) {
        history.forEach((user, source) -> {
            MutableUser target = merged.computeIfAbsent(user, MutableUser::new);
            target.totalQueries += source.totalQueries;
            target.failedQueries += source.failedQueries;
            target.totalTimeMs += source.totalTimeMs;
            target.maxDurationMs = Math.max(target.maxDurationMs, source.maxDurationMs);
            target.readRows += source.readRows;
            target.writtenRows += source.writtenRows;
            target.peakMemoryBytes = Math.max(target.peakMemoryBytes, source.peakMemoryBytes);
            target.lastSeen = later(target.lastSeen, source.lastSeen);
        });
    }

    private static void mergeStorage(Map<String, MutableDatabase> merged, Map<String, long[]> storage) {
        storage.forEach((database, values) -> {
            MutableDatabase target = merged.computeIfAbsent(database, MutableDatabase::new);
            target.tables += values[0];
            target.parts += values[1];
            target.storageBytes += values[2];
            target.storageRows += values[3];
        });
    }

    private static void mergeActiveDatabases(Map<String, MutableDatabase> merged, Map<String, Long> active) {
        active.forEach((database, count) ->
                merged.computeIfAbsent(database, MutableDatabase::new).activeQueries += count);
    }

    private static void mergeHistoryDatabases(Map<String, MutableDatabase> merged,
                                              Map<String, MutableDatabase> history) {
        history.forEach((database, source) -> {
            MutableDatabase target = merged.computeIfAbsent(database, MutableDatabase::new);
            target.totalQueries += source.totalQueries;
            target.failedQueries += source.failedQueries;
            target.totalTimeMs += source.totalTimeMs;
            target.readRows += source.readRows;
            target.writtenRows += source.writtenRows;
            target.users = Math.max(target.users, source.users);
            target.lastSeen = later(target.lastSeen, source.lastSeen);
        });
    }

    /* ------------------------------------------------------------ helpers */

    private static String dbFilter(String database) {
        if (database == null) {
            return "";
        }
        return "AND database = '" + database.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String normalizeUser(String value) {
        return value == null || value.isBlank() ? "default" : value;
    }

    private static String normalizeDatabase(String value) {
        return value == null || value.isBlank() ? "(none)" : value;
    }

    private static String later(String current, String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return current;
        }
        if (current == null || current.isBlank()) {
            return candidate;
        }
        return candidate.compareTo(current) > 0 ? candidate : current;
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

    /* ------------------------------------------------------------ records */

    private record NodeUsers(Map<String, long[]> active, Map<String, MutableUser> history,
                             boolean historyOk, String historyError) {
    }

    private record NodeDatabases(Map<String, long[]> storage, Map<String, Long> active,
                                 Map<String, MutableDatabase> history, boolean historyOk,
                                 String historyError) {
    }

    private record CachedUsers(UserUsageReport report, long at) {
    }

    private record CachedDatabases(DatabaseUsageReport report, long at) {
    }

    private static final class MutableUser {
        private final String user;
        private long activeQueries;
        private long activeConnections;
        private long totalQueries;
        private long failedQueries;
        private long totalTimeMs;
        private long maxDurationMs;
        private long readRows;
        private long writtenRows;
        private long peakMemoryBytes;
        private String lastSeen;

        private MutableUser(String user) {
            this.user = user;
        }

        private UserUsage toUsage(boolean historyAvailable) {
            Double avg = totalQueries > 0 ? (double) totalTimeMs / totalQueries : null;
            return new UserUsage(
                    user,
                    activeQueries,
                    activeConnections,
                    historyAvailable ? totalQueries : 0,
                    historyAvailable ? failedQueries : 0,
                    historyAvailable ? totalTimeMs : 0,
                    historyAvailable ? avg : null,
                    historyAvailable && maxDurationMs > 0 ? (double) maxDurationMs : null,
                    historyAvailable ? readRows : 0,
                    historyAvailable ? writtenRows : 0,
                    historyAvailable && peakMemoryBytes > 0 ? peakMemoryBytes : null,
                    historyAvailable ? lastSeen : null);
        }
    }

    private static final class MutableDatabase {
        private final String database;
        private long tables;
        private long parts;
        private long storageBytes;
        private long storageRows;
        private long activeQueries;
        private long totalQueries;
        private long failedQueries;
        private long totalTimeMs;
        private long readRows;
        private long writtenRows;
        private long users;
        private String lastSeen;

        private MutableDatabase(String database) {
            this.database = database;
        }

        private DatabaseUsage toUsage(boolean historyAvailable) {
            Double avg = totalQueries > 0 ? (double) totalTimeMs / totalQueries : null;
            return new DatabaseUsage(
                    database,
                    tables,
                    parts,
                    storageBytes,
                    storageRows,
                    activeQueries,
                    historyAvailable ? totalQueries : 0,
                    historyAvailable ? failedQueries : 0,
                    historyAvailable ? totalTimeMs : 0,
                    historyAvailable ? avg : null,
                    historyAvailable ? readRows : 0,
                    historyAvailable ? writtenRows : 0,
                    historyAvailable ? users : 0,
                    historyAvailable ? lastSeen : null);
        }
    }
}
