package dev.clickhouse.metrics.util;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Time based cache used by the read APIs. Entries older than the TTL are treated as absent.
 *
 * <p>{@link #getOrLoad(Object, Supplier)} implements the double-checked load pattern that was
 * previously duplicated by every service.
 */
public final class TtlCache<K, V> {

    public record Entry<V>(V value, long at) {
    }

    private final long ttlMillis;
    private final Map<K, Entry<V>> entries = new ConcurrentHashMap<>();

    public TtlCache(Duration ttl) {
        this.ttlMillis = Math.max(0, ttl.toMillis());
    }

    /**
     * Returns the entry when it is still fresh, otherwise {@code null}.
     */
    public Entry<V> entry(K key) {
        return entry(key, System.currentTimeMillis());
    }

    public Entry<V> entry(K key, long now) {
        Entry<V> entry = entries.get(key);
        if (entry == null || now - entry.at() >= ttlMillis) {
            return null;
        }
        return entry;
    }

    /**
     * Returns the last stored entry even when it is stale. Used as a fallback when a refresh fails.
     */
    public Entry<V> last(K key) {
        return entries.get(key);
    }

    public V get(K key) {
        Entry<V> entry = entry(key);
        return entry == null ? null : entry.value();
    }

    public void put(K key, V value, long now) {
        entries.put(key, new Entry<>(value, now));
    }

    public V getOrLoad(K key, Supplier<V> loader) {
        Entry<V> entry = entry(key);
        if (entry != null) {
            return entry.value();
        }
        synchronized (this) {
            long now = System.currentTimeMillis();
            entry = entry(key, now);
            if (entry != null) {
                return entry.value();
            }
            V value = loader.get();
            entries.put(key, new Entry<>(value, now));
            return value;
        }
    }
}
