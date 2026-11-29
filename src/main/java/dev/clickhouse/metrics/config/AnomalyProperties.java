package dev.clickhouse.metrics.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Thresholds and window of the anomaly rules shown on the dashboard.
 */
@ConfigurationProperties(prefix = "anomaly")
public record AnomalyProperties(
        int windowHours,
        long slowSqlMs,
        long slowSqlThreshold,
        long errorSqlThreshold,
        long mutationThreshold,
        long nonReplicatedThreshold,
        long finalSqlThreshold,
        long largeJoinThreshold,
        int largeJoinMinTables,
        long largeJoinMinReadRows,
        Duration cacheTtl
) {

    public AnomalyProperties {
        windowHours = windowHours <= 0 ? 24 : Math.min(windowHours, 168);
        slowSqlMs = slowSqlMs <= 0 ? 60_000L : slowSqlMs;
        largeJoinMinTables = largeJoinMinTables <= 1 ? 2 : largeJoinMinTables;
        largeJoinMinReadRows = largeJoinMinReadRows <= 0 ? 1_000_000L : largeJoinMinReadRows;
        cacheTtl = cacheTtl == null ? Duration.ofSeconds(30) : cacheTtl;
    }
}
