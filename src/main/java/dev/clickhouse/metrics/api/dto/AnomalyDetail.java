package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Drill-down of a single anomaly rule, optionally filtered by database.
 */
public record AnomalyDetail(
        String rule,
        String title,
        String database,
        int windowHours,
        long total,
        boolean historyAvailable,
        List<DatabaseCount> byDatabase,
        List<AnomalyItem> items,
        String error
) {
}
