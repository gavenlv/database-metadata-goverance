package dev.clickhouse.metrics.clickhouse;

import dev.clickhouse.metrics.config.ClickHouseProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ClickHouseCredentialsTest {

    private static final ClickHouseProperties.Node NODE =
            new ClickHouseProperties.Node("clickhouse1", "http://localhost:8123", "inline-user", "inline-pass");

    @TempDir
    Path tempDir;

    @Test
    void usesInlineCredentialsWhenNoFileIsConfigured() {
        ClickHouseCredentials credentials = new ClickHouseCredentials(properties(null));

        ClickHouseCredentials.Credential resolved = credentials.resolve(NODE);

        assertThat(resolved.user()).isEqualTo("inline-user");
        assertThat(resolved.password()).isEqualTo("inline-pass");
    }

    @Test
    void prefersCredentialsFromFile() throws IOException {
        Path file = write("""
                {"clickhouse1":{"user":"file-user","password":"file-pass"}}
                """);
        ClickHouseCredentials credentials = new ClickHouseCredentials(properties(file));

        ClickHouseCredentials.Credential resolved = credentials.resolve(NODE);

        assertThat(resolved.user()).isEqualTo("file-user");
        assertThat(resolved.password()).isEqualTo("file-pass");
    }

    @Test
    void fallsBackToInlineUserWhenTheFileUserIsBlank() throws IOException {
        Path file = write("""
                {"clickhouse1":{"user":"","password":"file-pass"}}
                """);
        ClickHouseCredentials credentials = new ClickHouseCredentials(properties(file));

        ClickHouseCredentials.Credential resolved = credentials.resolve(NODE);

        assertThat(resolved.user()).isEqualTo("inline-user");
        assertThat(resolved.password()).isEqualTo("file-pass");
    }

    @Test
    void fallsBackToInlineCredentialsForUnknownNodes() throws IOException {
        Path file = write("""
                {"another-node":{"user":"x","password":"y"}}
                """);
        ClickHouseCredentials credentials = new ClickHouseCredentials(properties(file));

        ClickHouseCredentials.Credential resolved = credentials.resolve(NODE);

        assertThat(resolved.user()).isEqualTo("inline-user");
        assertThat(resolved.password()).isEqualTo("inline-pass");
    }

    @Test
    void reloadsTheFileAfterTheRefreshInterval() throws Exception {
        Path file = write("""
                {"clickhouse1":{"user":"u1","password":"p1"}}
                """);
        ClickHouseCredentials credentials = new ClickHouseCredentials(properties(file));

        assertThat(credentials.resolve(NODE).password()).isEqualTo("p1");

        Files.writeString(file, """
                {"clickhouse1":{"user":"u2","password":"p2"}}
                """);
        // Still served from the cache before the TTL elapses.
        assertThat(credentials.resolve(NODE).password()).isEqualTo("p1");

        Thread.sleep(1100);
        ClickHouseCredentials.Credential resolved = credentials.resolve(NODE);

        assertThat(resolved.user()).isEqualTo("u2");
        assertThat(resolved.password()).isEqualTo("p2");
    }

    @Test
    void keepsTheLastGoodCredentialsWhenTheFileBecomesInvalid() throws Exception {
        Path file = write("""
                {"clickhouse1":{"user":"u1","password":"p1"}}
                """);
        ClickHouseCredentials credentials = new ClickHouseCredentials(properties(file));
        assertThat(credentials.resolve(NODE).password()).isEqualTo("p1");

        Files.writeString(file, "{not-json");
        Thread.sleep(1100);

        assertThat(credentials.resolve(NODE).password()).isEqualTo("p1");
    }

    @Test
    void fallsBackToInlineCredentialsWhenTheFileIsDeleted() throws Exception {
        Path file = write("""
                {"clickhouse1":{"user":"u1","password":"p1"}}
                """);
        ClickHouseCredentials credentials = new ClickHouseCredentials(properties(file));
        assertThat(credentials.resolve(NODE).password()).isEqualTo("p1");

        Files.delete(file);
        Thread.sleep(1100);

        ClickHouseCredentials.Credential resolved = credentials.resolve(NODE);

        assertThat(resolved.user()).isEqualTo("inline-user");
        assertThat(resolved.password()).isEqualTo("inline-pass");
    }

    private Path write(String content) throws IOException {
        Path file = tempDir.resolve("credentials.json");
        Files.writeString(file, content);
        return file;
    }

    private static ClickHouseProperties properties(Path file) {
        return new ClickHouseProperties(
                List.of(NODE),
                Duration.ofSeconds(2),
                30,
                file,
                Duration.ofMillis(1000));
    }
}
