package dev.clickhouse.metrics.api;

import dev.clickhouse.metrics.api.dto.DatabaseUsageReport;
import dev.clickhouse.metrics.api.dto.LowPerfReport;
import dev.clickhouse.metrics.api.dto.UserUsageReport;
import dev.clickhouse.metrics.service.WorkloadService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/workload", produces = MediaType.APPLICATION_JSON_VALUE)
public class WorkloadController {

    private final WorkloadService workloadService;

    public WorkloadController(WorkloadService workloadService) {
        this.workloadService = workloadService;
    }

    /**
     * Per-user workload: active queries/connections plus query-log counters.
     */
    @GetMapping("/users")
    public UserUsageReport users() {
        return workloadService.users();
    }

    /**
     * Per-database storage footprint plus query-log counters.
     */
    @GetMapping("/databases")
    public DatabaseUsageReport databases() {
        return workloadService.databases();
    }

    /**
     * Queries that scanned many rows but returned few of them.
     * Example: /api/workload/low-performance?database=playground&hours=24&limit=50
     */
    @GetMapping("/low-performance")
    public LowPerfReport lowPerformance(@RequestParam(required = false) String database,
                                        @RequestParam(defaultValue = "24") int hours,
                                        @RequestParam(defaultValue = "50") int limit) {
        return workloadService.lowPerformance(database, hours, limit);
    }
}
