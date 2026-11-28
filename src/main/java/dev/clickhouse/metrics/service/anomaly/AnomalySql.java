package dev.clickhouse.metrics.service.anomaly;

import dev.clickhouse.metrics.config.AnomalyProperties;

/**
 * Shared SQL fragments and value formatting for the anomaly rules.
 */
final class AnomalySql {

    static final String EXCLUDED_DATABASES =
            "database NOT IN ('system', 'information_schema', 'INFORMATION_SCHEMA')";

    private AnomalySql() {
    }

    /**
     * Fills the placeholders used by the rule templates. Tokens that are not present in a given
     * template are simply ignored.
     */
    static String fill(String template, AnomalyScope scope, long slowMs, int bucketSeconds) {
        return template
                .replace(":hours", Integer.toString(scope.hours()))
                .replace(":slowMs", Long.toString(slowMs))
                .replace(":excluded", EXCLUDED_DATABASES)
                .replace(":dbFilter", dbFilter(scope.database()))
                .replace(":limit", Integer.toString(scope.limit()))
                .replace(":bucketSeconds", Integer.toString(bucketSeconds));
    }

    static String dbFilter(String database) {
        if (database == null || database.isBlank()) {
            return "";
        }
        return "AND database = '" + database.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    static String databaseName(String value) {
        return value == null || value.isEmpty() ? "-" : value;
    }

    static String windowLabel(AnomalyProperties config) {
        return config.windowHours() + " h";
    }

    static String durationLabel(long millis) {
        return millis % 1000 == 0 ? (millis / 1000) + " s" : millis + " ms";
    }
}
