package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.SensorDefinition;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * The current set of monitored variables ("sensors"), keyed by expanded NodeId: those discovery chose,
 * replaced atomically by each run, plus those monitored <em>on demand</em> while an owner (a Devices
 * page showing their device) needs them. Readers never see a partially updated set.
 */
@Component
public class SensorRegistry {

  /** The trigger of the {@link SensorsChangedEvent} for on-demand changes. */
  public static final String ON_DEMAND_TRIGGER = "on demand";

  /** Added, removed and changed NodeIds of a replacement. */
  public record Diff(List<String> added, List<String> removed, List<String> changed) {

    public boolean isEmpty() {
      return added.isEmpty() && removed.isEmpty() && changed.isEmpty();
    }
  }

  /** A variable monitored on demand, and who needs it. */
  private record OnDemand(SensorDefinition sensor, Set<String> owners) {}

  private final ApplicationEventPublisher events;
  /** What discovery chose. */
  private volatile Map<String, SensorDefinition> discovered = Map.of();
  /** Guarded by {@code this}. */
  private final Map<String, OnDemand> onDemand = new LinkedHashMap<>();
  /** Discovered ones (in their order), then the on-demand ones discovery did not choose. */
  private volatile Map<String, SensorDefinition> sensors = Map.of();

  public SensorRegistry(ApplicationEventPublisher events, OpcUaMetrics metrics) {
    this.events = events;
    metrics.gauge("opcua.sensors.discovered", "Sensors found by discovery", () -> discovered.size());
    metrics.gauge("opcua.sensors.on-demand", "Variables monitored only while a Devices page shows them",
        () -> sensors.size() - discovered.size());
  }

  public List<SensorDefinition> all() {
    return List.copyOf(sensors.values());
  }

  /**
   * All sensors in the order they get MonitoredItems: the on-demand ones first, because a user is
   * looking at them, then the discovered ones; {@code max-monitored-items} cuts the end of this list.
   */
  public List<SensorDefinition> prioritized() {
    Map<String, SensorDefinition> view = sensors;
    Map<String, SensorDefinition> found = discovered;
    List<SensorDefinition> ordered = new ArrayList<>(view.size());
    view.values().stream().filter(s -> !found.containsKey(s.nodeId())).forEach(ordered::add);
    ordered.addAll(found.values());
    return ordered;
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

  /** How many sensors discovery chose (without the on-demand ones). */
  public int discoveredSize() {
    return discovered.size();
  }

  /**
   * Replaces the sensors discovery chose; the on-demand ones stay. Publishes a
   * {@link SensorsChangedEvent} only if a sensor was added, removed or changed, so periodic rescans
   * that find nothing new cost no subscription or UI work. A sensor whose onboarding attributes alone
   * changed (see {@link SensorDefinition}) is stored as found, but does not count as changed.
   */
  public synchronized Diff replaceAll(Collection<SensorDefinition> newSensors, String trigger) {
    Map<String, SensorDefinition> next = new LinkedHashMap<>();
    newSensors.forEach(s -> next.put(s.nodeId(), s));
    discovered = Collections.unmodifiableMap(next);
    return publish(trigger);
  }

  /**
   * Monitors these variables for {@code owner} until it releases them. Variables discovery already
   * chose, or another owner already asked for, are only recorded for this owner.
   *
   * @return what changed in the set of sensors
   */
  public synchronized Diff acquire(String owner, Collection<SensorDefinition> variables) {
    for (SensorDefinition variable : variables) {
      onDemand.computeIfAbsent(variable.nodeId(), id -> new OnDemand(variable, new HashSet<>())).owners().add(owner);
    }
    return publish(ON_DEMAND_TRIGGER);
  }

  /** Gives up {@code owner}'s claim on these variables; those nobody else needs stop being monitored. */
  public synchronized Diff release(String owner, Collection<String> nodeIds) {
    for (String nodeId : nodeIds) {
      OnDemand entry = onDemand.get(nodeId);
      if (entry != null && entry.owners().remove(owner) && entry.owners().isEmpty()) {
        onDemand.remove(nodeId);
      }
    }
    return publish(ON_DEMAND_TRIGGER);
  }

  /** Gives up every claim of {@code owner}. */
  public synchronized Diff releaseAll(String owner) {
    onDemand.values().removeIf(entry -> entry.owners().remove(owner) && entry.owners().isEmpty());
    return publish(ON_DEMAND_TRIGGER);
  }

  /** The variables {@code owner} has asked for. */
  public synchronized Set<String> acquiredBy(String owner) {
    Set<String> ids = new HashSet<>();
    onDemand.forEach((id, entry) -> {
      if (entry.owners().contains(owner)) {
        ids.add(id);
      }
    });
    return ids;
  }

  /** Builds the combined view, compares it with the current one and publishes the difference. */
  private Diff publish(String trigger) {
    Map<String, SensorDefinition> next = new LinkedHashMap<>(discovered);
    onDemand.forEach((id, entry) -> next.putIfAbsent(id, entry.sensor()));

    List<String> added = new ArrayList<>();
    List<String> removed = new ArrayList<>();
    List<String> changed = new ArrayList<>();
    Map<String, SensorDefinition> current = sensors;
    next.forEach((id, definition) -> {
      SensorDefinition known = current.get(id);
      if (known == null) {
        added.add(id);
      } else if (known.differsInUse(definition)) {
        changed.add(id);
      }
    });
    current.keySet().stream().filter(k -> !next.containsKey(k)).forEach(removed::add);

    Diff diff = new Diff(added, removed, changed);
    sensors = Collections.unmodifiableMap(next);
    if (!diff.isEmpty()) {
      events.publishEvent(new SensorsChangedEvent(this, List.copyOf(next.values()), added, removed, changed, trigger));
    }
    return diff;
  }
}
