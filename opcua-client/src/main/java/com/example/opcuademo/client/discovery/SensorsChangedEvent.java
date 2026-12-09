package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.model.SensorDefinition;
import java.util.List;
import org.springframework.context.ApplicationEvent;

/**
 * The set of known sensors changed: discovery found added, removed or changed sensors, or the cache
 * was loaded. Not published when a run finds exactly what is already known.
 */
public class SensorsChangedEvent extends ApplicationEvent {

  private final List<SensorDefinition> sensors;
  private final List<String> added;
  private final List<String> removed;
  private final List<String> changed;
  private final String trigger;

  public SensorsChangedEvent(
      Object source, List<SensorDefinition> sensors, List<String> added, List<String> removed, List<String> changed,
      String trigger) {
    super(source);
    this.sensors = List.copyOf(sensors);
    this.added = List.copyOf(added);
    this.removed = List.copyOf(removed);
    this.changed = List.copyOf(changed);
    this.trigger = trigger;
  }

  public List<SensorDefinition> getSensors() {
    return sensors;
  }

  public List<String> getAdded() {
    return added;
  }

  public List<String> getRemoved() {
    return removed;
  }

  /** NodeIds of sensors that were already known but whose definition (DataType, name, paths...) changed. */
  public List<String> getChanged() {
    return changed;
  }

  public String getTrigger() {
    return trigger;
  }
}
