package dev.clickhouse.metrics.api;

import dev.clickhouse.metrics.api.dto.DatabaseUsageReport;
import dev.clickhouse.metrics.api.dto.LowPerfReport;
import dev.clickhouse.metrics.api.dto.UserDrilldown;
import dev.clickhouse.metrics.api.dto.UserUsageReport;
import dev.clickhouse.metrics.service.workload.DatabaseWorkloadService;
import dev.clickhouse.metrics.service.workload.LowPerformanceService;
import dev.clickhouse.metrics.service.workload.UserDrilldownService;
import dev.clickhouse.metrics.service.workload.UserWorkloadService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/workload", produces = MediaType.APPLICATION_JSON_VALUE)
public class WorkloadController {

    private final UserWorkloadService userWorkloadService;
    private final UserDrilldownService userDrilldownService;
    private final DatabaseWorkloadService databaseWorkloadService;
    private final LowPerformanceService lowPerformanceService;

    public WorkloadController(UserWorkloadService userWorkloadService,
                              UserDrilldownService userDrilldownService,
                              DatabaseWorkloadService databaseWorkloadService,
                              LowPerformanceService lowPerformanceService) {
        this.userWorkloadService = userWorkloadService;
        this.userDrilldownService = userDrilldownService;
        this.databaseWorkloadService = databaseWorkloadService;
        this.lowPerformanceService = lowPerformanceService;
    }

    /**
     * Per-user workload: active queries/connections plus query-log counters.
     */
    @GetMapping("/users")
    public UserUsageReport users() {
        return userWorkloadService.users();
    }

    /**
     * Drill-down of one user: live counters, per-database usage and slowest queries.
     * Example: /api/workload/users/alice?hours=24&limit=10
     */
    @GetMapping("/users/{user}")
    public UserDrilldown userDrilldown(@PathVariable String user,
                                       @RequestParam(defaultValue = "24") int hours,
                                       @RequestParam(defaultValue = "10") int limit) {
        return userDrilldownService.drilldown(user, hours, limit);
    }

    /**
     * Per-database storage footprint plus query-log counters.
     */
    @GetMapping("/databases")
    public DatabaseUsageReport databases() {
        return databaseWorkloadService.databases();
    }

    /**
     * Queries that scanned many rows but returned few of them.
     * Example: /api/workload/low-performance?database=playground&hours=24&limit=50
     */
    @GetMapping("/low-performance")
    public LowPerfReport lowPerformance(@RequestParam(required = false) String database,
                                        @RequestParam(defaultValue = "24") int hours,
                                        @RequestParam(defaultValue = "50") int limit) {
        return lowPerformanceService.lowPerformance(database, hours, limit);
    }
}
