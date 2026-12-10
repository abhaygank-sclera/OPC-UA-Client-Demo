package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.connection.OpcUaSessionActivatedEvent;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.VariableTypeTree;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * The server's ObjectType, VariableType and DataType trees, without waiting for them.
 *
 * <p>Milo builds a tree on the first {@code getXxxTypeTree()} call by browsing the server's whole
 * type hierarchy, one Browse per type, and every caller waits until it is done; it is then
 * cached. On a slow or overloaded server that takes minutes, and every web request that needed
 * the tree hung with it. Here the tree is built on a background thread, and a caller waits at
 * most {@link #WAIT}: without the tree it falls back (type names instead of subtypes, a Read of
 * BrowseNames instead of the tree) and gets the tree on a later call. A failed build is retried
 * after {@link #RETRY_AFTER}; a new session starts over, since the connection manager may have
 * dropped Milo's cached trees.
 */
@Component
public class TypeTrees {

  /** The longest a web request waits for a tree that is still being read. */
  public static final Duration WAIT = Duration.ofSeconds(3);

  static final Duration RETRY_AFTER = Duration.ofSeconds(30);

  private static final Logger log = LoggerFactory.getLogger(TypeTrees.class);

  private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "opcua-type-trees");
    t.setDaemon(true);
    return t;
  });
  private final Slot<OpcUaClient, ObjectTypeTree> objectTypes =
      new Slot<>("ObjectTypeTree", OpcUaClient::getObjectTypeTree, executor, RETRY_AFTER, System::nanoTime);
  private final Slot<OpcUaClient, DataTypeTree> dataTypes =
      new Slot<>("DataTypeTree", OpcUaClient::getDataTypeTree, executor, RETRY_AFTER, System::nanoTime);
  private final Slot<OpcUaClient, VariableTypeTree> variableTypes =
      new Slot<>("VariableTypeTree", OpcUaClient::getVariableTypeTree, executor, RETRY_AFTER, System::nanoTime);

  /** The ObjectTypeTree if it is read within {@code wait}, else empty while it is read in the background. */
  public Optional<ObjectTypeTree> objectTypes(OpcUaClient client, Duration wait) {
    return objectTypes.get(client, wait);
  }

  /** The DataTypeTree if it is read within {@code wait}, else empty while it is read in the background. */
  public Optional<DataTypeTree> dataTypes(OpcUaClient client, Duration wait) {
    return dataTypes.get(client, wait);
  }

  /** The VariableTypeTree if it is read within {@code wait}, else empty while it is read in the background. */
  public Optional<VariableTypeTree> variableTypes(OpcUaClient client, Duration wait) {
    return variableTypes.get(client, wait);
  }

  @EventListener
  public void onSessionActivated(OpcUaSessionActivatedEvent event) {
    if (!event.isSameSession()) {
      objectTypes.reset();
      dataTypes.reset();
      variableTypes.reset();
    }
  }

  @PreDestroy
  void shutdown() {
    executor.shutdownNow();
  }

  /** Something read once per key in the background; a caller waits for it only up to a limit. */
  static final class Slot<K, T> {

    interface Loader<K, T> {
      T load(K key) throws Exception;
    }

    private record Attempt<K, T>(K key, CompletableFuture<T> future, long startedAt) {}

    private final String what;
    private final Loader<K, T> loader;
    private final Executor executor;
    private final Duration retryAfter;
    private final LongSupplier nanoClock;
    private Attempt<K, T> attempt; // guarded by this

    Slot(String what, Loader<K, T> loader, Executor executor, Duration retryAfter, LongSupplier nanoClock) {
      this.what = what;
      this.loader = loader;
      this.executor = executor;
      this.retryAfter = retryAfter;
      this.nanoClock = nanoClock;
    }

    /** The value for this key if it is ready within {@code wait}; starts reading it if nobody has. */
    Optional<T> get(K key, Duration wait) {
      CompletableFuture<T> future = attemptFor(key).future();
      try {
        T value = future.isDone() || wait.isZero() || wait.isNegative()
            ? future.getNow(null)
            : future.get(wait.toNanos(), TimeUnit.NANOSECONDS);
        return Optional.ofNullable(value);
      } catch (TimeoutException | ExecutionException | CompletionException e) {
        return Optional.empty();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return Optional.empty();
      }
    }

    /** Forgets the value, so the next call reads it again. A read still running is left to finish. */
    synchronized void reset() {
      attempt = null;
    }

    private synchronized Attempt<K, T> attemptFor(K key) {
      Attempt<K, T> current = attempt;
      boolean start = current == null
          || current.key() != key // a new OpcUaClient
          || (current.future().isCompletedExceptionally()
              && nanoClock.getAsLong() - current.startedAt() >= retryAfter.toNanos());
      if (start) {
        long startedAt = nanoClock.getAsLong();
        CompletableFuture<T> future = CompletableFuture.supplyAsync(() -> {
          try {
            return loader.load(key);
          } catch (Exception e) {
            throw new CompletionException(e);
          }
        }, executor);
        future.whenComplete((value, error) -> {
          long ms = TimeUnit.NANOSECONDS.toMillis(nanoClock.getAsLong() - startedAt);
          if (error != null) {
            Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
            log.info("{} could not be read from the server after {} ms ({}); retried in {} s", what, ms,
                cause.getMessage(), retryAfter.toSeconds());
          } else if (ms > WAIT.toMillis()) {
            log.info("{} read from the server in {} ms", what, ms);
          } else {
            log.debug("{} read from the server in {} ms", what, ms);
          }
        });
        current = new Attempt<>(key, future, startedAt);
        attempt = current;
      }
      return current;
    }
  }
}
