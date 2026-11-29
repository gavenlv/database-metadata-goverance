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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DegradedApiAcceptanceTest {

    private static final FakeClickHouseServer CLICKHOUSE = new FakeClickHouseServer(false);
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
    void keepsTableAnomaliesWhenQueryLogIsMissing() throws Exception {
        awaitHealth();

        JsonNode summary = json(get("/api/anomalies").body());
        JsonNode rules = summary.get("rules");

        assertThat(rules.size()).isEqualTo(6);
        assertThat(rules.get(0).get("count").asLong()).isZero();
        assertThat(rules.get(0).get("error").isNull()).isFalse();
        assertThat(rules.get(0).get("error").asText()).contains("query_log");

        assertThat(rules.get(3).get("key").asText()).isEqualTo("non_replicated_table");
        assertThat(rules.get(3).get("count").asLong()).isEqualTo(3);
        assertThat(rules.get(3).get("error").isNull()).isTrue();
    }

    @Test
    void keepsActiveUsersAndStorageWhenQueryLogIsMissing() throws Exception {
        awaitHealth();

        JsonNode users = json(get("/api/workload/users").body());
        assertThat(users.get("historyAvailable").asBoolean()).isFalse();
        assertThat(users.get("error").isNull()).isFalse();
        assertThat(users.get("users").get(0).get("user").asText()).isEqualTo("alice");
        assertThat(users.get("users").get(0).get("activeQueries").asLong()).isEqualTo(1);
        assertThat(users.get("users").get(0).get("totalQueries").asLong()).isZero();

        JsonNode databases = json(get("/api/workload/databases").body());
        assertThat(databases.get("historyAvailable").asBoolean()).isFalse();
        assertThat(databases.get("databases").get(0).get("storageBytes").asLong()).isEqualTo(100_000);
        assertThat(databases.get("databases").get(0).get("totalQueries").asLong()).isZero();

        JsonNode lowPerformance = json(get("/api/workload/low-performance").body());
        assertThat(lowPerformance.get("total").asLong()).isZero();
        assertThat(lowPerformance.get("error").isNull()).isFalse();
    }

    @Test
    void keepsMetadataInventoryWhenQueryLogIsMissing() throws Exception {
        awaitHealth();

        JsonNode overview = json(get("/api/metadata/overview").body());
        assertThat(overview.get("tableCount").asLong()).isEqualTo(1);
        assertThat(overview.get("alertCount").asLong()).isEqualTo(7);
        assertThat(overview.get("usageAvailable").asBoolean()).isFalse();
        assertThat(overview.get("usageError").asText()).contains("query_log");
        assertThat(overview.get("error").isNull()).isTrue();

        JsonNode objects = json(get("/api/metadata/objects?database=analytics").body());
        assertThat(objects.get("total").asLong()).isEqualTo(2);
        assertThat(objects.get("error").isNull()).isTrue();
    }

    @Test
    void healthRemainsUpWithQueryLogMissing() throws Exception {
        JsonNode health = awaitHealth();

        assertThat(health.get("status").asText()).isEqualTo("UP");
        assertThat(health.get("nodesOnline").asInt()).isEqualTo(1);
    }

    private JsonNode awaitHealth() throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            HttpResult result = get("/api/health");
            if (result.status() == 200) {
                JsonNode health = json(result.body());
                if ("UP".equals(health.get("status").asText())) {
                    return health;
                }
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Health did not become UP");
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
