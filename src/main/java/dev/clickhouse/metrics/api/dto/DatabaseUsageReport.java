package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Per-database workload breakdown. Storage is read from system.parts and is always available;
 * query counters come from system.query_log.
 */
public record DatabaseUsageReport(
        int windowHours,
        boolean historyAvailable,
        List<DatabaseUsage> databases,
        String error
) {
}
