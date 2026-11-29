package dev.clickhouse.metrics.api.dto;

/**
 * Metadata footprint of one database. In multi-tenant clusters the database is the tenant.
 */
public record MetadataDatabase(
        String database,
        long tables,
        long views,
        long dictionaries,
        long columns,
        long bytes,
        long rows,
        long namingViolations,
        long namingPrefixViolations,
        long namingSuffixViolations,
        long missingTableComments,
        long missingColumnComments,
        long alertCount
) {
}
