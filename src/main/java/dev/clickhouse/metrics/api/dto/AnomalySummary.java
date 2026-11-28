package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * All anomaly rules for the configured window.
 */
public record AnomalySummary(long timestamp, int windowHours, List<AnomalyRuleInfo> rules) {
}
