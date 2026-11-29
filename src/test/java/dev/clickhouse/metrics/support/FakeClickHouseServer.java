package dev.clickhouse.metrics.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal in-process ClickHouse HTTP endpoint used by the acceptance tests. It inspects the
 * posted SQL and returns TabSeparated rows that match the shape expected by each query.
 */
public final class FakeClickHouseServer implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final boolean queryLogAvailable;

    public FakeClickHouseServer(boolean queryLogAvailable) {
        this.queryLogAvailable = queryLogAvailable;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(executor);
            server.start();
        } catch (IOException error) {
            throw new IllegalStateException("Unable to start the fake ClickHouse server", error);
        }
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String sql = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Reply reply = reply(sql, queryLogAvailable);
        byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/tab-separated-values; charset=UTF-8");
        exchange.sendResponseHeaders(reply.status(), body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    static Reply reply(String sql, boolean queryLogAvailable) {
        if (sql.contains("hostName()")) {
            return ok("node-1\t25.12.1.1\t3600\n");
        }
        if (sql.contains("FROM system.disks")) {
            return ok("default\t/var/lib/clickhouse\t1000000\t250000\n");
        }
        if (sql.contains("FROM system.metrics")) {
            return ok("""
                    metric\tQuery\t2
                    metric\tTCPConnection\t3
                    metric\tHTTPConnection\t4
                    metric\tMemoryTracking\t5000000
                    async\tMemoryResident\t6000000
                    event\tQuery\t100
                    event\tFailedQuery\t1
                    event\tQueryTimeMicroseconds\t200000
                    """);
        }
        if (sql.contains("FROM system.users")) {
            return ok("alice\nreporter\n");
        }
        if (sql.contains("FROM system.processes")) {
            if (sql.contains("current_database")) {
                return ok("analytics\t1\n");
            }
            if (sql.contains("uniqExact(address)")) {
                return ok("alice\t1\t1\t1024\t2.0\t10\n");
            }
            return ok("q1\talice\t127.0.0.1:5000\t2.0\t1024\t10\t2048\tSELECT 1\n");
        }
        if (sql.contains("FROM system.parts")) {
            if (sql.contains("uniqExact(")) {
                return ok("analytics\t2\t5\t100000\t500\n");
            }
            return ok("analytics\tevents\t100000\t50\t3\n");
        }
        if (sql.contains("FROM system.tables")) {
            if (sql.contains("create_table_query")) {
                return ok("""
                        analytics\tevents\tMergeTree\t100000\t5000000\tevent log\t2026-11-28 10:00:00\tCREATE TABLE analytics.events (`id` UInt64, `BadName` String) ENGINE = MergeTree ORDER BY id
                        analytics\tuser_events\tView\t0\t0\t\\N\t2026-11-28 10:00:00\tCREATE VIEW analytics.user_events AS SELECT * FROM analytics.events
                        """);
            }
            if (sql.contains("count() AS cnt")) {
                return ok("non_replicated_table\tanalytics\t3\n");
            }
            return ok("analytics\tevents\tMergeTree\t50\t100000\n");
        }
        if (sql.contains("FROM system.columns")) {
            return ok("""
                    analytics\tevents\tid\tUInt64\tprimary key\t1\t\t\t1\t1
                    analytics\tevents\tBadName\tString\t\\N\t2\t\t\t0\t0
                    analytics\tuser_events\tid\tUInt64\t\\N\t1\t\t\t0\t0
                    """);
        }
        if (sql.contains("FROM system.query_log")) {
            if (!queryLogAvailable) {
                return new Reply(500, "Code: 60. DB::Exception: Table system.query_log doesn't exist\n");
            }
            if (sql.contains("intDiv(toUnixTimestamp")) {
                long bucket = Math.floorDiv(System.currentTimeMillis() / 1000, 3600) * 3600;
                return ok("slow_sql\t" + bucket + "\t3\nlarge_join\t" + bucket + "\t2\n");
            }
            if (sql.contains("UNION ALL")) {
                return ok("""
                        slow_sql\tanalytics\t2
                        error_sql\tanalytics\t1
                        mutation\tanalytics\t60
                        final_sql\tlogs\t51
                        large_join\tanalytics\t2
                        """);
            }
            if (sql.contains("uniqExact(arrayJoin(tables))")) {
                return ok("alice\t2\t1\t10\t2026-11-28 10:00:00\n");
            }
            if (sql.contains("arrayStringConcat(tables")) {
                return ok("2026-11-28 10:00:00\tanalytics\talice\t30000\t5000000\t5000000\t"
                        + "analytics.fact_orders, analytics.fact_items\t"
                        + "SELECT * FROM analytics.fact_orders o JOIN analytics.fact_items i ON o.id = i.id\n");
            }
            if (sql.contains("AND user = 'alice'")) {
                if (sql.contains("GROUP BY database")) {
                    return ok("analytics\t9\t1\t9000\t900\t2026-11-28 10:00:00\n");
                }
                return ok("2026-11-28 10:00:00\tanalytics\t1500\t2048\t42\t"
                        + "SELECT count() FROM analytics.events\n");
            }
            if (sql.contains("GROUP BY user")) {
                return ok("alice\t10\t1\t10000\t5000\t1000\t0\t9000\t2026-11-28 10:00:00\n");
            }
            if (sql.contains("GROUP BY database")) {
                return ok("analytics\t8\t1\t8000\t800\t0\t2\t2026-11-28 10:00:00\n");
            }
            if (sql.contains("exception_code")) {
                return ok("2026-11-28 10:00:00\tanalytics\talice\t47\tUnknown identifier\t"
                        + "SELECT bad_column FROM analytics.events\n");
            }
            if (sql.contains("query_kind, query_duration_ms")) {
                return ok("2026-11-28 10:00:00\tanalytics\talice\tMutation\t100\t"
                        + "ALTER TABLE analytics.events DELETE WHERE 1\n");
            }
            if (sql.contains("result_rows")) {
                return ok("2026-11-28 10:00:00\tanalytics\talice\t5000\t2000000\t10\t64000000\t"
                        + "1200000\tSELECT * FROM analytics.events\n");
            }
            if (sql.contains("ORDER BY query_duration_ms DESC")) {
                return ok("2026-11-28 10:00:00\tanalytics\talice\t90000\t1000\t100\t"
                        + "SELECT * FROM analytics.events WHERE id = 1\n");
            }
        }
        return ok("");
    }

    private static Reply ok(String body) {
        return new Reply(200, body);
    }

    record Reply(int status, String body) {
    }
}
