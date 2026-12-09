package com.example.opcuademo.client.subscription;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.discovery.SensorsChangedEvent;
import com.example.opcuademo.client.model.SensorReading;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Latest reading per sensor plus a bounded history ({@code opcua.subscription.history-size}). */
@Component
public class ReadingStore {

  private final int historySize;
  private final Map<String, SensorReading> latest = new ConcurrentHashMap<>();
  private final Map<String, RingBuffer<SensorReading>> history = new ConcurrentHashMap<>();

  public ReadingStore(OpcUaClientProperties props) {
    this.historySize = props.subscription().historySize();
  }

  public void add(SensorReading reading) {
    latest.put(reading.nodeId(), reading);
    history.computeIfAbsent(reading.nodeId(), k -> new RingBuffer<>(historySize)).add(reading);
  }

  public Optional<SensorReading> latest(String nodeId) {
    return Optional.ofNullable(latest.get(nodeId));
  }

  public Map<String, SensorReading> latestAll() {
    return Map.copyOf(latest);
  }

  /** Up to {@code limit} readings, newest first. */
  public List<SensorReading> history(String nodeId, int limit) {
    RingBuffer<SensorReading> buffer = history.get(nodeId);
    return buffer == null ? List.of() : buffer.latest(limit);
  }

  public int historySize() {
    return historySize;
  }

  /** Forgets sensors that discovery no longer reports. */
  @EventListener
  public void onSensorsChanged(SensorsChangedEvent event) {
    event.getRemoved().forEach(key -> {
      latest.remove(key);
      history.remove(key);
    });
  }
}
