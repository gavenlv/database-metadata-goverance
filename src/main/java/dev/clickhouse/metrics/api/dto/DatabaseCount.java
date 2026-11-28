package dev.clickhouse.metrics.api.dto;

/**
 * Number of anomaly hits for one database.
 */
public record DatabaseCount(String database, long count) {
}
