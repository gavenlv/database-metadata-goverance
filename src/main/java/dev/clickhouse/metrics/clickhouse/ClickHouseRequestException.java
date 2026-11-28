package dev.clickhouse.metrics.clickhouse;

/**
 * Raised when a ClickHouse HTTP query fails or returns a non-200 response.
 */
public class ClickHouseRequestException extends RuntimeException {

    public ClickHouseRequestException(String message) {
        super(message);
    }

    public ClickHouseRequestException(String message, Throwable cause) {
        super(message, cause);
    }
}
