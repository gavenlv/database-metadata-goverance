package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Filtered list of metadata objects.
 */
public record MetadataObjectReport(
        String database,
        String type,
        String search,
        long total,
        long alertCount,
        List<MetadataObject> objects,
        String error
) {
}
