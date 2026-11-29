package dev.clickhouse.metrics.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Metadata governance settings: object naming standard and cache time.
 *
 * <p>ClickHouse does not expose a table owner, so the metadata overview groups objects by
 * database (tenant) and by the users that accessed them through {@code system.query_log}.
 */
@ConfigurationProperties(prefix = "metadata")
public record MetadataProperties(
        String namingPattern,
        int maxObjects,
        Duration cacheTtl
) {

    public static final String DEFAULT_NAMING_PATTERN = "^[a-z][a-z0-9_]*$";

    public MetadataProperties {
        namingPattern = namingPattern == null || namingPattern.isBlank()
                ? DEFAULT_NAMING_PATTERN
                : namingPattern;
        maxObjects = maxObjects <= 0 ? 2_000 : Math.min(maxObjects, 20_000);
        cacheTtl = cacheTtl == null ? Duration.ofSeconds(60) : cacheTtl;
    }
}
