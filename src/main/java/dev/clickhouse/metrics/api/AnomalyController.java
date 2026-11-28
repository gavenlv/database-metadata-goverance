package dev.clickhouse.metrics.api;

import dev.clickhouse.metrics.api.dto.AnomalyDetail;
import dev.clickhouse.metrics.api.dto.AnomalySummary;
import dev.clickhouse.metrics.api.dto.AnomalyTimeseries;
import dev.clickhouse.metrics.service.AnomalyService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/anomalies", produces = MediaType.APPLICATION_JSON_VALUE)
public class AnomalyController {

    private final AnomalyService anomalyService;

    public AnomalyController(AnomalyService anomalyService) {
        this.anomalyService = anomalyService;
    }

    /**
     * Aggregated counts of every anomaly rule, with the per-database breakdown.
     */
    @GetMapping
    public AnomalySummary summary() {
        return anomalyService.summary();
    }

    /**
     * Hourly (or custom bucket) counts of every rule over the past N hours, optionally for one database.
     * Example: /api/anomalies/timeseries?database=playground&hours=24&bucketMinutes=60
     */
    @GetMapping("/timeseries")
    public AnomalyTimeseries timeseries(@RequestParam(required = false) String database,
                                        @RequestParam(defaultValue = "24") int hours,
                                        @RequestParam(defaultValue = "60") int bucketMinutes) {
        return anomalyService.timeseries(database, hours, bucketMinutes);
    }

    /**
     * Drill-down of one rule: per-database totals and the offending queries/tables.
     * Example: /api/anomalies/slow_sql?database=playground&hours=24&limit=200
     */
    @GetMapping("/{rule}")
    public AnomalyDetail detail(@PathVariable String rule,
                                @RequestParam(required = false) String database,
                                @RequestParam(defaultValue = "24") int hours,
                                @RequestParam(defaultValue = "200") int limit) {
        return anomalyService.detail(rule, database, hours, limit);
    }
}
