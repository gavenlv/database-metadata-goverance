package dev.clickhouse.metrics.acceptance;

import dev.clickhouse.metrics.config.AnomalyProperties;
import dev.clickhouse.metrics.config.ClickHouseProperties;
import dev.clickhouse.metrics.config.WorkloadProperties;
import dev.clickhouse.metrics.support.FakeClickHouseServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiAcceptanceTest {

    private static final FakeClickHouseServer CLICKHOUSE = new FakeClickHouseServer(true);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newHttpClient();

    @Value("${local.server.port}")
    private int port;

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        ClickHouseProperties clickHouseProperties() {
            return new ClickHouseProperties(
                    List.of(new ClickHouseProperties.Node("node-1", CLICKHOUSE.url(), "default", "")),
                    Duration.ofSeconds(2),
                    30,
                    null,
                    Duration.ofSeconds(15));
        }

        @Bean
        @Primary
        AnomalyProperties anomalyProperties() {
            return new AnomalyProperties(24, 60_000L, 0L, 0L, 50L, 0L, 50L, 0L, 2, 1_000_000L,
                    Duration.ofSeconds(30));
        }

        @Bean
        @Primary
        WorkloadProperties workloadProperties() {
            return new WorkloadProperties(24, 1_000_000L, 0.01, Duration.ofSeconds(30));
        }
    }

    @AfterAll
    static void stopClickHouse() {
        CLICKHOUSE.close();
    }

    @Test
    void servesDashboardAndApiExplorer() throws Exception {
        HttpResult home = get("/");
        assertThat(home.status()).isEqualTo(200);
        assertThat(home.body()).contains("ClickHouse Metrics").contains("api-explorer.html");

        HttpResult explorer = get("/api-explorer.html");
        assertThat(explorer.status()).isEqualTo(200);
        assertThat(explorer.body()).contains("API Explorer").contains("workload-lowperf");
    }

    @Test
    void exposesHealthAndSnapshot() throws Exception {
        JsonNode snapshot = awaitSnapshot();

        assertThat(snapshot.get("nodes").get(0).get("name").asText()).isEqualTo("node-1");
        assertThat(snapshot.get("nodes").get(0).get("online").asBoolean()).isTrue();
        assertThat(snapshot.get("nodes").get(0).get("host").asText()).isEqualTo("node-1");
        assertThat(snapshot.get("totals").get("totalQueries").asLong()).isEqualTo(100);
        assertThat(snapshot.get("queries").get(0).get("query").asText()).isEqualTo("SELECT 1");

        JsonNode health = json(get("/api/health").body());
        assertThat(health.get("status").asText()).isEqualTo("UP");
        assertThat(health.get("nodesOnline").asInt()).isEqualTo(1);
        assertThat(health.get("nodesTotal").asInt()).isEqualTo(1);
    }

    @Test
    void exposesHistoryAndLargestTables() throws Exception {
        awaitSnapshot();

        JsonNode history = json(get("/api/history?minutes=15&maxPoints=10").body());
        assertThat(history.get("timestamps").size()).isGreaterThanOrEqualTo(1);
        assertThat(history.get("nodes").size()).isEqualTo(1);

        JsonNode tables = json(get("/api/tables?limit=5").body());
        assertThat(tables.get(0).get("database").asText()).isEqualTo("analytics");
        assertThat(tables.get(0).get("table").asText()).isEqualTo("events");
        assertThat(tables.get(0).get("bytes").asLong()).isEqualTo(100_000);
    }

    @Test
    void exposesAnomalySummaryDetailAndTimeseries() throws Exception {
        JsonNode summary = json(get("/api/anomalies").body());
        JsonNode rules = summary.get("rules");

        assertThat(rules.size()).isEqualTo(6);
        assertThat(rules.get(0).get("key").asText()).isEqualTo("slow_sql");
        assertThat(rules.get(0).get("count").asLong()).isEqualTo(2);
        assertThat(rules.get(0).get("breached").asBoolean()).isTrue();
        assertThat(rules.get(0).get("byDatabase").get(0).get("database").asText()).isEqualTo("analytics");
        assertThat(rules.get(2).get("key").asText()).isEqualTo("mutation");
        assertThat(rules.get(2).get("breached").asBoolean()).isTrue();
        assertThat(rules.get(3).get("count").asLong()).isEqualTo(3);
        assertThat(rules.get(4).get("count").asLong()).isEqualTo(51);
        assertThat(rules.get(5).get("key").asText()).isEqualTo("large_join");
        assertThat(rules.get(5).get("count").asLong()).isEqualTo(2);
        assertThat(rules.get(5).get("breached").asBoolean()).isTrue();

        JsonNode largeJoin = json(get("/api/anomalies/large_join?database=analytics&limit=10").body());
        assertThat(largeJoin.get("total").asLong()).isEqualTo(2);
        assertThat(largeJoin.get("items").get(0).get("readRows").asLong()).isEqualTo(5_000_000);
        assertThat(largeJoin.get("items").get(0).get("factJoin").asBoolean()).isTrue();
        assertThat(largeJoin.get("items").get(0).get("table").asText())
                .contains("fact_orders").contains("fact_items");

        JsonNode detail = json(get("/api/anomalies/slow_sql?database=analytics&limit=10").body());
        assertThat(detail.get("total").asLong()).isEqualTo(2);
        assertThat(detail.get("items").size()).isEqualTo(1);
        assertThat(detail.get("items").get(0).get("durationSeconds").asDouble()).isEqualTo(90.0);

        assertThat(get("/api/anomalies/not_a_rule").status()).isEqualTo(404);

        JsonNode timeseries = json(get("/api/anomalies/timeseries?hours=24&bucketMinutes=60").body());
        assertThat(timeseries.get("series").size()).isEqualTo(5);
        assertThat(timeseries.get("buckets").size()).isEqualTo(25);

        long slowTotal = 0;
        for (JsonNode count : timeseries.get("series").get(0).get("counts")) {
            slowTotal += count.asLong();
        }
        assertThat(slowTotal).isEqualTo(3);
    }

    @Test
    void exposesWorkloadBreakdowns() throws Exception {
        JsonNode users = json(get("/api/workload/users").body());
        assertThat(users.get("historyAvailable").asBoolean()).isTrue();
        assertThat(users.get("users").get(0).get("user").asText()).isEqualTo("alice");
        assertThat(users.get("users").get(0).get("activeQueries").asLong()).isEqualTo(1);
        assertThat(users.get("users").get(0).get("activeConnections").asLong()).isEqualTo(1);
        assertThat(users.get("users").get(0).get("activeMemoryBytes").asLong()).isEqualTo(1024);
        assertThat(users.get("users").get(0).get("activeReadRows").asLong()).isEqualTo(10);
        assertThat(users.get("users").get(0).get("longestQuerySeconds").asDouble()).isEqualTo(2.0);
        assertThat(users.get("users").get(0).get("totalQueries").asLong()).isEqualTo(10);

        JsonNode drilldown = json(get("/api/workload/users/alice?hours=24&limit=10").body());
        assertThat(drilldown.get("historyAvailable").asBoolean()).isTrue();
        assertThat(drilldown.get("summary").get("user").asText()).isEqualTo("alice");
        assertThat(drilldown.get("databases").get(0).get("database").asText()).isEqualTo("analytics");
        assertThat(drilldown.get("databases").get(0).get("totalQueries").asLong()).isEqualTo(9);
        assertThat(drilldown.get("slowQueries").get(0).get("durationSeconds").asDouble()).isEqualTo(1.5);

        JsonNode databases = json(get("/api/workload/databases").body());
        assertThat(databases.get("historyAvailable").asBoolean()).isTrue();
        assertThat(databases.get("databases").get(0).get("database").asText()).isEqualTo("analytics");
        assertThat(databases.get("databases").get(0).get("tables").asLong()).isEqualTo(2);
        assertThat(databases.get("databases").get(0).get("storageBytes").asLong()).isEqualTo(100_000);

        JsonNode lowPerformance = json(get("/api/workload/low-performance?hours=24&limit=5").body());
        assertThat(lowPerformance.get("total").asLong()).isEqualTo(1);
        assertThat(lowPerformance.get("items").get(0).get("readRows").asLong()).isEqualTo(2_000_000);
        assertThat(lowPerformance.get("items").get(0).get("resultRows").asLong()).isEqualTo(10);
        assertThat(lowPerformance.get("items").get(0).get("resultRatio").asDouble())
                .isCloseTo(0.000005, within(1e-12));
    }

    @Test
    void exposesMetadataOverviewObjectsAndDetail() throws Exception {
        JsonNode overview = json(get("/api/metadata/overview?hours=24").body());
        assertThat(overview.get("tableCount").asLong()).isEqualTo(1);
        assertThat(overview.get("viewCount").asLong()).isEqualTo(1);
        assertThat(overview.get("columnCount").asLong()).isEqualTo(3);
        assertThat(overview.get("alertCount").asLong()).isEqualTo(7);
        assertThat(overview.get("namingViolations").asLong()).isEqualTo(4);
        assertThat(overview.get("namingPrefixViolations").asLong()).isEqualTo(2);
        assertThat(overview.get("namingSuffixViolations").asLong()).isEqualTo(1);
        assertThat(overview.get("namingRule").asText()).contains("stg_", "_v", "_mv", "_rmt");
        assertThat(overview.get("missingTableComments").asLong()).isEqualTo(1);
        assertThat(overview.get("missingColumnComments").asLong()).isEqualTo(2);
        assertThat(overview.get("usageAvailable").asBoolean()).isTrue();
        assertThat(overview.get("databases").get(0).get("database").asText()).isEqualTo("analytics");
        assertThat(overview.get("users").get(0).get("user").asText()).isEqualTo("alice");
        assertThat(overview.get("users").get(0).get("objects").asLong()).isEqualTo(2);

        JsonNode objects = json(get("/api/metadata/objects?database=analytics&limit=10").body());
        assertThat(objects.get("total").asLong()).isEqualTo(2);
        JsonNode events = null;
        for (JsonNode object : objects.get("objects")) {
            if ("events".equals(object.get("name").asText())) {
                events = object;
            }
        }
        assertThat(events).isNotNull();
        assertThat(events.get("alertCount").asLong()).isEqualTo(3);
        assertThat(events.get("namingViolations").asLong()).isEqualTo(2);
        assertThat(events.get("namingPrefixViolations").asLong()).isEqualTo(1);

        JsonNode detail = json(get("/api/metadata/objects/analytics/events").body());
        assertThat(detail.get("engine").asText()).isEqualTo("MergeTree");
        assertThat(detail.get("columns").size()).isEqualTo(2);
        assertThat(detail.get("columns").get(1).get("namingOk").asBoolean()).isFalse();
        assertThat(detail.get("createTableQuery").asText()).contains("CREATE TABLE");
        assertThat(detail.get("alerts").size()).isEqualTo(3);

        JsonNode alerts = json(get("/api/metadata/alerts?database=analytics").body());
        assertThat(alerts.get("total").asLong()).isEqualTo(7);
        assertThat(alerts.get("counts").get("naming_prefix").asLong()).isEqualTo(2);
        assertThat(alerts.get("counts").get("naming_suffix").asLong()).isEqualTo(1);
        assertThat(alerts.get("alerts").size()).isEqualTo(7);

        JsonNode descriptionAlerts = json(get("/api/metadata/alerts?type=description").body());
        assertThat(descriptionAlerts.get("total").asLong()).isEqualTo(3);

        assertThat(get("/api/metadata/objects/analytics/missing").status()).isEqualTo(404);
    }

    private JsonNode awaitSnapshot() throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            HttpResult result = get("/api/snapshot");
            if (result.status() == 200) {
                JsonNode snapshot = json(result.body());
                if (snapshot.get("nodes").size() > 0) {
                    return snapshot;
                }
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Snapshot did not become available");
    }

    private HttpResult get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return new HttpResult(response.statusCode(), response.body());
    }

    private static JsonNode json(String body) {
        return MAPPER.readTree(body);
    }

    private record HttpResult(int status, String body) {
    }
}
