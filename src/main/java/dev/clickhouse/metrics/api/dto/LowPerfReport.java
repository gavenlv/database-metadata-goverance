package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Result of the low performance query scan.
 */
public record LowPerfReport(
        String database,
        int windowHours,
        long minReadRows,
        double maxResultRatio,
        long total,
        List<LowPerfQuery> items,
        String error
) {
}
