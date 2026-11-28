package dev.clickhouse.metrics.service.workload;

import dev.clickhouse.metrics.api.dto.DatabaseUsage;
import dev.clickhouse.metrics.api.dto.DatabaseUsageReport;
import dev.clickhouse.metrics.clickhouse.ClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.NodeResult;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.config.WorkloadProperties;
import dev.clickhouse.metrics.util.Rows;
import dev.clickhouse.metrics.util.TtlCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-database workload: storage footprint from {@code system.parts}, active counters from
 * {@code system.processes} and history from {@code system.query_log}.
 */
@Service
public class DatabaseWorkloadService {

    private static final Logger log = LoggerFactory.getLogger(DatabaseWorkloadService.class);
    private static final int MAX_GROUPS = 100;
    private static final String CACHE_KEY = "databases";

    private final QueryGateway gateway;
    private final ClusterQueryExecutor runner;
    private final ClickHouseProperties properties;
    private final WorkloadProperties config;
    private final TtlCache<String, DatabaseUsageReport> cache;

    public DatabaseWorkloadService(QueryGateway gateway, ClusterQueryExecutor runner,
                                   ClickHouseProperties properties, WorkloadProperties config) {
        this.gateway = gateway;
        this.runner = runner;
        this.properties = properties;
        this.config = config;
        this.cache = new TtlCache<>(config.cacheTtl());
    }

    public DatabaseUsageReport databases() {
        return cache.getOrLoad(CACHE_KEY, this::load);
    }

    private DatabaseUsageReport load() {
        String historySql = WorkloadSql.DATABASE_USAGE_SQL
                .replace(":hours", Integer.toString(config.windowHours()))
                .replace(":excluded", WorkloadSql.EXCLUDED_DATABASES);
        List<NodeResult<NodeDatabases>> results = runner.execute(properties.nodes(),
                node -> collect(node, historySql));

        Map<String, MutableDatabase> merged = new HashMap<>();
        boolean historyOk = false;
        String historyError = null;

        for (NodeResult<NodeDatabases> result : results) {
            if (!result.ok()) {
                if (historyError == null) {
                    historyError = result.error();
                }
                continue;
            }
            NodeDatabases nodeDatabases = result.value();
            mergeStorage(merged, nodeDatabases.storage());
            mergeActive(merged, nodeDatabases.active());
            mergeHistory(merged, nodeDatabases.history());
            historyOk |= nodeDatabases.historyOk();
            if (historyError == null) {
                historyError = nodeDatabases.historyError();
            }
        }

        boolean available = historyOk;
        String error = available ? null : WorkloadSql.historyError(historyError);
        List<DatabaseUsage> databases = merged.values().stream()
                .map(database -> database.toUsage(available))
                .sorted(Comparator.comparingLong(DatabaseUsage::storageBytes).reversed()
                        .thenComparing(Comparator.comparingLong(DatabaseUsage::totalTimeMs).reversed())
                        .thenComparing(DatabaseUsage::database))
                .limit(MAX_GROUPS)
                .toList();

        return new DatabaseUsageReport(config.windowHours(), available, databases, error);
    }

    private NodeDatabases collect(ClickHouseProperties.Node node, String historySql) {
        List<List<String>> storageRows = List.of();
        List<List<String>> activeRows = List.of();
        List<List<String>> historyRows = List.of();
        boolean historyOk = false;
        String historyError = null;

        try {
            storageRows = gateway.query(node, WorkloadSql.STORAGE_SQL
                    .replace(":excluded", WorkloadSql.EXCLUDED_DATABASES));
        } catch (Exception e) {
            log.debug("Storage breakdown unavailable on {}: {}", node.name(), Rows.rootMessage(e));
        }

        try {
            activeRows = gateway.query(node, WorkloadSql.ACTIVE_DATABASES_SQL);
        } catch (Exception e) {
            log.debug("Active databases unavailable on {}: {}", node.name(), Rows.rootMessage(e));
        }

        try {
            historyRows = gateway.query(node, historySql);
            historyOk = true;
        } catch (Exception e) {
            historyError = Rows.rootMessage(e);
        }

        return new NodeDatabases(parseStorage(storageRows), parseActive(activeRows),
                parseHistory(historyRows), historyOk, historyError);
    }

    private static Map<String, long[]> parseStorage(List<List<String>> rows) {
        Map<String, long[]> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 5) {
                continue;
            }
            String database = normalizeDatabase(Rows.cell(row, 0));
            long[] values = out.computeIfAbsent(database, key -> new long[4]);
            values[0] += Rows.parseLong(Rows.cell(row, 1));
            values[1] += Rows.parseLong(Rows.cell(row, 2));
            values[2] += Rows.parseLong(Rows.cell(row, 3));
            values[3] += Rows.parseLong(Rows.cell(row, 4));
        }
        return out;
    }

    private static Map<String, Long> parseActive(List<List<String>> rows) {
        Map<String, Long> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 2) {
                continue;
            }
            out.merge(normalizeDatabase(Rows.cell(row, 0)), Rows.parseLong(Rows.cell(row, 1)), Long::sum);
        }
        return out;
    }

    private static Map<String, MutableDatabase> parseHistory(List<List<String>> rows) {
        Map<String, MutableDatabase> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 8) {
                continue;
            }
            MutableDatabase database =
                    out.computeIfAbsent(normalizeDatabase(Rows.cell(row, 0)), MutableDatabase::new);
            database.totalQueries += Rows.parseLong(Rows.cell(row, 1));
            database.failedQueries += Rows.parseLong(Rows.cell(row, 2));
            database.totalTimeMs += Rows.parseLong(Rows.cell(row, 3));
            database.readRows += Rows.parseLong(Rows.cell(row, 4));
            database.writtenRows += Rows.parseLong(Rows.cell(row, 5));
            database.users = Math.max(database.users, Rows.parseLong(Rows.cell(row, 6)));
            database.lastSeen = later(database.lastSeen, Rows.cell(row, 7));
        }
        return out;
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

    private static void mergeActive(Map<String, MutableDatabase> merged, Map<String, Long> active) {
        active.forEach((database, count) ->
                merged.computeIfAbsent(database, MutableDatabase::new).activeQueries += count);
    }

    private static void mergeHistory(Map<String, MutableDatabase> merged,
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

    private record NodeDatabases(Map<String, long[]> storage, Map<String, Long> active,
                                 Map<String, MutableDatabase> history, boolean historyOk,
                                 String historyError) {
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
