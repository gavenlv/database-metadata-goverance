package dev.clickhouse.metrics.clickhouse;

import dev.clickhouse.metrics.config.ClickHouseProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Resolves ClickHouse credentials from an optional JSON file and re-reads it periodically.
 *
 * <p>In Kubernetes the file is backed by a Secret that is synchronised from Google Secret Manager,
 * so rotated passwords are applied without restarting the application.
 */
@Component
public class ClickHouseCredentials {

    private static final Logger log = LoggerFactory.getLogger(ClickHouseCredentials.class);
    private static final TypeReference<Map<String, Credential>> CREDENTIALS_TYPE = new TypeReference<>() {
    };

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final Path file;
    private final long refreshMillis;

    private volatile Map<String, Credential> cache = Map.of();
    private volatile long loadedAt;
    private volatile String loadedContent;

    public ClickHouseCredentials(ClickHouseProperties properties) {
        this.file = properties.credentialsFile();
        this.refreshMillis = Math.max(1000, properties.credentialsRefresh().toMillis());
        if (file != null) {
            log.info("ClickHouse credentials file {} (refresh every {} ms)", file, refreshMillis);
        }
    }

    public Credential resolve(ClickHouseProperties.Node node) {
        Credential dynamic = credentials().get(node.name());
        if (dynamic == null) {
            return new Credential(node.user(), node.password());
        }
        String user = dynamic.user() == null || dynamic.user().isBlank() ? node.user() : dynamic.user();
        String password = dynamic.password() == null ? node.password() : dynamic.password();
        return new Credential(user, password);
    }

    private Map<String, Credential> credentials() {
        if (file == null) {
            return Map.of();
        }
        long now = System.currentTimeMillis();
        if (now - loadedAt < refreshMillis) {
            return cache;
        }
        synchronized (this) {
            if (now - loadedAt < refreshMillis) {
                return cache;
            }
            loadedAt = now;
            try {
                if (!Files.isRegularFile(file)) {
                    if (!cache.isEmpty()) {
                        log.warn("Credentials file {} is gone, falling back to inline credentials", file);
                    }
                    cache = Map.of();
                    loadedContent = null;
                    return cache;
                }
                String content = Files.readString(file);
                if (!content.equals(loadedContent)) {
                    Map<String, Credential> parsed = mapper.readValue(content, CREDENTIALS_TYPE);
                    Map<String, Credential> normalized = new HashMap<>();
                    parsed.forEach((name, credential) -> {
                        if (name != null && credential != null) {
                            normalized.put(name, credential);
                        }
                    });
                    cache = Map.copyOf(normalized);
                    loadedContent = content;
                    log.info("Loaded credentials for nodes {} from {}", cache.keySet(), file);
                }
            } catch (Exception e) {
                log.warn("Unable to read ClickHouse credentials from {}: {}", file, e.getMessage());
            }
            return cache;
        }
    }

    public record Credential(String user, String password) {
    }
}
