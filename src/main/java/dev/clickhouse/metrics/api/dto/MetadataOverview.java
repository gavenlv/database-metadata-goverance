package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Cluster-wide metadata overview: object counts, governance alerts and per-user object usage.
 */
public record MetadataOverview(
        long generatedAt,
        int windowHours,
        int databaseCount,
        long tableCount,
        long viewCount,
        long dictionaryCount,
        long columnCount,
        long totalBytes,
        long totalRows,
        long alertCount,
        long namingViolations,
        long namingPrefixViolations,
        long namingSuffixViolations,
        long missingTableComments,
        long missingColumnComments,
        String namingPattern,
        String namingRule,
        boolean usageAvailable,
        String usageError,
        List<MetadataDatabase> databases,
        List<MetadataUserObjects> users,
        String error
) {
}
