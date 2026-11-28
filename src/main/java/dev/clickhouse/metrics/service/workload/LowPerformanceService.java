package dev.clickhouse.metrics.service.workload;

import dev.clickhouse.metrics.api.dto.LowPerfQuery;
import dev.clickhouse.metrics.api.dto.LowPerfReport;
import dev.clickhouse.metrics.clickhouse.ClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.NodeResult;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.config.WorkloadProperties;
import dev.clickhouse.metrics.util.Rows;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Finds queries that scanned many rows but returned few of them.
 */
@Service
public class LowPerformanceService {

    private final QueryGateway gateway;
    private final ClusterQueryExecutor runner;
    private final ClickHouseProperties properties;
    private final WorkloadProperties config;

    public LowPerformanceService(QueryGateway gateway, ClusterQueryExecutor runner,
                                 ClickHouseProperties properties, WorkloadProperties config) {
        this.gateway = gateway;
        this.runner = runner;
        this.properties = properties;
        this.config = config;
    }

    public LowPerfReport lowPerformance(String database, int hours, int limit) {
        int clampedHours = Math.clamp(hours, 1, 168);
        int clampedLimit = Math.clamp(limit, 1, 500);
        String db = Rows.blankToNull(database);

        String sql = WorkloadSql.LOW_PERF_SQL
                .replace(":hours", Integer.toString(clampedHours))
                .replace(":minReadRows", Long.toString(config.lowPerfMinReadRows()))
                .replace(":maxRatio", Double.toString(config.lowPerfMaxResultRatio()))
                .replace(":excluded", WorkloadSql.EXCLUDED_DATABASES)
                .replace(":dbFilter", WorkloadSql.dbFilter(db))
                .replace(":limit", Integer.toString(clampedLimit));

        List<NodeResult<List<LowPerfQuery>>> results = runner.execute(properties.nodes(),
                node -> parse(node.name(), gateway.query(node, sql)));

        List<LowPerfQuery> items = new ArrayList<>();
        boolean ok = false;
        String firstError = null;
        for (NodeResult<List<LowPerfQuery>> result : results) {
            if (!result.ok()) {
                if (firstError == null) {
                    firstError = result.error();
                }
                continue;
            }
            items.addAll(result.value());
            ok = true;
        }

        items.sort(Comparator.comparingLong(LowPerfQuery::readRows).reversed());
        if (items.size() > clampedLimit) {
            items = new ArrayList<>(items.subList(0, clampedLimit));
        }

        String error = ok ? null : WorkloadSql.historyError(firstError);
        return new LowPerfReport(db, clampedHours, config.lowPerfMinReadRows(),
                config.lowPerfMaxResultRatio(), items.size(), List.copyOf(items), error);
    }

    private static List<LowPerfQuery> parse(String node, List<List<String>> rows) {
        List<LowPerfQuery> out = new ArrayList<>();
        for (List<String> row : rows) {
            if (row.size() < 9) {
                continue;
            }
            long readRows = Rows.parseLong(Rows.cell(row, 4));
            long resultRows = Rows.parseLong(Rows.cell(row, 5));
            double ratio = readRows > 0 ? (double) resultRows / readRows : 0;
            out.add(new LowPerfQuery(
                    node,
                    Rows.cell(row, 0),
                    normalizeDatabase(Rows.cell(row, 1)),
                    normalizeUser(Rows.cell(row, 2)),
                    Rows.parseLong(Rows.cell(row, 3)) / 1000.0,
                    readRows,
                    resultRows,
                    Rows.parseLong(Rows.cell(row, 6)),
                    Rows.parseLong(Rows.cell(row, 7)),
                    ratio,
                    Rows.cell(row, 8)));
        }
        return out;
    }

    private static String normalizeUser(String value) {
        return value == null || value.isBlank() ? "default" : value;
    }

    private static String normalizeDatabase(String value) {
        return value == null || value.isBlank() ? "(none)" : value;
    }
}
