package com.example.opcuademo.client.web;

import com.example.opcuademo.client.activity.ActivityLogAppender;
import com.example.opcuademo.client.activity.LogEntry;
import com.example.opcuademo.client.connection.ConnectionInfoChangedEvent;
import com.example.opcuademo.client.connection.ConnectionStateChangedEvent;
import com.example.opcuademo.client.connection.ConnectionTargetChangedEvent;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.discovery.SensorsChangedEvent;
import com.example.opcuademo.client.model.ConnectionInfo;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorReadingEvent;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Pushes readings and state changes to all browsers connected to {@code GET /api/stream}.
 *
 * <p>Events: {@code snapshot} (on connect: connection + latest readings), {@code reading}, {@code
 * connection}, {@code sensors} (discovery changed the sensor set), {@code log} (a client log line,
 * INFO and above) and {@code keepalive} (every 15
 * s, keeps proxies from closing idle streams). Sending happens on one dedicated thread with a
 * bounded queue, so slow browsers never hold up the OPC UA data thread.
 */
@Component
public class SseBroadcaster implements SmartLifecycle {

  private static final Logger log = LoggerFactory.getLogger(SseBroadcaster.class);
  private static final int QUEUE_CAPACITY = 10_000;

  private final OpcUaConnectionManager connection;
  private final SensorSubscriptionService subscription;
  private final SensorRegistry registry;
  private final ReadingStore store;
  private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
  private final AtomicLong dropped = new AtomicLong();
  private final Consumer<LogEntry> logListener = this::onLog;
  private final ThreadPoolExecutor sender =
      new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(QUEUE_CAPACITY), r -> {
        Thread t = new Thread(r, "sse-broadcast");
        t.setDaemon(true);
        return t;
      });
  private volatile boolean running;

  public SseBroadcaster(
      OpcUaConnectionManager connection, SensorSubscriptionService subscription, SensorRegistry registry, ReadingStore store) {
    this.connection = connection;
    this.subscription = subscription;
    this.registry = registry;
    this.store = store;
    sender.setRejectedExecutionHandler((task, executor) -> {
      if (dropped.incrementAndGet() % 1000 == 1) {
        log.warn("SSE queue full: {} events dropped so far", dropped.get());
      }
    });
  }

  /** Registers a new stream and sends it a snapshot of the current state. */
  public SseEmitter register() {
    SseEmitter emitter = new SseEmitter(0L); // no timeout
    emitters.add(emitter);
    emitter.onCompletion(() -> emitters.remove(emitter));
    emitter.onTimeout(() -> emitters.remove(emitter));
    emitter.onError(e -> emitters.remove(emitter));
    log.debug("SSE client connected ({} open)", emitters.size());
    execute(() -> send(emitter, "snapshot", Map.of(
        "connection", connectionInfo(),
        "readings", store.latestAll().values())));
    return emitter;
  }

  public int clientCount() {
    return emitters.size();
  }

  @EventListener
  public void onReading(SensorReadingEvent event) {
    broadcast("reading", event.getReading());
  }

  @EventListener
  public void onConnectionState(ConnectionStateChangedEvent event) {
    broadcast("connection", connectionInfo());
  }

  /** The Connect dialog switched the server: the pages show the new target before its session is up. */
  @EventListener
  public void onTargetChanged(ConnectionTargetChangedEvent event) {
    broadcast("connection", connectionInfo());
  }

  /** A connection attempt failed: new last error, retry time or rejected server certificate. */
  @EventListener
  public void onConnectionInfoChanged(ConnectionInfoChangedEvent event) {
    broadcast("connection", connectionInfo());
  }

  @EventListener
  public void onSensorsChanged(SensorsChangedEvent event) {
    broadcast("sensors", Map.of(
        "trigger", event.getTrigger(),
        "count", event.getSensors().size(),
        "added", event.getAdded(),
        "removed", event.getRemoved(),
        "changed", event.getChanged()));
  }

  private void onLog(LogEntry entry) {
    broadcast("log", entry);
  }

  @Scheduled(fixedRate = 15_000, initialDelay = 15_000)
  public void keepAlive() {
    broadcast("keepalive", Map.of(
        "time", Instant.now(),
        "state", connection.getState(),
        "stale", subscription.isStale(),
        "sensors", registry.size()));
  }

  private ConnectionInfo connectionInfo() {
    return connection.snapshot(subscription.info());
  }

  private void broadcast(String name, Object data) {
    if (emitters.isEmpty()) {
      return;
    }
    execute(() -> emitters.forEach(emitter -> send(emitter, name, data)));
  }

  private void execute(Runnable task) {
    try {
      sender.execute(task);
    } catch (RejectedExecutionException ignored) {
      // counted by the rejection handler, or shutting down
    }
  }

  private void send(SseEmitter emitter, String name, Object data) {
    try {
      emitter.send(SseEmitter.event().name(name).data(data));
    } catch (IOException | IllegalStateException e) {
      emitters.remove(emitter);
      log.debug("SSE client gone: {}", e.getMessage());
    }
  }

  // Stops first (highest phase), so open streams do not delay the web server's graceful shutdown.
  @Override
  public void start() {
    ActivityLogAppender.addListener(logListener);
    running = true;
  }

  @Override
  public void stop() {
    running = false;
    ActivityLogAppender.removeListener(logListener);
    emitters.forEach(emitter -> {
      try {
        emitter.complete();
      } catch (RuntimeException ignored) {
        // already closed
      }
    });
    emitters.clear();
    sender.shutdownNow();
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  @Override
  public int getPhase() {
    return Integer.MAX_VALUE;
  }
}
