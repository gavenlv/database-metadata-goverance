package dev.clickhouse.metrics.service.workload;

import dev.clickhouse.metrics.api.dto.UserDatabaseBreakdown;
import dev.clickhouse.metrics.api.dto.UserDrilldown;
import dev.clickhouse.metrics.api.dto.UserSlowQuery;
import dev.clickhouse.metrics.api.dto.UserUsage;
import dev.clickhouse.metrics.clickhouse.ClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.NodeResult;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.util.Rows;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Drill-down of a single user: per-database usage and slowest queries from
 * {@code system.query_log}, plus the live counters already exposed by {@link UserWorkloadService}.
 */
@Service
public class UserDrilldownService {

    private final QueryGateway gateway;
    private final ClusterQueryExecutor runner;
    private final ClickHouseProperties properties;
    private final UserWorkloadService users;

    public UserDrilldownService(QueryGateway gateway, ClusterQueryExecutor runner,
                                ClickHouseProperties properties, UserWorkloadService users) {
        this.gateway = gateway;
        this.runner = runner;
        this.properties = properties;
        this.users = users;
    }

    public UserDrilldown drilldown(String user, int hours, int limit) {
        String normalized = user == null || user.isBlank() ? "default" : user;
        int clampedHours = Math.clamp(hours, 1, 168);
        int clampedLimit = Math.clamp(limit, 1, 100);

        String databaseSql = WorkloadSql.USER_DATABASE_SQL
                .replace(":hours", Integer.toString(clampedHours))
                .replace(":user", WorkloadSql.userFilter(normalized))
                .replace(":excluded", WorkloadSql.EXCLUDED_DATABASES);
        String slowSql = WorkloadSql.USER_SLOW_SQL
                .replace(":hours", Integer.toString(clampedHours))
                .replace(":user", WorkloadSql.userFilter(normalized))
                .replace(":limit", Integer.toString(clampedLimit));

        List<NodeResult<NodeDrilldown>> results = runner.execute(properties.nodes(),
                node -> collect(node, databaseSql, slowSql));

        Map<String, MutableDatabase> merged = new HashMap<>();
        List<UserSlowQuery> slowQueries = new ArrayList<>();
        boolean historyOk = false;
        String firstError = null;

        for (NodeResult<NodeDrilldown> result : results) {
            if (!result.ok()) {
                if (firstError == null) {
                    firstError = result.error();
                }
                continue;
            }
            NodeDrilldown nodeDrilldown = result.value();
            nodeDrilldown.databases().forEach((database, source) ->
                    merged.computeIfAbsent(database, MutableDatabase::new).merge(source));
            slowQueries.addAll(nodeDrilldown.slowQueries());
            historyOk |= nodeDrilldown.ok();
            if (firstError == null) {
                firstError = nodeDrilldown.error();
            }
        }

        slowQueries.sort(Comparator.comparingDouble(UserSlowQuery::durationSeconds).reversed());
        if (slowQueries.size() > clampedLimit) {
            slowQueries = new ArrayList<>(slowQueries.subList(0, clampedLimit));
        }

        List<UserDatabaseBreakdown> databases = merged.values().stream()
                .map(MutableDatabase::toBreakdown)
                .sorted(Comparator.comparingLong(UserDatabaseBreakdown::totalTimeMs).reversed())
                .toList();

        UserUsage summary = users.users().users().stream()
                .filter(usage -> usage.user().equals(normalized))
                .findFirst()
                .orElse(null);

        String error = historyOk ? null : WorkloadSql.historyError(firstError);
        return new UserDrilldown(normalized, clampedHours, historyOk, summary, databases,
                List.copyOf(slowQueries), error);
    }

    private NodeDrilldown collect(ClickHouseProperties.Node node, String databaseSql, String slowSql) {
        Map<String, MutableDatabase> databases = new HashMap<>();
        List<UserSlowQuery> slowQueries = new ArrayList<>();
        boolean databaseOk = false;
        boolean slowOk = false;
        String error = null;

        try {
            for (List<String> row : gateway.query(node, databaseSql)) {
                if (row.size() < 6) {
                    continue;
                }
                MutableDatabase database =
                        databases.computeIfAbsent(normalizeDatabase(Rows.cell(row, 0)), MutableDatabase::new);
                database.totalQueries += Rows.parseLong(Rows.cell(row, 1));
                database.failedQueries += Rows.parseLong(Rows.cell(row, 2));
                database.totalTimeMs += Rows.parseLong(Rows.cell(row, 3));
                database.readRows += Rows.parseLong(Rows.cell(row, 4));
                database.lastSeen = later(database.lastSeen, Rows.cell(row, 5));
            }
            databaseOk = true;
        } catch (Exception e) {
            error = Rows.rootMessage(e);
        }

        try {
            for (List<String> row : gateway.query(node, slowSql)) {
                if (row.size() < 6) {
                    continue;
                }
                slowQueries.add(new UserSlowQuery(
                        Rows.cell(row, 0),
                        normalizeDatabase(Rows.cell(row, 1)),
                        Rows.parseLong(Rows.cell(row, 2)) / 1000.0,
                        Rows.parseLong(Rows.cell(row, 3)),
                        Rows.parseLong(Rows.cell(row, 4)),
                        Rows.truncate(Rows.cell(row, 5), 2000)));
            }
            slowOk = true;
        } catch (Exception e) {
            if (error == null) {
                error = Rows.rootMessage(e);
            }
        }

        return new NodeDrilldown(databases, slowQueries, databaseOk || slowOk, error);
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

    private record NodeDrilldown(Map<String, MutableDatabase> databases, List<UserSlowQuery> slowQueries,
                                 boolean ok, String error) {
    }

    private static final class MutableDatabase {
        private final String database;
        private long totalQueries;
        private long failedQueries;
        private long totalTimeMs;
        private long readRows;
        private String lastSeen;

        private MutableDatabase(String database) {
            this.database = database;
        }

        private void merge(MutableDatabase source) {
            totalQueries += source.totalQueries;
            failedQueries += source.failedQueries;
            totalTimeMs += source.totalTimeMs;
            readRows += source.readRows;
            lastSeen = later(lastSeen, source.lastSeen);
        }

        private UserDatabaseBreakdown toBreakdown() {
            return new UserDatabaseBreakdown(database, totalQueries, failedQueries, totalTimeMs,
                    readRows, lastSeen);
        }
    }
}
