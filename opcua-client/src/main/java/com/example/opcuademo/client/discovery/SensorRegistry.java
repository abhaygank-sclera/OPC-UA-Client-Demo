package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.SensorDefinition;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * The current set of sensors, keyed by expanded NodeId. Replaced atomically by discovery; readers
 * never see a partially updated set.
 */
@Component
public class SensorRegistry {

  /** Added, removed and changed NodeIds of a replacement. */
  public record Diff(List<String> added, List<String> removed, List<String> changed) {

    public boolean isEmpty() {
      return added.isEmpty() && removed.isEmpty() && changed.isEmpty();
    }
  }

  private final ApplicationEventPublisher events;
  private volatile Map<String, SensorDefinition> sensors = Map.of();

  public SensorRegistry(ApplicationEventPublisher events, OpcUaMetrics metrics) {
    this.events = events;
    metrics.gauge("opcua.sensors.discovered", "Sensors found by discovery", () -> sensors.size());
  }

  public List<SensorDefinition> all() {
    return List.copyOf(sensors.values());
  }

  public Optional<SensorDefinition> get(String nodeId) {
    return Optional.ofNullable(sensors.get(nodeId));
  }

  public boolean contains(String nodeId) {
    return sensors.containsKey(nodeId);
  }

  public Set<String> nodeIds() {
    return sensors.keySet();
  }

  public int size() {
    return sensors.size();
  }

  /**
   * Replaces all sensors. Publishes a {@link SensorsChangedEvent} only if a sensor was added,
   * removed or changed, so periodic rescans that find nothing new cost no subscription or UI work.
   */
  public synchronized Diff replaceAll(Collection<SensorDefinition> newSensors, String trigger) {
    Map<String, SensorDefinition> next = new LinkedHashMap<>();
    newSensors.forEach(s -> next.put(s.nodeId(), s));

    List<String> added = new ArrayList<>();
    List<String> removed = new ArrayList<>();
    List<String> changed = new ArrayList<>();
    next.forEach((id, definition) -> {
      SensorDefinition known = sensors.get(id);
      if (known == null) {
        added.add(id);
      } else if (!known.equals(definition)) {
        changed.add(id);
      }
    });
    sensors.keySet().stream().filter(k -> !next.containsKey(k)).forEach(removed::add);

    Diff diff = new Diff(added, removed, changed);
    sensors = Collections.unmodifiableMap(next);
    if (!diff.isEmpty()) {
      events.publishEvent(new SensorsChangedEvent(this, List.copyOf(next.values()), added, removed, changed, trigger));
    }
    return diff;
  }
}
