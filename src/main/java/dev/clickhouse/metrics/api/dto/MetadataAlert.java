package dev.clickhouse.metrics.api.dto;

/**
 * One metadata governance finding, e.g. a name outside the naming standard or a missing comment.
 */
public record MetadataAlert(
        String type,
        String severity,
        String object,
        String column,
        String message
) {

    public static final String NAMING = "naming";
    public static final String MISSING_TABLE_COMMENT = "missing_table_comment";
    public static final String MISSING_COLUMN_COMMENT = "missing_column_comment";
}
