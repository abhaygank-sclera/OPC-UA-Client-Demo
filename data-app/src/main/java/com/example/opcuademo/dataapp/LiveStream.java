package com.example.opcuademo.dataapp;

import com.example.opcuademo.dataapp.Model.SensorRow;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Server-sent events for the page: after each stored batch, the updated sensor rows ({@code
 * sensors}); every 15 s a comment line, so proxies keep the connection open.
 */
@Component
public class LiveStream implements DisposableBean {

  private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
  private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread t = new Thread(r, "sse-heartbeat");
    t.setDaemon(true);
    return t;
  });

  public LiveStream() {
    heartbeat.scheduleAtFixedRate(() -> emitters.forEach(e -> send(e, SseEmitter.event().comment("keep-alive"))),
        15, 15, TimeUnit.SECONDS);
  }

  public SseEmitter register() {
    SseEmitter emitter = new SseEmitter(0L);
    emitters.add(emitter);
    emitter.onCompletion(() -> emitters.remove(emitter));
    emitter.onTimeout(() -> emitters.remove(emitter));
    emitter.onError(e -> emitters.remove(emitter));
    send(emitter, SseEmitter.event().name("hello").data("{}"));
    return emitter;
  }

  public void sensorsUpdated(List<SensorRow> rows) {
    if (rows.isEmpty() || emitters.isEmpty()) {
      return;
    }
    emitters.forEach(e -> send(e, SseEmitter.event().name("sensors").data(rows)));
  }

  public int clients() {
    return emitters.size();
  }

  private void send(SseEmitter emitter, SseEmitter.SseEventBuilder event) {
    try {
      emitter.send(event);
    } catch (IOException | IllegalStateException e) {
      emitters.remove(emitter);
      emitter.completeWithError(e);
    }
  }

  @Override
  public void destroy() {
    heartbeat.shutdownNow();
    emitters.forEach(SseEmitter::complete);
  }
}
