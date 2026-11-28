package dev.clickhouse.metrics.service.metrics;

/**
 * One collected sample of a single node. Offline samples carry an error and leave the values
 * {@code null} so the API can render gaps.
 */
public record NodeSample(
        String name,
        String host,
        boolean online,
        String version,
        Long uptimeSeconds,
        Double queryRate,
        Double failedQueryRate,
        Double latencyMs,
        Long runningQueries,
        Long tcpConnections,
        Long httpConnections,
        Long memoryTrackingBytes,
        Long memoryResidentBytes,
        Long totalQueries,
        Long failedQueries,
        Long diskTotal,
        Long diskFree,
        Long diskUsed,
        String error
) {

    public static NodeSample offline(String name, String error) {
        return new NodeSample(name, null, false, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, error);
    }
}
