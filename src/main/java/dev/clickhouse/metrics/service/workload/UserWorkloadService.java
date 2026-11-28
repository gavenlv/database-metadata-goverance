package dev.clickhouse.metrics.service.workload;

import dev.clickhouse.metrics.api.dto.UserUsage;
import dev.clickhouse.metrics.api.dto.UserUsageReport;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-user workload: active queries and connections from {@code system.processes}, historical
 * counters from {@code system.query_log}.
 */
@Service
public class UserWorkloadService {

    private static final Logger log = LoggerFactory.getLogger(UserWorkloadService.class);
    private static final int MAX_GROUPS = 100;
    private static final String CACHE_KEY = "users";

    private final QueryGateway gateway;
    private final ClusterQueryExecutor runner;
    private final ClickHouseProperties properties;
    private final WorkloadProperties config;
    private final TtlCache<String, UserUsageReport> cache;

    public UserWorkloadService(QueryGateway gateway, ClusterQueryExecutor runner,
                               ClickHouseProperties properties, WorkloadProperties config) {
        this.gateway = gateway;
        this.runner = runner;
        this.properties = properties;
        this.config = config;
        this.cache = new TtlCache<>(config.cacheTtl());
    }

    public UserUsageReport users() {
        return cache.getOrLoad(CACHE_KEY, this::load);
    }

    private UserUsageReport load() {
        String historySql = WorkloadSql.USER_USAGE_SQL
                .replace(":hours", Integer.toString(config.windowHours()));
        List<NodeResult<NodeUsers>> results = runner.execute(properties.nodes(),
                node -> collect(node, historySql));

        Map<String, MutableUser> merged = new HashMap<>();
        boolean historyOk = false;
        String historyError = null;

        for (NodeResult<NodeUsers> result : results) {
            if (!result.ok()) {
                if (historyError == null) {
                    historyError = result.error();
                }
                continue;
            }
            NodeUsers nodeUsers = result.value();
            mergeActive(merged, nodeUsers.active());
            mergeHistory(merged, nodeUsers.history());
            historyOk |= nodeUsers.historyOk();
            if (historyError == null) {
                historyError = nodeUsers.historyError();
            }
        }

        boolean available = historyOk;
        String error = available ? null : WorkloadSql.historyError(historyError);
        if (!available) {
            configuredUsers().forEach(user -> merged.computeIfAbsent(user, MutableUser::new));
        }
        List<UserUsage> users = merged.values().stream()
                .map(user -> user.toUsage(available))
                .sorted(Comparator.comparingLong(UserUsage::totalQueries).reversed()
                        .thenComparing(Comparator.comparingLong(UserUsage::activeQueries).reversed())
                        .thenComparing(UserUsage::user))
                .limit(MAX_GROUPS)
                .toList();

        return new UserUsageReport(config.windowHours(), available, users, error);
    }

    /**
     * Lists the users configured on the server so the UI still has drilldown targets when
     * query_log is disabled and no query is currently running.
     */
    private Set<String> configuredUsers() {
        for (ClickHouseProperties.Node node : properties.nodes()) {
            try {
                Set<String> users = new LinkedHashSet<>();
                for (List<String> row : gateway.query(node, WorkloadSql.CONFIGURED_USERS_SQL)) {
                    if (!row.isEmpty()) {
                        users.add(normalizeUser(Rows.cell(row, 0)));
                    }
                }
                return users;
            } catch (Exception e) {
                log.debug("Configured users unavailable on {}: {}", node.name(), Rows.rootMessage(e));
            }
        }
        return Set.of();
    }

    private NodeUsers collect(ClickHouseProperties.Node node, String historySql) {        List<List<String>> activeRows = List.of();
        List<List<String>> historyRows = List.of();
        boolean historyOk = false;
        String historyError = null;

        try {
            activeRows = gateway.query(node, WorkloadSql.ACTIVE_USERS_SQL);
        } catch (Exception e) {
            log.debug("Active users unavailable on {}: {}", node.name(), Rows.rootMessage(e));
        }

        try {
            historyRows = gateway.query(node, historySql);
            historyOk = true;
        } catch (Exception e) {
            historyError = Rows.rootMessage(e);
        }

        return new NodeUsers(parseActive(activeRows), parseHistory(historyRows), historyOk, historyError);
    }

    private static Map<String, MutableUser> parseActive(List<List<String>> rows) {
        Map<String, MutableUser> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 6) {
                continue;
            }
            MutableUser user = out.computeIfAbsent(normalizeUser(Rows.cell(row, 0)), MutableUser::new);
            user.activeQueries += Rows.parseLong(Rows.cell(row, 1));
            user.activeConnections += Rows.parseLong(Rows.cell(row, 2));
            user.activeMemoryBytes += Rows.parseLong(Rows.cell(row, 3));
            user.longestQuerySeconds = Math.max(user.longestQuerySeconds,
                    Rows.parseDouble(Rows.cell(row, 4)));
            user.activeReadRows += Rows.parseLong(Rows.cell(row, 5));
        }
        return out;
    }

    private static Map<String, MutableUser> parseHistory(List<List<String>> rows) {
        Map<String, MutableUser> out = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 9) {
                continue;
            }
            MutableUser user = out.computeIfAbsent(normalizeUser(Rows.cell(row, 0)), MutableUser::new);
            user.totalQueries += Rows.parseLong(Rows.cell(row, 1));
            user.failedQueries += Rows.parseLong(Rows.cell(row, 2));
            user.totalTimeMs += Rows.parseLong(Rows.cell(row, 3));
            user.maxDurationMs = Math.max(user.maxDurationMs, Rows.parseLong(Rows.cell(row, 4)));
            user.readRows += Rows.parseLong(Rows.cell(row, 5));
            user.writtenRows += Rows.parseLong(Rows.cell(row, 6));
            user.peakMemoryBytes = Math.max(user.peakMemoryBytes, Rows.parseLong(Rows.cell(row, 7)));
            user.lastSeen = later(user.lastSeen, Rows.cell(row, 8));
        }
        return out;
    }

    private static void mergeActive(Map<String, MutableUser> merged, Map<String, MutableUser> active) {
        active.forEach((user, source) -> {
            MutableUser target = merged.computeIfAbsent(user, MutableUser::new);
            target.activeQueries += source.activeQueries;
            target.activeConnections += source.activeConnections;
            target.activeMemoryBytes += source.activeMemoryBytes;
            target.longestQuerySeconds = Math.max(target.longestQuerySeconds, source.longestQuerySeconds);
            target.activeReadRows += source.activeReadRows;
        });
    }

    private static void mergeHistory(Map<String, MutableUser> merged, Map<String, MutableUser> history) {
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

    private static String normalizeUser(String value) {
        return value == null || value.isBlank() ? "default" : value;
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

    private record NodeUsers(Map<String, MutableUser> active, Map<String, MutableUser> history,
                             boolean historyOk, String historyError) {
    }

    private static final class MutableUser {
        private final String user;
        private long activeQueries;
        private long activeConnections;
        private long activeMemoryBytes;
        private double longestQuerySeconds;
        private long activeReadRows;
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
                    activeMemoryBytes,
                    longestQuerySeconds > 0 ? longestQuerySeconds : null,
                    activeReadRows,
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
}
