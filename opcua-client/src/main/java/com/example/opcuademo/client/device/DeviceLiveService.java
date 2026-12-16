package com.example.opcuademo.client.device;

import com.example.opcuademo.client.connection.ConnectionInfoChangedEvent;
import com.example.opcuademo.client.connection.ConnectionStateChangedEvent;
import com.example.opcuademo.client.connection.ConnectionTargetChangedEvent;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.OnDemandSensors;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.discovery.SensorsChangedEvent;
import com.example.opcuademo.client.handler.HandlerDispatcher;
import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Live values for the Devices page, one stream per open page.
 *
 * <p>A page opens {@code GET /api/devices/live} and gets a session: a {@link DeviceLiveSession},
 * registered with the {@link HandlerDispatcher} as a per-sensor handler. The page then says which
 * devices it shows ({@code PUT /api/devices/live/{session}}); the session's handler matches exactly
 * those devices' data variables, so the stream carries their readings and nothing else. The page
 * claims those variables ({@link SensorRegistry#acquire}) for as long as it shows their device: those
 * discovery did not choose are monitored on demand, and with {@code opcua.subscription.monitor:
 * claimed} the others too, so every tile updates from the subscription instead of being polled.
 * Closing the page (or the stream breaking) ends the session and releases them.
 */
@Service
public class DeviceLiveService implements SmartLifecycle {

  /** Open Devices pages at most; each one may hold MonitoredItems on the server. */
  public static final int MAX_SESSIONS = 20;
  /** Data variables one page may watch at most. */
  public static final int MAX_VARIABLES = 2000;

  private static final Logger log = LoggerFactory.getLogger(DeviceLiveService.class);
  private static final int QUEUE_CAPACITY = 20_000;
  private static final String ON_DEMAND_REASON = "Not chosen by discovery; monitored while its device is open on the Devices page";

  /** What a watch request did. */
  public record WatchResult(
      String session,
      List<String> devices,
      List<String> unknownDevices,
      int variables,
      int monitoredOnDemand,
      Map<String, String> notMonitored) {}

  private final DeviceService devices;
  private final OnDemandSensors onDemand;
  private final SensorRegistry registry;
  private final HandlerDispatcher dispatcher;
  private final OpcUaConnectionManager connection;
  private final SensorSubscriptionService subscription;
  private final Map<String, DeviceLiveSession> sessions = new ConcurrentHashMap<>();
  private final ThreadPoolExecutor sender =
      new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(QUEUE_CAPACITY), r -> {
        Thread t = new Thread(r, "devices-live");
        t.setDaemon(true);
        return t;
      });
  private volatile boolean running;

  public DeviceLiveService(
      DeviceService devices,
      OnDemandSensors onDemand,
      SensorRegistry registry,
      HandlerDispatcher dispatcher,
      OpcUaConnectionManager connection,
      SensorSubscriptionService subscription) {
    this.devices = devices;
    this.onDemand = onDemand;
    this.registry = registry;
    this.dispatcher = dispatcher;
    this.connection = connection;
    this.subscription = subscription;
  }

  // region sessions

  /**
   * Opens a stream: event {@code hello} with the session id, then {@code reading} (a reading of a
   * watched variable), {@code connection}, {@code sensors} (discovery changed the sensors: reload the
   * devices) and {@code keepalive} every 15 s.
   *
   * @throws LiveSessionLimitException if {@link #MAX_SESSIONS} are open
   */
  public SseEmitter open() {
    if (sessions.size() >= MAX_SESSIONS) {
      throw new LiveSessionLimitException(MAX_SESSIONS);
    }
    String id = UUID.randomUUID().toString().substring(0, 8);
    SseEmitter emitter = new SseEmitter(0L); // no timeout; a closed page is noticed by the next send
    DeviceLiveSession session = new DeviceLiveSession(id, emitter, this::send);
    sessions.put(id, session);
    emitter.onCompletion(() -> close(session, "closed"));
    emitter.onTimeout(() -> close(session, "timed out"));
    emitter.onError(e -> close(session, "broken: " + e.getMessage()));
    dispatcher.register(session);
    send(session, "hello", Map.of("session", id, "connection", connection.snapshot(subscription.info())));
    log.debug("Devices page stream {} opened ({} open)", id, sessions.size());
    return emitter;
  }

  /**
   * Sets which devices a page shows. Their data variables become the session's sensors; those
   * discovery did not choose are monitored on demand for this session, and those it no longer
   * shows are released.
   *
   * @throws LiveSessionNotFoundException if the session is not open
   */
  public WatchResult watch(String sessionId, Collection<String> deviceIds) {
    DeviceLiveSession session = sessions.get(sessionId);
    if (session == null) {
      throw new LiveSessionNotFoundException(sessionId);
    }
    List<String> known = new ArrayList<>();
    List<String> unknown = new ArrayList<>();
    Map<String, NodeSummary> variables = new LinkedHashMap<>();
    List<String> overLimit = new ArrayList<>();
    for (String deviceId : new LinkedHashSet<>(deviceIds)) {
      try {
        for (NodeSummary variable : devices.dataVariables(deviceId)) {
          if (variables.containsKey(variable.nodeId())) {
            continue;
          }
          if (variables.size() < MAX_VARIABLES) {
            variables.put(variable.nodeId(), variable);
          } else {
            overLimit.add(variable.nodeId());
          }
        }
        known.add(deviceId);
      } catch (DeviceNotFoundException e) {
        unknown.add(deviceId);
      }
    }

    Map<String, String> notMonitored = new LinkedHashMap<>();
    overLimit.forEach(id -> notMonitored.put(id, "more than " + MAX_VARIABLES + " values on one page"));
    // Every variable the page shows is claimed, also those discovery chose: with
    // opcua.subscription.monitor=claimed only claimed variables are monitored.
    OnDemandSensors.Definitions found = onDemand.definitions(variables.keySet(), ON_DEMAND_REASON, false);
    notMonitored.putAll(found.notMonitored());
    List<SensorDefinition> wanted = found.sensors();
    int newlyMonitored = (int) wanted.stream().filter(s -> s.detectionRule() == DetectionRule.ON_DEMAND).count();
    synchronized (session) {
      // The route first, so the first notification of a new MonitoredItem already reaches the page.
      session.watch(variables.keySet());
      Set<String> before = registry.acquiredBy(sessionId);
      registry.acquire(sessionId, wanted);
      Set<String> keep = new HashSet<>();
      wanted.forEach(s -> keep.add(s.nodeId()));
      before.removeAll(keep);
      registry.release(sessionId, before);
    }
    dispatcher.refresh();
    log.debug("Devices page stream {}: {} devices, {} variables, {} monitored on demand, {} not monitorable",
        sessionId, known.size(), variables.size(), newlyMonitored, notMonitored.size());
    return new WatchResult(sessionId, known, unknown, variables.size(), newlyMonitored, notMonitored);
  }

  private void close(DeviceLiveSession session, String why) {
    if (sessions.remove(session.id()) == null) {
      return;
    }
    dispatcher.unregister(session);
    registry.releaseAll(session.id());
    log.debug("Devices page stream {} {} ({} open)", session.id(), why, sessions.size());
  }

  /** Open sessions, for tests and the log. */
  public int sessionCount() {
    return sessions.size();
  }

  // endregion

  // region events for every page

  @EventListener
  public void onConnectionState(ConnectionStateChangedEvent event) {
    broadcastConnection();
  }

  @EventListener
  public void onConnectionInfoChanged(ConnectionInfoChangedEvent event) {
    broadcastConnection();
  }

  /** Another server: what the pages watched belongs to the old one. */
  @EventListener
  public void onTargetChanged(ConnectionTargetChangedEvent event) {
    if (event.isServerChanged()) {
      for (DeviceLiveSession session : sessions.values()) {
        synchronized (session) {
          session.watch(Set.of());
          registry.releaseAll(session.id());
        }
      }
      dispatcher.refresh();
    }
    broadcastConnection();
  }

  /** Discovery changed the sensors: the pages reload their devices (not for on-demand changes they caused). */
  @EventListener
  public void onSensorsChanged(SensorsChangedEvent event) {
    if (!SensorRegistry.ON_DEMAND_TRIGGER.equals(event.getTrigger())) {
      broadcast("sensors", Map.of("trigger", event.getTrigger(), "count", event.getSensors().size()));
    }
  }

  @Scheduled(fixedRate = 15_000, initialDelay = 15_000)
  public void keepAlive() {
    broadcast("keepalive", Map.of("time", Instant.now(), "state", connection.getState()));
  }

  private void broadcastConnection() {
    if (!sessions.isEmpty()) {
      Object info = connection.snapshot(subscription.info());
      broadcast("connection", info);
    }
  }

  private void broadcast(String name, Object data) {
    sessions.values().forEach(session -> send(session, name, data));
  }

  // endregion

  /** Queues an event for a session; never blocks. Returns false when the queue is full. */
  boolean send(DeviceLiveSession session, String name, Object data) {
    if (!running && !"hello".equals(name)) {
      return false;
    }
    try {
      sender.execute(() -> {
        try {
          session.emitter().send(SseEmitter.event().name(name).data(data));
        } catch (IOException | IllegalStateException e) {
          close(session, "gone: " + e.getMessage());
        }
      });
      return true;
    } catch (RejectedExecutionException e) {
      return false;
    }
  }

  // region lifecycle

  @Override
  public void start() {
    running = true;
  }

  @Override
  public void stop() {
    running = false;
    for (DeviceLiveSession session : List.copyOf(sessions.values())) {
      try {
        session.emitter().complete();
      } catch (RuntimeException ignored) {
        // already closed
      }
      close(session, "client stopping");
    }
    sender.shutdownNow();
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  /** Stops early, like the other SSE streams, so open pages do not delay a graceful shutdown. */
  @Override
  public int getPhase() {
    return Integer.MAX_VALUE - 1;
  }

  // endregion
}
