package dev.clickhouse.metrics.api;

import dev.clickhouse.metrics.api.dto.Health;
import dev.clickhouse.metrics.api.dto.History;
import dev.clickhouse.metrics.api.dto.Snapshot;
import dev.clickhouse.metrics.api.dto.TableStat;
import dev.clickhouse.metrics.service.MetricsService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping(path = "/api", produces = MediaType.APPLICATION_JSON_VALUE)
public class MetricsController {

    private final MetricsService metricsService;

    public MetricsController(MetricsService metricsService) {
        this.metricsService = metricsService;
    }

    @GetMapping("/health")
    public Health health() {
        return metricsService.health();
    }

    @GetMapping("/snapshot")
    public Snapshot snapshot() {
        return metricsService.snapshot();
    }

    @GetMapping("/history")
    public History history(@RequestParam(defaultValue = "15") int minutes,
                           @RequestParam(defaultValue = "180") int maxPoints) {
        return metricsService.history(minutes, maxPoints);
    }

    @GetMapping("/tables")
    public List<TableStat> tables(@RequestParam(defaultValue = "10") int limit) {
        return metricsService.tables(limit);
    }
}
