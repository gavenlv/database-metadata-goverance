package dev.clickhouse.metrics.service.metadata;

import dev.clickhouse.metrics.api.dto.MetadataAlert;
import dev.clickhouse.metrics.config.MetadataProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Naming standard for warehouse objects.
 *
 * <p>Every table/view name must start with a layer prefix ({@code stg_}, {@code dwd_},
 * {@code dws_}, {@code ads_}, {@code dim_}) and end with the suffix of its kind:
 * {@code _v} for a view, {@code _mv} for a materialized view and {@code _rmt} for a
 * replicated MergeTree table. Plain MergeTree tables only need the layer prefix. Column
 * names follow {@code metadata.naming-pattern} (snake_case by default).
 *
 * <p>Dictionaries are inventory objects rather than warehouse layers, so only their columns
 * are checked.
 */
final class NamingRules {

    enum Kind {
        TABLE, VIEW, MATERIALIZED_VIEW, REPLICATED_TABLE, DICTIONARY
    }

    record Violation(String type, String message) {
    }

    private final List<String> prefixes;
    private final String viewSuffix;
    private final String materializedViewSuffix;
    private final String replicatedTableSuffix;
    private final Pattern columnPattern;
    private final String columnPatternText;

    NamingRules(MetadataProperties config) {
        this.prefixes = config.namingPrefixes();
        this.viewSuffix = config.viewSuffix();
        this.materializedViewSuffix = config.materializedViewSuffix();
        this.replicatedTableSuffix = config.replicatedTableSuffix();
        this.columnPatternText = config.namingPattern();
        this.columnPattern = compile(columnPatternText);
    }

    /**
     * Checks the object name against the layer prefix and the suffix implied by its engine.
     */
    List<Violation> objectViolations(String name, String engine) {
        List<Violation> violations = new ArrayList<>();
        Kind kind = kindOf(engine);
        if (kind == Kind.DICTIONARY) {
            return violations;
        }

        if (!hasLayerPrefix(name)) {
            violations.add(new Violation(MetadataAlert.NAMING_PREFIX,
                    "Name must start with a layer prefix (" + String.join(", ", prefixes) + ")"));
        }

        String requiredSuffix = switch (kind) {
            case VIEW -> viewSuffix;
            case MATERIALIZED_VIEW -> materializedViewSuffix;
            case REPLICATED_TABLE -> replicatedTableSuffix;
            default -> null;
        };
        if (requiredSuffix != null && !endsWithIgnoreCase(name, requiredSuffix)) {
            violations.add(new Violation(MetadataAlert.NAMING_SUFFIX,
                    kindLabel(kind) + " name must end with " + requiredSuffix));
        }
        return violations;
    }

    boolean columnOk(String name) {
        return name != null && !name.isEmpty() && columnPattern.matcher(name).matches();
    }

    String columnPatternText() {
        return columnPatternText;
    }

    static Kind kindOf(String engine) {
        if (engine == null || engine.isBlank()) {
            return Kind.TABLE;
        }
        if ("Dictionary".equals(engine)) {
            return Kind.DICTIONARY;
        }
        if ("MaterializedView".equals(engine)) {
            return Kind.MATERIALIZED_VIEW;
        }
        if (engine.endsWith("View")) {
            return Kind.VIEW;
        }
        if (engine.startsWith("Replicated")) {
            return Kind.REPLICATED_TABLE;
        }
        return Kind.TABLE;
    }

    private boolean hasLayerPrefix(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return prefixes.stream()
                .map(prefix -> prefix.toLowerCase(Locale.ROOT))
                .anyMatch(lower::startsWith);
    }

    private static boolean endsWithIgnoreCase(String name, String suffix) {
        return name != null && name.length() >= suffix.length()
                && name.regionMatches(true, name.length() - suffix.length(), suffix, 0, suffix.length());
    }

    private static String kindLabel(Kind kind) {
        return switch (kind) {
            case VIEW -> "View";
            case MATERIALIZED_VIEW -> "Materialized view";
            case REPLICATED_TABLE -> "Replicated table";
            default -> "Table";
        };
    }

    private static Pattern compile(String pattern) {
        try {
            return Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            return Pattern.compile(MetadataProperties.DEFAULT_NAMING_PATTERN);
        }
    }
}
