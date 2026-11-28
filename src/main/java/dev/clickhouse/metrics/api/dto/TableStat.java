package dev.clickhouse.metrics.api.dto;

/**
 * One table ranked by the on-disk size of its active parts.
 */
public record TableStat(
        String database,
        String table,
        long bytes,
        long rows,
        long parts
) {
}
