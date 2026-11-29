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

    /** Object or column name violates the naming standard. */
    public static final String NAMING = "naming";
    /** Object name lacks one of the layer prefixes (stg_, dwd_, dws_, ads_, dim_). */
    public static final String NAMING_PREFIX = "naming_prefix";
    /** Object name lacks the suffix required by its kind (_v, _mv, _rmt). */
    public static final String NAMING_SUFFIX = "naming_suffix";
    public static final String MISSING_TABLE_COMMENT = "missing_table_comment";
    public static final String MISSING_COLUMN_COMMENT = "missing_column_comment";
}
