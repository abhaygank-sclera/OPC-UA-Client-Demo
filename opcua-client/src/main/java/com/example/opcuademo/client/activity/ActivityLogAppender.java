package com.example.opcuademo.client.activity;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import com.example.opcuademo.client.subscription.RingBuffer;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Logback appender that keeps the newest {@value #CAPACITY} log lines of the client in memory and
 * hands each new line to the registered listeners (the SSE broadcaster). Declared in {@code
 * logback-spring.xml}; serves {@code GET /api/client-log}.
 *
 * <p>Logging happens on any thread, Milo's included, so this never blocks: one short synchronized
 * add, and listeners must only enqueue. Messages are the already masked log messages; nothing
 * else (MDC, arguments) is kept.
 */
public class ActivityLogAppender extends AppenderBase<ILoggingEvent> {

  public static final int CAPACITY = 500;

  private static final RingBuffer<LogEntry> BUFFER = new RingBuffer<>(CAPACITY);
  private static final AtomicLong SEQUENCE = new AtomicLong();
  private static final List<Consumer<LogEntry>> LISTENERS = new CopyOnWriteArrayList<>();
  // A listener that logs (e.g. "SSE queue full") must not feed itself.
  private static final ThreadLocal<Boolean> DISPATCHING = ThreadLocal.withInitial(() -> false);

  @Override
  protected void append(ILoggingEvent event) {
    LogEntry entry = new LogEntry(
        SEQUENCE.incrementAndGet(),
        Instant.ofEpochMilli(event.getTimeStamp()),
        event.getLevel().toString(),
        simpleName(event.getLoggerName()),
        event.getThreadName(),
        event.getFormattedMessage(),
        describe(event.getThrowableProxy()));
    BUFFER.add(entry);
    if (DISPATCHING.get()) {
      return;
    }
    DISPATCHING.set(true);
    try {
      for (Consumer<LogEntry> listener : LISTENERS) {
        listener.accept(entry);
      }
    } finally {
      DISPATCHING.set(false);
    }
  }

  /** The newest {@code limit} entries, oldest first. */
  public static List<LogEntry> latest(int limit) {
    return BUFFER.latest(limit).reversed();
  }

  public static void addListener(Consumer<LogEntry> listener) {
    LISTENERS.add(listener);
  }

  public static void removeListener(Consumer<LogEntry> listener) {
    LISTENERS.remove(listener);
  }

  private static String simpleName(String loggerName) {
    return loggerName.substring(loggerName.lastIndexOf('.') + 1);
  }

  private static String describe(IThrowableProxy throwable) {
    if (throwable == null) {
      return null;
    }
    String type = simpleName(throwable.getClassName());
    return throwable.getMessage() == null ? type : type + ": " + throwable.getMessage();
  }
}
