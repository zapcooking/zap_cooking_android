package android.util;

import java.util.LinkedHashMap;
import java.util.Map;

/** Working stand-in that never evicts, so unit tests can run the real relay pool. */
public class LruCache<K, V> {
    private final LinkedHashMap<K, V> map = new LinkedHashMap<>();
    private final int maxSize;

    public LruCache(int maxSize) { this.maxSize = maxSize; }
    protected V create(K key) { return null; }
    protected int sizeOf(K key, V value) { return 1; }
    protected void entryRemoved(boolean evicted, K key, V oldValue, V newValue) {}
    public synchronized V get(K key) {
        V v = map.get(key);
        if (v == null) { v = create(key); if (v != null) map.put(key, v); }
        return v;
    }
    public synchronized V put(K key, V value) { return map.put(key, value); }
    public synchronized V remove(K key) { return map.remove(key); }
    public synchronized void evictAll() { map.clear(); }
    public synchronized int size() { return map.size(); }
    public synchronized Map<K, V> snapshot() { return new LinkedHashMap<>(map); }
    public int maxSize() { return maxSize; }
    public void resize(int size) {}
    public void trimToSize(int size) {}
}
