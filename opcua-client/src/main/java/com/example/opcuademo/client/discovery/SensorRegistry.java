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
import java.util.function.UnaryOperator;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * The current set of monitored variables ("sensors"), keyed by expanded NodeId: those discovery chose,
 * replaced atomically by each run, plus those monitored <em>on demand</em> while an owner needs them:
 * a Devices page showing their device, or a VDMS configuration, whose active points are the variables
 * onboarded in VDMS. Readers never see a partially updated set.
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
  /** The claimed NodeIds at the last publish. Guarded by {@code this}. */
  private Set<String> publishedClaims = Set.of();

  public SensorRegistry(ApplicationEventPublisher events, OpcUaMetrics metrics) {
    this.events = events;
    metrics.gauge("opcua.sensors.discovered", "Sensors found by discovery", () -> discovered.size());
    metrics.gauge("opcua.sensors.on-demand", "Variables claimed on demand (Devices pages, VDMS points) that discovery did not choose",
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

  /**
   * Replaces the definitions of the variables monitored on demand with {@code update}'s, keeping who
   * asked for them; publishes only if one changed.
   */
  public synchronized Diff updateOnDemand(UnaryOperator<SensorDefinition> update) {
    boolean updated = false;
    for (Map.Entry<String, OnDemand> entry : onDemand.entrySet()) {
      SensorDefinition known = entry.getValue().sensor();
      SensorDefinition next = update.apply(known);
      if (!next.equals(known)) {
        entry.setValue(new OnDemand(next, entry.getValue().owners()));
        updated = true;
      }
    }
    return updated ? publish(ON_DEMAND_TRIGGER) : new Diff(List.of(), List.of(), List.of());
  }

  /**
   * The sensors some owner asked for, in the order they were first asked for; a variable discovery
   * also chose has discovery's definition. What {@code opcua.subscription.monitor: claimed} monitors.
   */
  public synchronized List<SensorDefinition> claimed() {
    Map<String, SensorDefinition> view = sensors;
    List<SensorDefinition> list = new ArrayList<>(onDemand.size());
    for (String id : onDemand.keySet()) {
      SensorDefinition s = view.get(id);
      if (s != null) {
        list.add(s);
      }
    }
    return list;
  }

  /** Whether some owner asked for this variable. */
  public synchronized boolean isClaimed(String nodeId) {
    return onDemand.containsKey(nodeId);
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
    // Claiming (or releasing) a variable discovery also chose leaves the view as it was, but with
    // opcua.subscription.monitor=claimed it is what adds (or deletes) its MonitoredItem.
    boolean claimsChanged = !publishedClaims.equals(onDemand.keySet());
    publishedClaims = Set.copyOf(onDemand.keySet());
    if (!diff.isEmpty() || claimsChanged) {
      events.publishEvent(new SensorsChangedEvent(this, List.copyOf(next.values()), added, removed, changed, trigger));
    }
    return diff;
  }
}
