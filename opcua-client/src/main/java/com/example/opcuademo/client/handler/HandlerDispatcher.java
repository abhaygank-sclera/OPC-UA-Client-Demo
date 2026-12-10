package com.example.opcuademo.client.handler;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.DeviceService.DeviceRef;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.discovery.SensorsChangedEvent;
import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorReadingEvent;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Attaches the handlers to their sensors and passes each new reading to the handlers of its sensor.
 *
 * <p>The routes (sensor → handlers) are worked out again whenever discovery changes the sensors, on
 * a thread of their own, together with the device of each sensor, which is refreshed every 30 s
 * because the device grouping improves once the server's type trees have been read. Passing a
 * reading on is a map lookup and a non-blocking {@link SensorHandler#offer}, so the thread that
 * processes the subscription's notifications is never held up by a handler.
 */
@Component
public class HandlerDispatcher implements SmartLifecycle {

  /** Before the subscription starts and after it stops, so no reading is missed and the last ones are flushed. */
  public static final int PHASE = SensorSubscriptionService.PHASE - 10;

  private static final Logger log = LoggerFactory.getLogger(HandlerDispatcher.class);
  private static final long DEVICE_REFRESH_S = 30;

  /** The sensor and the handlers that want its readings. */
  private record Route(SensorDefinition sensor, List<SensorHandler> handlers) {}

  private final SensorRegistry registry;
  private final ReadingStore store;
  private final DeviceService devices;
  private final OpcUaConnectionManager connection;
  private final List<SensorHandler> handlers;
  private final ScheduledExecutorService worker =
      Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "opcua-handlers");
        t.setDaemon(true);
        return t;
      });

  private volatile Map<String, Route> routes = Map.of();
  private volatile Map<String, Integer> matched = Map.of();
  private volatile Map<String, DeviceRef> deviceOf = Map.of();
  private volatile boolean running;

  public HandlerDispatcher(
      OpcUaClientProperties props,
      SensorRegistry registry,
      ReadingStore store,
      DeviceService devices,
      OpcUaConnectionManager connection,
      ObjectMapper json,
      OpcUaMetrics metrics,
      ObjectProvider<SensorHandler> beans) {
    this.registry = registry;
    this.store = store;
    this.devices = devices;
    this.connection = connection;
    List<SensorHandler> all = new ArrayList<>();
    for (OpcUaClientProperties.Handler config : props.handlers()) {
      String name = config.name();
      HttpForwardHandler handler = new HttpForwardHandler(config, props.applicationName(), json, () -> snapshot(name));
      all.add(handler);
      log.info("Handler {}: {}", name, handler.describe());
    }
    beans.orderedStream().forEach(bean -> {
      all.add(bean);
      log.info("Handler {}: {}", bean.name(), bean.getClass().getName());
    });
    this.handlers = List.copyOf(all);
    if (handlers.isEmpty()) {
      log.info("Handlers: none configured (opcua.handlers)");
    }
    for (SensorHandler handler : handlers) {
      String tag = handler.name();
      metrics.gauge("opcua.handler.sent", "Readings a handler has delivered", "handler", tag, () -> handler.status().sent());
      metrics.gauge("opcua.handler.dropped", "Readings a handler dropped because its buffer was full", "handler", tag,
          () -> handler.status().dropped());
      metrics.gauge("opcua.handler.buffered", "Readings waiting in a handler's buffer", "handler", tag,
          () -> handler.status().buffered());
    }
  }

  // region lifecycle

  @Override
  public void start() {
    running = true;
    if (handlers.isEmpty()) {
      return;
    }
    handlers.forEach(SensorHandler::start);
    submit(this::rebuild);
    worker.scheduleWithFixedDelay(this::refreshDevices, DEVICE_REFRESH_S, DEVICE_REFRESH_S, TimeUnit.SECONDS);
  }

  @Override
  public void stop() {
    running = false;
    worker.shutdownNow();
    handlers.forEach(handler -> {
      try {
        handler.stop();
      } catch (RuntimeException e) {
        log.warn("Handler {} did not stop cleanly: {}", handler.name(), e.toString());
      }
    });
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  @Override
  public int getPhase() {
    return PHASE;
  }

  // endregion

  // region events

  /** Runs on the data thread: a lookup and a non-blocking offer per handler. */
  @EventListener
  public void onReading(SensorReadingEvent event) {
    SensorReading reading = event.getReading();
    Route route = routes.get(reading.nodeId());
    if (route == null) {
      return;
    }
    ForwardedReading forwarded = ForwardedReading.of(
        connection.getTarget().endpointUrl(), reading, route.sensor(), deviceOf.get(reading.nodeId()));
    for (SensorHandler handler : route.handlers()) {
      try {
        handler.offer(forwarded);
      } catch (RuntimeException e) {
        log.debug("Handler {} refused a reading: {}", handler.name(), e.toString());
      }
    }
  }

  @EventListener
  public void onSensorsChanged(SensorsChangedEvent event) {
    if (!handlers.isEmpty()) {
      submit(this::rebuild);
    }
  }

  // endregion

  /** Counters and state of every handler. */
  public List<HandlerStatus> status() {
    Map<String, Integer> counts = matched;
    return handlers.stream()
        .map(h -> h.status().withMatchedSensors(counts.getOrDefault(h.name(), 0)))
        .toList();
  }

  /**
   * Works out the routes again. A sensor attached for the first time also gets its current value
   * passed on: its first notification may have arrived before its route existed. The devices are
   * refreshed afterwards, because that may wait for the server's ObjectTypeTree.
   */
  private void rebuild() {
    Map<String, Route> previous = routes;
    Map<String, Route> next = new HashMap<>();
    Map<String, Integer> counts = new LinkedHashMap<>();
    handlers.forEach(h -> counts.put(h.name(), 0));
    for (SensorDefinition sensor : registry.all()) {
      List<SensorHandler> wanting = new ArrayList<>(1);
      for (SensorHandler handler : handlers) {
        try {
          if (handler.matches(sensor)) {
            wanting.add(handler);
            counts.merge(handler.name(), 1, Integer::sum);
          }
        } catch (RuntimeException e) {
          log.debug("Handler {} failed to match {}: {}", handler.name(), sensor.nodeId(), e.toString());
        }
      }
      if (!wanting.isEmpty()) {
        next.put(sensor.nodeId(), new Route(sensor, List.copyOf(wanting)));
      }
    }
    routes = Map.copyOf(next);
    matched = Map.copyOf(counts);
    log.info("Handlers attached to sensors: {}", counts);

    String server = connection.getTarget().endpointUrl();
    for (Route route : next.values()) {
      if (previous.containsKey(route.sensor().nodeId())) {
        continue;
      }
      store.latest(route.sensor().nodeId()).ifPresent(reading -> {
        ForwardedReading forwarded =
            ForwardedReading.of(server, reading, route.sensor(), deviceOf.get(reading.nodeId()));
        route.handlers().forEach(h -> h.offer(forwarded));
      });
    }
    refreshDevices();
  }

  private void refreshDevices() {
    try {
      deviceOf = Map.copyOf(devices.devicesByVariable());
    } catch (RuntimeException e) {
      log.debug("Devices of the sensors not refreshed: {}", e.toString());
    }
  }

  /** The latest reading of every sensor the handler matches. */
  private List<ForwardedReading> snapshot(String handlerName) {
    String server = connection.getTarget().endpointUrl();
    Map<String, DeviceRef> deviceMap = deviceOf;
    List<ForwardedReading> latest = new ArrayList<>();
    for (Route route : routes.values()) {
      if (route.handlers().stream().noneMatch(h -> h.name().equals(handlerName))) {
        continue;
      }
      Optional<SensorReading> reading = store.latest(route.sensor().nodeId());
      reading.ifPresent(r -> latest.add(ForwardedReading.of(server, r, route.sensor(), deviceMap.get(r.nodeId()))));
    }
    return latest;
  }

  private void submit(Runnable task) {
    try {
      worker.execute(() -> {
        try {
          task.run();
        } catch (RuntimeException e) {
          log.warn("Handler routes not updated: {}", e.toString());
        }
      });
    } catch (RejectedExecutionException ignored) {
      // stopping
    }
  }
}
