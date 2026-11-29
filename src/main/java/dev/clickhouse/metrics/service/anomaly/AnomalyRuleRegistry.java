package dev.clickhouse.metrics.service.anomaly;

import dev.clickhouse.metrics.config.AnomalyProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Holds the known anomaly rules and combines their SQL fragments into the batch queries used by
 * the dashboard.
 */
@Component
public class AnomalyRuleRegistry {

    private static final String UNION_ALL = "\nUNION ALL\n";

    private final List<AnomalyRule> rules;
    private final Map<String, AnomalyRule> byKey;

    public AnomalyRuleRegistry(AnomalyProperties config) {
        this.rules = List.of(
                new SlowSqlRule(config),
                new ErrorSqlRule(config),
                new MutationRule(config),
                new NonReplicatedTableRule(config),
                new FinalSqlRule(config),
                new LargeJoinRule(config));
        Map<String, AnomalyRule> index = new LinkedHashMap<>();
        for (AnomalyRule rule : rules) {
            index.put(rule.key(), rule);
        }
        this.byKey = Map.copyOf(index);
    }

    public List<AnomalyRule> rules() {
        return rules;
    }

    public Optional<AnomalyRule> find(String key) {
        return Optional.ofNullable(byKey.get(key));
    }

    public List<HistoryAnomalyRule> historyRules() {
        return rules.stream()
                .filter(HistoryAnomalyRule.class::isInstance)
                .map(HistoryAnomalyRule.class::cast)
                .toList();
    }

    public String historyAggregateSql(AnomalyScope scope) {
        return join(historyRules().stream().map(rule -> rule.aggregateSql(scope)).toList());
    }

    public String tableAggregateSql(AnomalyScope scope) {
        return join(rules.stream()
                .filter(rule -> !rule.historyAvailable())
                .map(rule -> rule.aggregateSql(scope))
                .toList());
    }

    public String timeseriesSql(AnomalyScope scope, int bucketSeconds) {
        return join(historyRules().stream()
                .map(rule -> rule.timeseriesSql(scope, bucketSeconds))
                .toList());
    }

    private static String join(List<String> fragments) {
        return fragments.stream().collect(Collectors.joining(UNION_ALL));
    }
}
