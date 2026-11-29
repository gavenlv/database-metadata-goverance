package dev.clickhouse.metrics.api;

import dev.clickhouse.metrics.api.dto.MetadataAlertReport;
import dev.clickhouse.metrics.api.dto.MetadataObjectDetail;
import dev.clickhouse.metrics.api.dto.MetadataObjectReport;
import dev.clickhouse.metrics.api.dto.MetadataOverview;
import dev.clickhouse.metrics.service.metadata.MetadataService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping(path = "/api/metadata", produces = MediaType.APPLICATION_JSON_VALUE)
public class MetadataController {

    private final MetadataService metadataService;

    public MetadataController(MetadataService metadataService) {
        this.metadataService = metadataService;
    }

    /**
     * Object inventory per database with governance counters and per-user object usage.
     * Example: /api/metadata/overview?hours=24
     */
    @GetMapping("/overview")
    public MetadataOverview overview(@RequestParam(defaultValue = "24") int hours) {
        return metadataService.overview(hours);
    }

    /**
     * Object list, optionally filtered by database, type and a name/engine search term.
     * Example: /api/metadata/objects?database=analytics&type=table&search=event&limit=100
     */
    @GetMapping("/objects")
    public MetadataObjectReport objects(@RequestParam(required = false) String database,
                                        @RequestParam(defaultValue = "all") String type,
                                        @RequestParam(required = false) String search,
                                        @RequestParam(defaultValue = "100") int limit) {
        return metadataService.objects(database, type, search, limit);
    }

    /**
     * Naming and description alerts, optionally narrowed to one database and alert type.
     * Example: /api/metadata/alerts?database=analytics&type=naming
     */
    @GetMapping("/alerts")
    public MetadataAlertReport alerts(@RequestParam(required = false) String database,
                                      @RequestParam(defaultValue = "all") String type,
                                      @RequestParam(defaultValue = "200") int limit) {
        return metadataService.alerts(database, type, limit);
    }

    /**
     * Table definition, columns and governance alerts of one object.
     * Example: /api/metadata/objects/analytics/events
     */
    @GetMapping("/objects/{database}/{table}")
    public MetadataObjectDetail object(@PathVariable String database, @PathVariable String table) {
        return metadataService.object(database, table)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Unknown metadata object: " + database + "." + table));
    }
}
