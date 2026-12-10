package com.example.opcuademo.client.device;

import com.example.opcuademo.client.handler.ForwardedReading;
import com.example.opcuademo.client.handler.HandlerStatus;
import com.example.opcuademo.client.handler.SensorHandler;
import com.example.opcuademo.client.model.SensorDefinition;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * One open Devices page, as a per-sensor handler: it matches the data variables of the devices the
 * page shows, and passes their readings to the page's stream.
 */
final class DeviceLiveSession implements SensorHandler {

  /** Queues an event for the page; never blocks; false when the queue is full. */
  @FunctionalInterface
  interface Sender {
    boolean send(DeviceLiveSession session, String event, Object data);
  }

  private final String id;
  private final SseEmitter emitter;
  private final Sender sender;
  private volatile Set<String> watched = Set.of();
  private final AtomicLong sent = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private volatile Instant lastSentAt;

  DeviceLiveSession(String id, SseEmitter emitter, Sender sender) {
    this.id = id;
    this.emitter = emitter;
    this.sender = sender;
  }

  String id() {
    return id;
  }

  SseEmitter emitter() {
    return emitter;
  }

  /** The variables the page shows now. */
  void watch(Collection<String> nodeIds) {
    watched = Set.copyOf(nodeIds);
  }

  Set<String> watched() {
    return watched;
  }

  @Override
  public String name() {
    return "devices-page-" + id;
  }

  @Override
  public boolean matches(SensorDefinition sensor) {
    return watched.contains(sensor.nodeId());
  }

  @Override
  public void offer(ForwardedReading reading) {
    if (sender.send(this, "reading", reading)) {
      sent.incrementAndGet();
      lastSentAt = Instant.now();
    } else {
      dropped.incrementAndGet();
    }
  }

  @Override
  public HandlerStatus status() {
    return new HandlerStatus(name(), "devices-page", "GET /api/devices/live (session " + id + ")", List.of(), true, 0,
        sent.get(), sent.get(), dropped.get(), 0, 0, false, lastSentAt, null, null);
  }
}
