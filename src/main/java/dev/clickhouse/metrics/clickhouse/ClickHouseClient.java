package dev.clickhouse.metrics.clickhouse;

import dev.clickhouse.metrics.config.ClickHouseProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Minimal ClickHouse HTTP client. Results are requested as TabSeparated which keeps parsing
 * dependency free and stable across ClickHouse releases.
 */
@Component
public class ClickHouseClient implements QueryGateway {

    private final HttpClient httpClient;
    private final ClickHouseProperties properties;
    private final ClickHouseCredentials credentials;

    public ClickHouseClient(ClickHouseProperties properties, ClickHouseCredentials credentials) {
        this.properties = properties;
        this.credentials = credentials;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.timeout())
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * Runs a query against a single node and returns the rows as raw strings.
     */
    @Override
    public List<List<String>> query(ClickHouseProperties.Node node, String sql) {
        String uri = node.url() + "/?default_format=TabSeparated&wait_end_of_query=1";
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(uri))
                .timeout(properties.timeout())
                .header("Content-Type", "text/plain; charset=UTF-8")
                .header("Accept-Encoding", "identity")
                .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8));

        ClickHouseCredentials.Credential credential = credentials.resolve(node);
        if (credential.user() != null && !credential.user().isBlank()) {
            request.header("X-ClickHouse-User", credential.user());
        }
        if (credential.password() != null && !credential.password().isEmpty()) {
            request.header("X-ClickHouse-Key", credential.password());
        }

        try {
            HttpResponse<String> response =
                    httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new ClickHouseRequestException(
                        "HTTP " + response.statusCode() + " - " + truncate(response.body(), 300));
            }
            return TabSeparatedParser.parse(response.body());
        } catch (IOException e) {
            throw new ClickHouseRequestException(e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClickHouseRequestException("Interrupted while querying " + node.name(), e);
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String singleLine = value.replace('\n', ' ').strip();
        return singleLine.length() <= max ? singleLine : singleLine.substring(0, max) + "...";
    }
}
