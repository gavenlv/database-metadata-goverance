package dev.clickhouse.metrics.service.anomaly;

/**
 * Rule backed by {@code system.query_log}, which can additionally be rendered as a time series.
 */
public interface HistoryAnomalyRule extends AnomalyRule {

    String timeseriesSql(AnomalyScope scope, int bucketSeconds);
}
