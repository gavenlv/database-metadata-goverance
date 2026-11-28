package dev.clickhouse.metrics.clickhouse;

import dev.clickhouse.metrics.config.ClickHouseProperties;

import java.util.List;

/**
 * Port used by the services to run a query against a single ClickHouse node.
 *
 * <p>Services depend on this abstraction instead of the concrete HTTP client so tests can
 * provide rows without matching SQL strings against a mocked implementation.
 */
public interface QueryGateway {

    List<List<String>> query(ClickHouseProperties.Node node, String sql);
}
