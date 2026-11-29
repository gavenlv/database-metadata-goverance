package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * One metadata object (table, view or dictionary) with its governance counters.
 */
public record MetadataObject(
        String node,
        String database,
        String name,
        String type,
        String engine,
        Long rows,
        Long bytes,
        long columnCount,
        String comment,
        boolean namingOk,
        long namingViolations,
        long namingPrefixViolations,
        long namingSuffixViolations,
        long missingColumnComments,
        boolean missingTableComment,
        long alertCount,
        List<MetadataAlert> alerts
) {
}
