package dev.clickhouse.metrics.api.dto;

import java.util.List;

/**
 * Full definition of one metadata object: DDL, columns and governance alerts.
 */
public record MetadataObjectDetail(
        String database,
        String name,
        String type,
        String engine,
        String node,
        Long rows,
        Long bytes,
        String comment,
        String createTableQuery,
        String metadataModifiedAt,
        boolean namingOk,
        String namingPattern,
        List<MetadataColumn> columns,
        List<MetadataAlert> alerts,
        String error
) {
}
