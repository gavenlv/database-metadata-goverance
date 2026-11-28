package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Drill-down of a single user: live counters, per-database usage and slowest queries.
 */
public record UserDrilldown(
        String user,
        int windowHours,
        boolean historyAvailable,
        UserUsage summary,
        List<UserDatabaseBreakdown> databases,
        List<UserSlowQuery> slowQueries,
        String error
) {
}
