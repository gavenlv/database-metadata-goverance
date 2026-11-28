package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Counts of one anomaly rule per time bucket.
 */
public record RuleSeries(String rule, List<Long> counts) {
}
