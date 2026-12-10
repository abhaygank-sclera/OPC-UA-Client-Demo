package com.example.opcuademo.client.health;

import com.example.opcuademo.client.model.Quality;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Micrometer meters of the OPC UA client (see {@code /actuator/metrics}):
 *
 * <ul>
 *   <li>{@code opcua.notifications.received} - data change notifications (one per value)
 *   <li>{@code opcua.readings{quality=GOOD|UNCERTAIN|BAD}} - readings by quality
 *   <li>{@code opcua.reconnects} - session re-activations after a connection loss
 *   <li>{@code opcua.sensors.discovered} - sensors currently known (gauge)
 *   <li>{@code opcua.monitored.items} - monitored items created on the server (gauge)
 *   <li>{@code opcua.connected} - 1 while a session is active (gauge)
 * </ul>
 */
@Component
public class OpcUaMetrics {

  private final MeterRegistry registry;
  private final Counter notifications;
  private final Counter reconnects;
  private final Map<Quality, Counter> readingsByQuality = new EnumMap<>(Quality.class);

  public OpcUaMetrics(MeterRegistry registry) {
    this.registry = registry;
    this.notifications =
        Counter.builder("opcua.notifications.received")
            .description("Data change notifications received from the OPC UA server")
            .register(registry);
    this.reconnects =
        Counter.builder("opcua.reconnects")
            .description("Session re-activations after a lost connection")
            .register(registry);
    for (Quality quality : Quality.values()) {
      readingsByQuality.put(
          quality,
          Counter.builder("opcua.readings")
              .description("Sensor readings by quality")
              .tag("quality", quality.name())
              .register(registry));
    }
  }

  public void readingReceived(Quality quality) {
    notifications.increment();
    readingsByQuality.get(quality).increment();
  }

  public void reconnected() {
    reconnects.increment();
  }

  public double notificationCount() {
    return notifications.count();
  }

  /** Registers a gauge whose value is read from {@code supplier} on every scrape. */
  public void gauge(String name, String description, Supplier<Number> supplier) {
    Gauge.builder(name, supplier).description(description).register(registry);
  }

  /** A gauge with one tag, e.g. one per handler. */
  public void gauge(String name, String description, String tagKey, String tagValue, Supplier<Number> supplier) {
    Gauge.builder(name, supplier).description(description).tag(tagKey, tagValue).register(registry);
  }
}
