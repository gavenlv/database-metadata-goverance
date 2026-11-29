package dev.clickhouse.metrics.service.metadata;

import dev.clickhouse.metrics.api.dto.MetadataAlert;
import dev.clickhouse.metrics.api.dto.MetadataAlertItem;
import dev.clickhouse.metrics.api.dto.MetadataAlertReport;
import dev.clickhouse.metrics.api.dto.MetadataColumn;
import dev.clickhouse.metrics.api.dto.MetadataDatabase;
import dev.clickhouse.metrics.api.dto.MetadataObject;
import dev.clickhouse.metrics.api.dto.MetadataObjectDetail;
import dev.clickhouse.metrics.api.dto.MetadataObjectReport;
import dev.clickhouse.metrics.api.dto.MetadataOverview;
import dev.clickhouse.metrics.api.dto.MetadataUserObjects;
import dev.clickhouse.metrics.clickhouse.ClusterQueryExecutor;
import dev.clickhouse.metrics.clickhouse.NodeResult;
import dev.clickhouse.metrics.clickhouse.QueryGateway;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.config.MetadataProperties;
import dev.clickhouse.metrics.util.Rows;
import dev.clickhouse.metrics.util.TtlCache;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Metadata governance: object inventory from {@code system.tables}/{@code system.columns},
 * naming and comment alerts, and the per-user object usage derived from {@code system.query_log}.
 *
 * <p>ClickHouse does not model table ownership. The inventory is therefore grouped by database
 * (one tenant per database) and the "objects per user" view counts the distinct objects each user
 * accessed in the selected window.
 */
@Service
public class MetadataService {

    private static final int MAX_ALERTS_PER_OBJECT = 12;

    private final QueryGateway gateway;
    private final ClusterQueryExecutor runner;
    private final ClickHouseProperties properties;
    private final MetadataProperties config;
    private final NamingRules namingRules;
    private final TtlCache<String, MetadataOverview> overviewCache;
    private final TtlCache<String, MetadataObjectReport> objectsCache;
    private final TtlCache<String, MetadataAlertReport> alertsCache;

    public MetadataService(QueryGateway gateway, ClusterQueryExecutor runner,
                           ClickHouseProperties properties, MetadataProperties config) {
        this.gateway = gateway;
        this.runner = runner;
        this.properties = properties;
        this.config = config;
        this.namingRules = new NamingRules(config);
        this.overviewCache = new TtlCache<>(config.cacheTtl());
        this.objectsCache = new TtlCache<>(config.cacheTtl());
        this.alertsCache = new TtlCache<>(config.cacheTtl());
    }

    /**
     * Cluster-wide object inventory with governance counters and per-user usage.
     */
    public MetadataOverview overview(int hours) {
        int clampedHours = Math.clamp(hours, 1, 168);
        return overviewCache.getOrLoad("overview:" + clampedHours, () -> loadOverview(clampedHours));
    }

    /**
     * Filtered object list. The {@code total} field counts every matching object while the
     * returned list is capped by {@code limit}.
     */
    public MetadataObjectReport objects(String database, String type, String search, int limit) {
        int clampedLimit = Math.clamp(limit, 1, config.maxObjects());
        String db = Rows.blankToNull(database);
        String typeFilter = normalizeType(type);
        String term = Rows.blankToNull(search);
        String key = "objects:" + db + ":" + typeFilter + ":" + term + ":" + clampedLimit;
        return objectsCache.getOrLoad(key, () -> loadObjects(db, typeFilter, term, clampedLimit));
    }

    /**
     * Governance alerts for every scanned object, filtered by database and alert type.
     * Supported types: {@code all}, {@code naming}, {@code description} and the concrete
     * alert types ({@code naming_prefix}, {@code naming_suffix}, {@code naming},
     * {@code missing_table_comment}, {@code missing_column_comment}).
     */
    public MetadataAlertReport alerts(String database, String type, int limit) {
        int clampedLimit = Math.clamp(limit, 1, 5_000);
        String db = Rows.blankToNull(database);
        String filter = normalizeAlertType(type);
        String key = "alerts:" + db + ":" + filter + ":" + clampedLimit;
        return alertsCache.getOrLoad(key, () -> loadAlerts(db, filter, clampedLimit));
    }

    /**
     * Full definition of one object. Empty means the object does not exist in any readable node.
     */
    public Optional<MetadataObjectDetail> object(String database, String table) {
        String db = Rows.blankToNull(database);
        String name = Rows.blankToNull(table);
        if (db == null || name == null) {
            return Optional.empty();
        }
        ClusterObjects cluster = readObjects(db, name);
        return cluster.objects().stream()
                .filter(object -> db.equals(object.row().database()) && name.equals(object.row().name()))
                .findFirst()
                .map(object -> {
                    Evaluation evaluation = evaluate(object);
                    return new MetadataObjectDetail(
                            object.row().database(),
                            object.row().name(),
                            typeOf(object.row().engine()),
                            object.row().engine(),
                            object.node(),
                            object.rows(),
                            object.bytes(),
                            object.row().comment(),
                            object.row().createTableQuery(),
                            object.row().modifiedAt(),
                            evaluation.namingViolations() == 0,
                            namingRules.columnPatternText(),
                            List.copyOf(evaluation.columns()),
                            List.copyOf(evaluation.alerts()),
                            cluster.error());
                });
    }

    private MetadataOverview loadOverview(int hours) {
        ClusterObjects cluster = readObjects(null, null);
        List<MetadataObject> objects = cluster.objects().stream().map(this::toObject).toList();
        Usage usage = loadUsage(hours);

        Map<String, MutableDatabase> byDatabase = new LinkedHashMap<>();
        long tableCount = 0;
        long viewCount = 0;
        long dictionaryCount = 0;
        long columnCount = 0;
        long totalBytes = 0;
        long totalRows = 0;
        long alertCount = 0;
        long namingViolations = 0;
        long namingPrefixViolations = 0;
        long namingSuffixViolations = 0;
        long missingTableComments = 0;
        long missingColumnComments = 0;

        for (MetadataObject object : objects) {
            MutableDatabase database = byDatabase.computeIfAbsent(object.database(),
                    name -> new MutableDatabase(object.database().isEmpty() ? "(none)" : object.database()));
            switch (object.type()) {
                case "view" -> {
                    viewCount++;
                    database.views++;
                }
                case "dictionary" -> {
                    dictionaryCount++;
                    database.dictionaries++;
                }
                default -> {
                    tableCount++;
                    database.tables++;
                }
            }
            long bytes = nz(object.bytes());
            long rows = nz(object.rows());
            columnCount += object.columnCount();
            totalBytes += bytes;
            totalRows += rows;
            alertCount += object.alertCount();
            namingViolations += object.namingViolations();
            namingPrefixViolations += object.namingPrefixViolations();
            namingSuffixViolations += object.namingSuffixViolations();
            missingTableComments += object.missingTableComment() ? 1 : 0;
            missingColumnComments += object.missingColumnComments();

            database.columns += object.columnCount();
            database.bytes += bytes;
            database.rows += rows;
            database.namingViolations += object.namingViolations();
            database.namingPrefixViolations += object.namingPrefixViolations();
            database.namingSuffixViolations += object.namingSuffixViolations();
            database.missingTableComments += object.missingTableComment() ? 1 : 0;
            database.missingColumnComments += object.missingColumnComments();
            database.alertCount += object.alertCount();
        }

        List<MetadataDatabase> databases = byDatabase.values().stream()
                .map(MutableDatabase::toDto)
                .sorted(Comparator.comparingLong(MetadataDatabase::alertCount).reversed()
                        .thenComparing(Comparator.comparingLong(MetadataDatabase::bytes).reversed())
                        .thenComparing(MetadataDatabase::database))
                .toList();

        return new MetadataOverview(
                System.currentTimeMillis(),
                hours,
                databases.size(),
                tableCount,
                viewCount,
                dictionaryCount,
                columnCount,
                totalBytes,
                totalRows,
                alertCount,
                namingViolations,
                namingPrefixViolations,
                namingSuffixViolations,
                missingTableComments,
                missingColumnComments,
                config.namingPattern(),
                config.namingRule(),
                usage.available(),
                usage.error(),
                databases,
                usage.users(),
                cluster.error());
    }

    private MetadataObjectReport loadObjects(String database, String type, String search, int limit) {
        ClusterObjects cluster = readObjects(database, null);
        List<MetadataObject> matching = cluster.objects().stream()
                .map(this::toObject)
                .filter(object -> type == null || "all".equals(type) || type.equals(object.type()))
                .filter(object -> matchesSearch(object, search))
                .sorted(Comparator.comparingLong(MetadataObject::alertCount).reversed()
                        .thenComparing(Comparator.comparingLong((MetadataObject object) -> nz(object.bytes()))
                                .reversed())
                        .thenComparing(MetadataObject::database)
                        .thenComparing(MetadataObject::name))
                .toList();

        List<MetadataObject> limited = matching.size() <= limit
                ? matching
                : List.copyOf(matching.subList(0, limit));
        long alerts = matching.stream().mapToLong(MetadataObject::alertCount).sum();

        return new MetadataObjectReport(database, type, search, matching.size(), alerts,
                List.copyOf(limited), cluster.error());
    }

    private ClusterObjects readObjects(String database, String table) {
        int columnLimit = Math.min(500_000, Math.max(1_000, config.maxObjects() * 20));
        String tablesSql = MetadataSql.tablesSql(database, table, config.maxObjects());
        String columnsSql = MetadataSql.columnsSql(database, table, columnLimit);

        List<NodeResult<NodeData>> results = runner.execute(properties.nodes(),
                node -> readNode(node, tablesSql, columnsSql));

        Map<String, MergedObject> merged = new LinkedHashMap<>();
        boolean ok = false;
        String firstError = null;

        for (NodeResult<NodeData> result : results) {
            if (!result.ok()) {
                if (firstError == null) {
                    firstError = result.error();
                }
                continue;
            }
            NodeData data = result.value();
            for (TableRow row : data.tables().values()) {
                String key = key(row.database(), row.name());
                MergedObject object = merged.get(key);
                if (object == null) {
                    object = new MergedObject(result.node().name(), row);
                    List<ColumnRow> columns = data.columns().get(key);
                    if (columns != null) {
                        object.columns = columns;
                    }
                    merged.put(key, object);
                } else {
                    object.rows = Math.max(object.rows, row.rows());
                    object.bytes = Math.max(object.bytes, row.bytes());
                    if (object.columns.isEmpty()) {
                        List<ColumnRow> columns = data.columns().get(key);
                        if (columns != null) {
                            object.columns = columns;
                        }
                    }
                }
            }
            if (data.tablesOk()) {
                ok = true;
            }
            if (firstError == null) {
                firstError = data.error();
            }
        }

        return new ClusterObjects(List.copyOf(merged.values()), ok, ok ? null : firstError);
    }

    private NodeData readNode(ClickHouseProperties.Node node, String tablesSql, String columnsSql) {
        Map<String, TableRow> tables = new LinkedHashMap<>();
        Map<String, List<ColumnRow>> columns = new HashMap<>();
        boolean tablesOk = false;
        String error = null;

        try {
            for (List<String> row : gateway.query(node, tablesSql)) {
                if (row.size() < 8) {
                    continue;
                }
                TableRow table = new TableRow(
                        text(Rows.cell(row, 0)),
                        text(Rows.cell(row, 1)),
                        text(Rows.cell(row, 2)),
                        Rows.parseLong(Rows.cell(row, 3)),
                        Rows.parseLong(Rows.cell(row, 4)),
                        text(Rows.cell(row, 5)),
                        text(Rows.cell(row, 6)),
                        text(Rows.cell(row, 7)));
                tables.put(key(table.database(), table.name()), table);
            }
            tablesOk = true;
        } catch (Exception e) {
            error = Rows.rootMessage(e);
        }

        try {
            for (List<String> row : gateway.query(node, columnsSql)) {
                if (row.size() < 10) {
                    continue;
                }
                ColumnRow column = new ColumnRow(
                        text(Rows.cell(row, 0)),
                        text(Rows.cell(row, 1)),
                        text(Rows.cell(row, 2)),
                        text(Rows.cell(row, 3)),
                        text(Rows.cell(row, 4)),
                        Rows.parseLong(Rows.cell(row, 5)),
                        text(Rows.cell(row, 6)),
                        text(Rows.cell(row, 7)),
                        "1".equals(text(Rows.cell(row, 8))),
                        "1".equals(text(Rows.cell(row, 9))));
                columns.computeIfAbsent(key(column.database(), column.table()), name -> new ArrayList<>())
                        .add(column);
            }
        } catch (Exception e) {
            if (error == null) {
                error = Rows.rootMessage(e);
            }
        }

        return new NodeData(tables, columns, tablesOk, error);
    }

    private Usage loadUsage(int hours) {
        String sql = MetadataSql.objectsByUserSql(hours);
        List<NodeResult<List<List<String>>>> results =
                runner.execute(properties.nodes(), node -> gateway.query(node, sql));

        Map<String, MutableUser> merged = new HashMap<>();
        boolean ok = false;
        String firstError = null;

        for (NodeResult<List<List<String>>> result : results) {
            if (!result.ok()) {
                if (firstError == null) {
                    firstError = result.error();
                }
                continue;
            }
            for (List<String> row : result.value()) {
                if (row.size() < 5) {
                    continue;
                }
                String user = text(Rows.cell(row, 0));
                if (user.isEmpty()) {
                    user = "-";
                }
                MutableUser usage = merged.computeIfAbsent(user, MutableUser::new);
                usage.objects += Rows.parseLong(Rows.cell(row, 1));
                usage.databases = Math.max(usage.databases, Rows.parseLong(Rows.cell(row, 2)));
                usage.queries += Rows.parseLong(Rows.cell(row, 3));
                usage.lastSeen = later(usage.lastSeen, text(Rows.cell(row, 4)));
            }
            ok = true;
        }

        List<MetadataUserObjects> users = merged.values().stream()
                .map(MutableUser::toDto)
                .sorted(Comparator.comparingLong(MetadataUserObjects::objects).reversed()
                        .thenComparing(MetadataUserObjects::user))
                .toList();

        return new Usage(ok, ok ? null : MetadataSql.historyError(firstError), users);
    }

    private MetadataObject toObject(MergedObject object) {
        Evaluation evaluation = evaluate(object);
        List<MetadataAlert> alerts = evaluation.alerts().size() <= MAX_ALERTS_PER_OBJECT
                ? List.copyOf(evaluation.alerts())
                : List.copyOf(evaluation.alerts().subList(0, MAX_ALERTS_PER_OBJECT));
        return new MetadataObject(
                object.node(),
                object.row().database(),
                object.row().name(),
                typeOf(object.row().engine()),
                object.row().engine(),
                object.rows(),
                object.bytes(),
                evaluation.columns().size(),
                object.row().comment(),
                evaluation.namingViolations() == 0,
                evaluation.namingViolations(),
                evaluation.namingPrefixViolations(),
                evaluation.namingSuffixViolations(),
                evaluation.missingColumnComments(),
                evaluation.missingTableComment(),
                evaluation.alertCount(),
                alerts);
    }

    private Evaluation evaluate(MergedObject object) {
        List<MetadataColumn> columns = new ArrayList<>();
        List<MetadataAlert> alerts = new ArrayList<>();
        String qualified = qualified(object.row().database(), object.row().name());
        long columnNamingViolations = 0;
        long namingPrefixViolations = 0;
        long namingSuffixViolations = 0;
        long missingColumnComments = 0;
        boolean missingTableComment = isBlank(object.row().comment());

        for (NamingRules.Violation violation :
                namingRules.objectViolations(object.row().name(), object.row().engine())) {
            if (MetadataAlert.NAMING_PREFIX.equals(violation.type())) {
                namingPrefixViolations++;
            } else if (MetadataAlert.NAMING_SUFFIX.equals(violation.type())) {
                namingSuffixViolations++;
            }
            alerts.add(new MetadataAlert(violation.type(), "warn", qualified, null, violation.message()));
        }
        if (missingTableComment) {
            alerts.add(new MetadataAlert(MetadataAlert.MISSING_TABLE_COMMENT, "warn", qualified, null,
                    "Object has no description"));
        }

        for (ColumnRow column : object.columns) {
            boolean namingOk = namingRules.columnOk(column.name());
            columns.add(new MetadataColumn(
                    column.name(),
                    column.type(),
                    column.comment(),
                    column.defaultKind(),
                    column.defaultExpression(),
                    column.inPrimaryKey(),
                    column.inSortingKey(),
                    namingOk));
            if (!namingOk) {
                columnNamingViolations++;
                alerts.add(new MetadataAlert(MetadataAlert.NAMING, "warn", qualified, column.name(),
                        "Column name does not match " + namingRules.columnPatternText()));
            }
            if (isBlank(column.comment())) {
                missingColumnComments++;
                alerts.add(new MetadataAlert(MetadataAlert.MISSING_COLUMN_COMMENT, "warn", qualified,
                        column.name(), "Column has no description"));
            }
        }

        long namingViolations = namingPrefixViolations + namingSuffixViolations + columnNamingViolations;
        long alertCount = namingViolations + (missingTableComment ? 1 : 0) + missingColumnComments;
        return new Evaluation(columns, alerts, namingViolations, namingPrefixViolations,
                namingSuffixViolations, missingColumnComments, missingTableComment, alertCount);
    }

    private MetadataAlertReport loadAlerts(String database, String type, int limit) {
        ClusterObjects cluster = readObjects(database, null);
        List<MetadataAlertItem> matching = new ArrayList<>();
        Map<String, Long> counts = new LinkedHashMap<>();

        for (MergedObject object : cluster.objects()) {
            for (MetadataAlert alert : evaluate(object).alerts()) {
                counts.merge(alert.type(), 1L, Long::sum);
                if (!matchesAlertType(alert.type(), type)) {
                    continue;
                }
                matching.add(new MetadataAlertItem(object.row().database(), object.row().name(),
                        alert.type(), alert.severity(), alert.column(), alert.message()));
            }
        }

        matching.sort(Comparator.comparing(MetadataAlertItem::type)
                .thenComparing(MetadataAlertItem::database)
                .thenComparing(MetadataAlertItem::object)
                .thenComparing(item -> item.column() == null ? "" : item.column()));
        List<MetadataAlertItem> limited = matching.size() <= limit
                ? matching
                : List.copyOf(matching.subList(0, limit));

        return new MetadataAlertReport(database, type, matching.size(), counts,
                List.copyOf(limited), cluster.error());
    }

    private static boolean matchesAlertType(String alertType, String filter) {
        if (filter == null || "all".equals(filter)) {
            return true;
        }
        return switch (filter) {
            case "naming" -> alertType.startsWith("naming");
            case "description" -> alertType.endsWith("_comment");
            default -> filter.equals(alertType);
        };
    }

    private boolean matchesSearch(MetadataObject object, String term) {
        if (term == null) {
            return true;
        }
        String needle = term.toLowerCase(Locale.ROOT);
        return object.name().toLowerCase(Locale.ROOT).contains(needle)
                || object.database().toLowerCase(Locale.ROOT).contains(needle)
                || object.engine().toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String normalizeType(String type) {
        if (type == null || type.isBlank()) {
            return "all";
        }
        String normalized = type.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "table", "view", "dictionary" -> normalized;
            default -> "all";
        };
    }

    private static String normalizeAlertType(String type) {
        if (type == null || type.isBlank()) {
            return "all";
        }
        String normalized = type.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "naming", "description", "naming_prefix", "naming_suffix",
                 "missing_table_comment", "missing_column_comment" -> normalized;
            default -> "all";
        };
    }

    private static String typeOf(String engine) {
        if (engine == null || engine.isBlank()) {
            return "table";
        }
        if ("Dictionary".equals(engine)) {
            return "dictionary";
        }
        return engine.endsWith("View") ? "view" : "table";
    }

    private static String qualified(String database, String name) {
        return database == null || database.isEmpty() ? name : database + "." + name;
    }

    private static String key(String database, String name) {
        return database + "\u0000" + name;
    }

    private static String text(String value) {
        return value == null || "\\N".equals(value) ? "" : value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank() || "\\N".equals(value);
    }

    private static long nz(Long value) {
        return value == null ? 0 : value;
    }

    private static String later(String current, String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return current;
        }
        if (current == null || current.isBlank()) {
            return candidate;
        }
        return candidate.compareTo(current) > 0 ? candidate : current;
    }

    private record TableRow(String database, String name, String engine, long rows, long bytes,
                            String comment, String modifiedAt, String createTableQuery) {
    }

    private record ColumnRow(String database, String table, String name, String type, String comment,
                             long position, String defaultKind, String defaultExpression,
                             boolean inPrimaryKey, boolean inSortingKey) {
    }

    private record NodeData(Map<String, TableRow> tables, Map<String, List<ColumnRow>> columns,
                            boolean tablesOk, String error) {
    }

    private record ClusterObjects(List<MergedObject> objects, boolean ok, String error) {
    }

    private record Evaluation(List<MetadataColumn> columns, List<MetadataAlert> alerts,
                              long namingViolations, long namingPrefixViolations,
                              long namingSuffixViolations, long missingColumnComments,
                              boolean missingTableComment, long alertCount) {
    }

    private record Usage(boolean available, String error, List<MetadataUserObjects> users) {
    }

    private static final class MergedObject {
        private final String node;
        private final TableRow row;
        private List<ColumnRow> columns = List.of();
        private long rows;
        private long bytes;

        private MergedObject(String node, TableRow row) {
            this.node = node;
            this.row = row;
            this.rows = row.rows();
            this.bytes = row.bytes();
        }

        private String node() {
            return node;
        }

        private TableRow row() {
            return row;
        }

        private long rows() {
            return rows;
        }

        private long bytes() {
            return bytes;
        }
    }

    private static final class MutableDatabase {
        private final String database;
        private long tables;
        private long views;
        private long dictionaries;
        private long columns;
        private long bytes;
        private long rows;
        private long namingViolations;
        private long namingPrefixViolations;
        private long namingSuffixViolations;
        private long missingTableComments;
        private long missingColumnComments;
        private long alertCount;

        private MutableDatabase(String database) {
            this.database = database;
        }

        private MetadataDatabase toDto() {
            return new MetadataDatabase(database, tables, views, dictionaries, columns, bytes, rows,
                    namingViolations, namingPrefixViolations, namingSuffixViolations,
                    missingTableComments, missingColumnComments, alertCount);
        }
    }

    private static final class MutableUser {
        private final String user;
        private long objects;
        private long databases;
        private long queries;
        private String lastSeen;

        private MutableUser(String user) {
            this.user = user;
        }

        private MetadataUserObjects toDto() {
            return new MetadataUserObjects(user, objects, databases, queries, lastSeen);
        }
    }
}
