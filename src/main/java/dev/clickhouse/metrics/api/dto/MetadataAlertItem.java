package dev.clickhouse.metrics.api.dto;

/**
 * One governance finding tied to a database object, used by the alert inbox.
 */
public record MetadataAlertItem(
        String database,
        String object,
        String type,
        String severity,
        String column,
        String message
) {
}
