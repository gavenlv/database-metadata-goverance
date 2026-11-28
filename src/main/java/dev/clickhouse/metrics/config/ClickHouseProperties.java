package dev.clickhouse.metrics.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Configuration of the ClickHouse nodes that are observed by this application.
 *
 * <p>Credentials can be supplied inline ({@code user}/{@code password}) or through a JSON file,
 * which is re-read periodically so rotated secrets are picked up without a restart. The file has
 * the following shape:
 *
 * <pre>
 * {
 *   "clickhouse1": { "user": "default", "password": "..." }
 * }
 * </pre>
 */
@ConfigurationProperties(prefix = "clickhouse")
public record ClickHouseProperties(List<Node> nodes, Duration timeout, int retentionMinutes,
                                   Path credentialsFile, Duration credentialsRefresh) {

    public ClickHouseProperties {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        timeout = timeout == null ? Duration.ofSeconds(4) : timeout;
        retentionMinutes = retentionMinutes <= 0 ? 30 : retentionMinutes;
        credentialsRefresh = credentialsRefresh == null ? Duration.ofSeconds(15) : credentialsRefresh;
    }

    public record Node(String name, String url, String user, String password) {

        public Node {
            if (name == null || name.isBlank()) {
                name = url;
            }
            if (user == null) {
                user = "";
            }
            if (password == null) {
                password = "";
            }
            if (url != null && url.endsWith("/")) {
                url = url.substring(0, url.length() - 1);
            }
        }
    }
}
