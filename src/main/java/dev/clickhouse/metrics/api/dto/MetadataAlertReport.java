package dev.clickhouse.metrics.api.dto;

import java.util.List;
import java.util.Map;

/**
 * Governance alerts across every scanned object, filterable by database and alert type.
 *
 * <p>{@code counts} always holds the per-type totals of the selected database, while
 * {@code alerts} is the filtered (and limited) list.
 */
public record MetadataAlertReport(
        String database,
        String type,
        long total,
        Map<String, Long> counts,
        List<MetadataAlertItem> alerts,
        String error
) {
}
