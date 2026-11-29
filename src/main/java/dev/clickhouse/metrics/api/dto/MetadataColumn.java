package dev.clickhouse.metrics.api.dto;

/**
 * One column of a table/view, including the metadata-governance checks.
 */
public record MetadataColumn(
        String name,
        String type,
        String comment,
        String defaultKind,
        String defaultExpression,
        boolean inPrimaryKey,
        boolean inSortingKey,
        boolean namingOk
) {
}
