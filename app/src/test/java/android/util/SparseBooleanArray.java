package android.util;

import java.util.ArrayList;
import java.util.TreeMap;

/** Working stand-in, so unit tests can run the video library's clip store. */
public class SparseBooleanArray {
    private final TreeMap<Integer, Boolean> map = new TreeMap<>();

    public SparseBooleanArray() {}
    public SparseBooleanArray(int capacity) {}
    public boolean get(int key) { return get(key, false); }
    public boolean get(int key, boolean otherwise) { return map.getOrDefault(key, otherwise); }
    public void put(int key, boolean value) { map.put(key, value); }
    public void append(int key, boolean value) { map.put(key, value); }
    public void delete(int key) { map.remove(key); }
    public void clear() { map.clear(); }
    public int size() { return map.size(); }
    public int keyAt(int index) { return new ArrayList<>(map.keySet()).get(index); }
    public boolean valueAt(int index) { return new ArrayList<>(map.values()).get(index); }
}
