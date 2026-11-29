package dev.clickhouse.metrics.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * Metadata governance settings: object/column naming standard and cache time.
 *
 * <p>Warehouse object names follow the layer convention: a layer prefix
 * ({@code stg_}, {@code dwd_}, {@code dws_}, {@code ads_}, {@code dim_}) plus a suffix that
 * identifies the object kind ({@code _v} view, {@code _mv} materialized view, {@code _rmt}
 * replicated table). Column names follow the column pattern (snake_case by default).
 *
 * <p>ClickHouse does not expose a table owner, so the metadata overview groups objects by
 * database (tenant) and by the users that accessed them through {@code system.query_log}.
 */
@ConfigurationProperties(prefix = "metadata")
public record MetadataProperties(
        String namingPattern,
        List<String> namingPrefixes,
        String viewSuffix,
        String materializedViewSuffix,
        String replicatedTableSuffix,
        int maxObjects,
        Duration cacheTtl
) {

    public static final String DEFAULT_NAMING_PATTERN = "^[a-z][a-z0-9_]*$";
    public static final List<String> DEFAULT_NAMING_PREFIXES = List.of("stg_", "dwd_", "dws_", "ads_", "dim_");
    public static final String DEFAULT_VIEW_SUFFIX = "_v";
    public static final String DEFAULT_MATERIALIZED_VIEW_SUFFIX = "_mv";
    public static final String DEFAULT_REPLICATED_TABLE_SUFFIX = "_rmt";

    public MetadataProperties {
        namingPattern = blankToDefault(namingPattern, DEFAULT_NAMING_PATTERN);
        namingPrefixes = namingPrefixes == null || namingPrefixes.isEmpty()
                ? DEFAULT_NAMING_PREFIXES
                : List.copyOf(namingPrefixes);
        viewSuffix = blankToDefault(viewSuffix, DEFAULT_VIEW_SUFFIX);
        materializedViewSuffix = blankToDefault(materializedViewSuffix, DEFAULT_MATERIALIZED_VIEW_SUFFIX);
        replicatedTableSuffix = blankToDefault(replicatedTableSuffix, DEFAULT_REPLICATED_TABLE_SUFFIX);
        maxObjects = maxObjects <= 0 ? 2_000 : Math.min(maxObjects, 20_000);
        cacheTtl = cacheTtl == null ? Duration.ofSeconds(60) : cacheTtl;
    }

    /**
     * Human readable summary of the object naming standard, shown by the dashboard.
     */
    public String namingRule() {
        return "prefix " + String.join("/", namingPrefixes)
                + " · view " + viewSuffix
                + " · MV " + materializedViewSuffix
                + " · replicated " + replicatedTableSuffix;
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
