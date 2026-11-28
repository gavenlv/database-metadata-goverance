package dev.clickhouse.metrics.service.metrics;

import dev.clickhouse.metrics.api.dto.TableStat;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.util.Rows;
import dev.clickhouse.metrics.util.TtlCache;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Largest tables of the cluster. The result is cached briefly because it changes slowly.
 */
@Component
public class TableService {

    private static final long TABLES_TTL_MS = 15_000L;
    private static final String CACHE_KEY = "tables";

    private final QueryGateway gateway;
    private final ClickHouseProperties properties;
    private final TtlCache<String, List<TableStat>> cache;

    public TableService(QueryGateway gateway, ClickHouseProperties properties) {
        this.gateway = gateway;
        this.properties = properties;
        this.cache = new TtlCache<>(Duration.ofMillis(TABLES_TTL_MS));
    }

    public List<TableStat> tables(int limit) {
        int clampedLimit = Math.clamp(limit, 1, 50);
        TtlCache.Entry<List<TableStat>> cached = cache.entry(CACHE_KEY);
        if (cached != null) {
            return slice(cached.value(), clampedLimit);
        }

        List<TableStat> fetched = fetch();
        if (fetched == null) {
            TtlCache.Entry<List<TableStat>> last = cache.last(CACHE_KEY);
            return slice(last == null ? List.of() : last.value(), clampedLimit);
        }
        cache.put(CACHE_KEY, fetched, System.currentTimeMillis());
        return slice(fetched, clampedLimit);
    }

    private List<TableStat> fetch() {
        for (ClickHouseProperties.Node node : properties.nodes()) {
            try {
                return gateway.query(node, MetricsSql.TABLES_SQL).stream()
                        .filter(row -> row.size() >= 5)
                        .map(row -> new TableStat(
                                Rows.cell(row, 0),
                                Rows.cell(row, 1),
                                Rows.parseLong(Rows.cell(row, 2)),
                                Rows.parseLong(Rows.cell(row, 3)),
                                Rows.parseLong(Rows.cell(row, 4))))
                        .toList();
            } catch (Exception ignored) {
                // try the next node
            }
        }
        return null;
    }

    private static List<TableStat> slice(List<TableStat> tables, int limit) {
        return tables.size() <= limit ? tables : List.copyOf(tables.subList(0, limit));
    }
}
