package io.sclera.mockvdms.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * The last readings of each numeric or Boolean point, for the dashboard's trend lines. Kept in
 * memory only: the schema stores the last value per point, not a history, so this starts empty
 * when the mock VDMS starts.
 */
@Component
public class ReadingHistory {

  /** One reading: epoch milliseconds and the value (a Boolean as 1 or 0). */
  public record Sample(long t, double v) {}

  static final int CAPACITY = 300;

  private final Map<String, Deque<Sample>> byPoint = new ConcurrentHashMap<>();

  public void add(String configurationId, String nodeKey, long t, double v) {
    Deque<Sample> samples = byPoint.computeIfAbsent(key(configurationId, nodeKey), k -> new ArrayDeque<>());
    synchronized (samples) {
      Sample last = samples.peekLast();
      if (last != null && last.t() == t && last.v() == v) {
        return; // the same reading again (a resend after an outage)
      }
      if (last != null && t < last.t()) {
        return; // older than what is shown already
      }
      samples.addLast(new Sample(t, v));
      while (samples.size() > CAPACITY) {
        samples.removeFirst();
      }
    }
  }

  /** The newest {@code limit} readings, oldest first. */
  public List<Sample> get(String configurationId, String nodeKey, int limit) {
    Deque<Sample> samples = byPoint.get(key(configurationId, nodeKey));
    if (samples == null) {
      return List.of();
    }
    synchronized (samples) {
      List<Sample> all = new ArrayList<>(samples);
      return all.subList(Math.max(0, all.size() - limit), all.size());
    }
  }

  private static String key(String configurationId, String nodeKey) {
    return configurationId + ":" + nodeKey;
  }
}
