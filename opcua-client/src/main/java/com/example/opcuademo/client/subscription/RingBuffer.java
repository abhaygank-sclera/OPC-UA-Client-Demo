package com.example.opcuademo.client.subscription;

import java.util.ArrayList;
import java.util.List;

/** Fixed-capacity buffer that overwrites its oldest element. Thread-safe. */
public final class RingBuffer<T> {

  private final Object[] items;
  private int next;
  private int size;

  public RingBuffer(int capacity) {
    if (capacity < 1) {
      throw new IllegalArgumentException("capacity must be positive");
    }
    this.items = new Object[capacity];
  }

  public synchronized void add(T item) {
    items[next] = item;
    next = (next + 1) % items.length;
    size = Math.min(size + 1, items.length);
  }

  /** The newest {@code limit} elements, newest first. */
  @SuppressWarnings("unchecked")
  public synchronized List<T> latest(int limit) {
    int count = Math.max(0, Math.min(limit, size));
    List<T> result = new ArrayList<>(count);
    for (int i = 1; i <= count; i++) {
      result.add((T) items[Math.floorMod(next - i, items.length)]);
    }
    return result;
  }

  public synchronized int size() {
    return size;
  }

  public int capacity() {
    return items.length;
  }
}
