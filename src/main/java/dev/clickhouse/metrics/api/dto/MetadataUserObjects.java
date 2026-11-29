package dev.clickhouse.metrics.api.dto;

/**
 * Distinct metadata objects accessed by one user in the selected window.
 *
 * <p>Ownership is not modelled by ClickHouse; this usage view answers "how many objects does a
 * user work with" from {@code system.query_log}.
 */
public record MetadataUserObjects(
        String user,
        long objects,
        long databases,
        long queries,
        String lastSeen
) {
}
