package com.example.opcuademo.client.handler;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.discovery.BrowsePathPattern;
import com.example.opcuademo.client.model.SensorDefinition;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forwards the readings of its sensors to another application: batches of JSON, POSTed to a URL.
 *
 * <p>Readings wait in a bounded queue; one sender thread takes up to {@code batch-size} of them, or
 * what arrived within {@code flush-interval-ms}, and POSTs them. A failed request (no answer, or not
 * 2xx) is retried with the same batch, after 1 s, 2 s, 4 s … up to {@code max-backoff-ms}, so the
 * order is kept; meanwhile new readings queue up, and when the queue is full the oldest are dropped
 * and counted. After a failure the first success is followed at once by the latest reading of every
 * matched sensor, sent ahead of the queue (so a full buffer cannot drop it): values that do not change
 * still reach an application that was restarted.
 */
public final class HttpForwardHandler implements SensorHandler {

  private static final Logger log = LoggerFactory.getLogger(HttpForwardHandler.class);
  private static final long FIRST_BACKOFF_MS = 1000;
  private static final long FINAL_FLUSH_MS = 2000;
  /** Waits are cut into slices this long, so stop() is noticed quickly. */
  private static final long SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(200);

  /** The body of one request. */
  record Batch(String handler, String source, Instant sentAt, List<ForwardedReading> readings) {}

  private final OpcUaClientProperties.Handler config;
  private final OpcUaClientProperties.Forward forward;
  private final List<BrowsePathPattern> paths;
  private final Set<String> nodeIds;
  private final String source;
  private final ObjectMapper json;
  private final Supplier<List<ForwardedReading>> snapshot;
  private final HttpClient http;
  private final URI uri;
  private final BlockingQueue<ForwardedReading> queue;

  private final AtomicLong sent = new AtomicLong();
  private final AtomicLong batches = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong failedAttempts = new AtomicLong();
  private volatile boolean failing;
  private volatile Instant lastSuccessAt;
  private volatile Instant lastFailureAt;
  private volatile String lastError;

  private volatile boolean running;
  private Thread sender;

  /**
   * @param source sent with every batch, e.g. the client's application name
   * @param snapshot the latest reading of every sensor this handler matches
   */
  public HttpForwardHandler(
      OpcUaClientProperties.Handler config, String source, ObjectMapper json, Supplier<List<ForwardedReading>> snapshot) {
    this.config = config;
    this.forward = config.forward();
    this.paths = BrowsePathPattern.compileAll(config.paths());
    this.nodeIds = Set.copyOf(config.nodeIds());
    this.source = source;
    this.json = json;
    this.snapshot = snapshot;
    this.uri = URI.create(forward.url());
    this.queue = new ArrayBlockingQueue<>(forward.bufferCapacity());
    this.http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(forward.timeoutMs()))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
  }

  @Override
  public String name() {
    return config.name();
  }

  @Override
  public boolean matches(SensorDefinition sensor) {
    if (!config.enabled()) {
      return false;
    }
    if (nodeIds.contains(sensor.nodeId())) {
      return true;
    }
    for (String path : sensor.paths()) {
      for (BrowsePathPattern pattern : paths) {
        if (pattern.matches(path)) {
          return true;
        }
      }
    }
    return false;
  }

  @Override
  public void offer(ForwardedReading reading) {
    if (!running) {
      return;
    }
    enqueue(reading);
  }

  private void enqueue(ForwardedReading reading) {
    while (!queue.offer(reading)) {
      if (queue.poll() != null) {
        long count = dropped.incrementAndGet();
        if (count % 1000 == 1) {
          log.warn("Handler {}: buffer full ({} readings), the oldest are dropped ({} so far)",
              name(), forward.bufferCapacity(), count);
        }
      }
    }
  }

  @Override
  public synchronized void start() {
    if (running || !config.enabled()) {
      return;
    }
    running = true;
    sender = new Thread(this::run, "handler-" + name());
    sender.setDaemon(true);
    sender.start();
  }

  @Override
  public void stop() {
    Thread thread;
    synchronized (this) {
      if (!running) {
        return;
      }
      running = false;
      thread = sender;
    }
    try {
      thread.join(1000 + FINAL_FLUSH_MS + forward.timeoutMs());
      if (thread.isAlive()) {
        thread.interrupt();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      thread.interrupt();
    }
  }

  @Override
  public HandlerStatus status() {
    return new HandlerStatus(name(), "http", target(), List.copyOf(forward.headers().keySet()), config.enabled(), 0,
        sent.get(), batches.get(), dropped.get(), queue.size(), failedAttempts.get(), failing, lastSuccessAt,
        lastFailureAt, lastError);
  }

  /** The URL without user info and query, which may carry credentials. */
  private String target() {
    return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort())
        + (uri.getPath() == null ? "" : uri.getPath());
  }

  // region sender thread

  private void run() {
    List<ForwardedReading> batch = new ArrayList<>(forward.batchSize());
    long backoffMs = 0;
    try {
      while (running) {
        if (batch.isEmpty()) {
          fill(batch);
          if (batch.isEmpty()) {
            continue;
          }
        }
        if (send(batch)) {
          batch.clear();
          backoffMs = 0;
          if (failing) {
            failing = false;
            sendSnapshot();
          }
        } else {
          failing = true;
          backoffMs = backoffMs == 0 ? FIRST_BACKOFF_MS : Math.min(backoffMs * 2, forward.maxBackoffMs());
          sleepWhileRunning(backoffMs);
        }
      }
      flushRemaining(batch);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException e) {
      log.error("Handler {} stopped: {}", name(), e.toString(), e);
    }
  }

  /**
   * Sends the latest reading of every matched sensor, in batches, before the queue goes on. If that fails
   * the handler is failing again, and the next success sends the snapshot once more.
   */
  private void sendSnapshot() {
    List<ForwardedReading> latest = snapshot.get();
    log.info("Handler {}: {} reachable again; sending the latest value of its {} sensors", name(), target(), latest.size());
    for (int from = 0; from < latest.size() && running; from += forward.batchSize()) {
      if (!send(latest.subList(from, Math.min(latest.size(), from + forward.batchSize())))) {
        failing = true;
        return;
      }
    }
  }

  /** Waits up to the flush interval for the first reading, then fills the batch until it is full or the interval is over. */
  private void fill(List<ForwardedReading> batch) throws InterruptedException {
    long interval = TimeUnit.MILLISECONDS.toNanos(forward.flushIntervalMs());
    ForwardedReading first = pollWhileRunning(interval);
    if (first == null) {
      return;
    }
    batch.add(first);
    long deadline = System.nanoTime() + interval;
    while (batch.size() < forward.batchSize()) {
      queue.drainTo(batch, forward.batchSize() - batch.size());
      long waitNanos = deadline - System.nanoTime();
      if (batch.size() >= forward.batchSize() || waitNanos <= 0) {
        return;
      }
      ForwardedReading next = pollWhileRunning(waitNanos);
      if (next == null) {
        return;
      }
      batch.add(next);
    }
  }

  /** The next reading, or null after {@code nanos} or once the handler is stopping. */
  private ForwardedReading pollWhileRunning(long nanos) throws InterruptedException {
    long deadline = System.nanoTime() + nanos;
    while (running) {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        return null;
      }
      ForwardedReading next = queue.poll(Math.min(left, SLICE_NANOS), TimeUnit.NANOSECONDS);
      if (next != null) {
        return next;
      }
    }
    return null;
  }

  /** On stop: one attempt to send what is left, for at most {@link #FINAL_FLUSH_MS}. */
  private void flushRemaining(List<ForwardedReading> batch) {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FINAL_FLUSH_MS);
    while (System.nanoTime() < deadline) {
      queue.drainTo(batch, forward.batchSize() - batch.size());
      if (batch.isEmpty() || !send(batch)) {
        break;
      }
      batch.clear();
    }
    int left = batch.size() + queue.size();
    if (left > 0) {
      log.info("Handler {}: {} readings not sent at shutdown", name(), left);
    }
  }

  private void sleepWhileRunning(long millis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    while (running) {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        return;
      }
      TimeUnit.NANOSECONDS.sleep(Math.min(left, SLICE_NANOS));
    }
  }

  /** One POST; true on a 2xx answer. */
  boolean send(List<ForwardedReading> batch) {
    byte[] body;
    try {
      body = json.writeValueAsBytes(new Batch(name(), source, Instant.now(), batch));
    } catch (JsonProcessingException e) {
      // a value Jackson cannot write: drop it rather than block the handler for ever
      log.warn("Handler {}: {} readings could not be written as JSON and are dropped: {}", name(), batch.size(),
          e.getOriginalMessage());
      dropped.addAndGet(batch.size());
      return true;
    }
    HttpRequest.Builder request = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofMillis(forward.timeoutMs()))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    forward.headers().forEach(request::header);
    try {
      HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() / 100 == 2) {
        sent.addAndGet(batch.size());
        batches.incrementAndGet();
        lastSuccessAt = Instant.now();
        return true;
      }
      failed("HTTP " + response.statusCode() + abbreviate(response.body()));
    } catch (IOException e) {
      failed(e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      failed("interrupted");
    } catch (IllegalArgumentException e) {
      failed(e.toString()); // e.g. a header name the JDK refuses
    }
    return false;
  }

  private void failed(String error) {
    failedAttempts.incrementAndGet();
    lastFailureAt = Instant.now();
    if (!failing || !error.equals(lastError)) {
      log.warn("Handler {}: sending to {} failed ({}); retrying with back-off, {} readings buffered", name(), target(),
          error, queue.size());
    }
    lastError = error;
  }

  private static String abbreviate(String body) {
    if (body == null || body.isBlank()) {
      return "";
    }
    String text = body.strip().replaceAll("\\s+", " ");
    return ": " + (text.length() > 200 ? text.substring(0, 200) + "…" : text);
  }

  // endregion

  /** Settings as logged at startup; header values are masked. */
  Map<String, Object> describe() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("url", target());
    map.put("paths", config.paths());
    map.put("nodeIds", config.nodeIds());
    map.put("headers", forward.headers().keySet());
    map.put("enabled", config.enabled());
    return map;
  }
}
