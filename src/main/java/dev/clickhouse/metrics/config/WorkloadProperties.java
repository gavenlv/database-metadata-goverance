package dev.clickhouse.metrics.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Window, thresholds and cache of the workload breakdowns (per user and per database).
 */
@ConfigurationProperties(prefix = "workload")
public record WorkloadProperties(
        int windowHours,
        long lowPerfMinReadRows,
        double lowPerfMaxResultRatio,
        Duration cacheTtl
) {

    public WorkloadProperties {
        windowHours = windowHours <= 0 ? 24 : Math.min(windowHours, 168);
        lowPerfMinReadRows = lowPerfMinReadRows <= 0 ? 1_000_000L : lowPerfMinReadRows;
        lowPerfMaxResultRatio =
                lowPerfMaxResultRatio <= 0 || lowPerfMaxResultRatio > 1 ? 0.01 : lowPerfMaxResultRatio;
        cacheTtl = cacheTtl == null ? Duration.ofSeconds(30) : cacheTtl;
    }
}
