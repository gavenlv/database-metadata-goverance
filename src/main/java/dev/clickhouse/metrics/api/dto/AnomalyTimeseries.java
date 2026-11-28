package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Counts of every anomaly rule over the past N hours, optionally filtered by database.
 */
public record AnomalyTimeseries(
        String database,
        int hours,
        int bucketMinutes,
        List<Long> buckets,
        List<RuleSeries> series,
        String error
) {
}
