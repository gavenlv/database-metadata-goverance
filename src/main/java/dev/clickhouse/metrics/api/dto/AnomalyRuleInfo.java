package dev.clickhouse.metrics.api.dto;

/**
 * Aggregated state of one anomaly rule.
 */
public record AnomalyRuleInfo(
        String key,
        String title,
        String description,
        String unit,
        long threshold,
        long count,
        boolean breached,
        boolean historyAvailable,
        java.util.List<DatabaseCount> byDatabase,
        String error
) {
}
