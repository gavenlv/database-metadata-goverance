package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Per-user workload breakdown. Active counters are always available, the query-log based
 * fields are reported with {@code historyAvailable=false} when query_log is disabled.
 */
public record UserUsageReport(
        int windowHours,
        boolean historyAvailable,
        List<UserUsage> users,
        String error
) {
}
