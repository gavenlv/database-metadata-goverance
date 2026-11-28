package dev.clickhouse.metrics.service.anomaly;

/**
 * Parameters shared by the anomaly SQL builders: look-back window, optional database filter and
 * detail row limit.
 */
public record AnomalyScope(int hours, String database, int limit) {
}
