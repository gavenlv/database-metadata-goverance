package dev.clickhouse.metrics.service.anomaly;

import dev.clickhouse.metrics.api.dto.AnomalyItem;

import java.util.Comparator;
import java.util.List;

/**
 * One anomaly rule. Every rule knows how to aggregate its counts, load its detail rows, parse
 * those rows and order the resulting items.
 *
 * <p>Adding a new rule therefore means adding one implementation and registering it, instead of
 * editing several UNION blocks and switches inside the service.
 */
public interface AnomalyRule {

    String key();

    String title();

    String description();

    String unit();

    long threshold();

    /**
     * Whether the rule reads {@code system.query_log}. Rules that read {@code system.tables}
     * return {@code false}.
     */
    default boolean historyAvailable() {
        return this instanceof HistoryAnomalyRule;
    }

    String aggregateSql(AnomalyScope scope);

    String detailSql(AnomalyScope scope);

    List<AnomalyItem> parseItems(String node, List<List<String>> rows);

    Comparator<AnomalyItem> detailOrder();
}
