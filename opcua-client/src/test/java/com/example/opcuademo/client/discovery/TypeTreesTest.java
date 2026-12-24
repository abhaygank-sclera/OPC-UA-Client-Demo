package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.discovery.TypeTrees.Slot;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The bounded wait for type trees: a slow server must not hold up web requests. */
class TypeTreesTest {

  private static final Duration RETRY_AFTER = Duration.ofSeconds(30);

  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final AtomicLong clock = new AtomicLong();
  private final AtomicInteger loads = new AtomicInteger();

  @AfterEach
  void stop() {
    executor.shutdownNow();
  }

  @Test
  void returnsTheValueWhenItIsReadWithinTheWait() {
    Slot<Object, String> slot = slot(key -> "tree" + loads.incrementAndGet());
    Object client = new Object();

    assertThat(slot.get(client, Duration.ofSeconds(5))).contains("tree1");
    assertThat(slot.get(client, Duration.ZERO)).contains("tree1");
    assertThat(loads).hasValue(1);
  }

  @Test
  void waitsNoLongerThanTheLimitAndReadsOnlyOnceMeanwhile() throws Exception {
    CountDownLatch serverAnswers = new CountDownLatch(1);
    Slot<Object, String> slot = slot(key -> {
      loads.incrementAndGet();
      serverAnswers.await();
      return "tree";
    });
    Object client = new Object();

    long started = System.nanoTime();
    assertThat(slot.get(client, Duration.ofMillis(100))).isEmpty();
    assertThat(slot.get(client, Duration.ofMillis(100))).isEmpty();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));

    serverAnswers.countDown();
    assertThat(slot.get(client, Duration.ofSeconds(5))).contains("tree");
    assertThat(loads).hasValue(1);
  }

  @Test
  void retriesAFailedReadOnlyAfterRetryAfter() {
    Slot<Object, String> slot = slot(key -> {
      if (loads.incrementAndGet() == 1) {
        throw new IllegalStateException("Bad_Timeout");
      }
      return "tree";
    });
    Object client = new Object();

    assertThat(slot.get(client, Duration.ofSeconds(5))).isEmpty();
    clock.addAndGet(RETRY_AFTER.toNanos() - 1);
    assertThat(slot.get(client, Duration.ofSeconds(5))).isEmpty();
    assertThat(loads).hasValue(1);

    clock.incrementAndGet();
    assertThat(slot.get(client, Duration.ofSeconds(5))).contains("tree");
    assertThat(loads).hasValue(2);
  }

  @Test
  void startsOverForAnotherClientAndAfterReset() {
    Slot<Object, String> slot = slot(key -> "tree" + loads.incrementAndGet());
    Object first = new Object();
    Object second = new Object();

    assertThat(slot.get(first, Duration.ofSeconds(5))).contains("tree1");
    assertThat(slot.get(second, Duration.ofSeconds(5))).contains("tree2");
    slot.reset();
    assertThat(slot.get(second, Duration.ofSeconds(5))).contains("tree3");
  }

  @Test
  void aValueThatIsNotReadyAfterAZeroWaitIsEmpty() throws Exception {
    CountDownLatch serverAnswers = new CountDownLatch(1);
    Slot<Object, String> slot = slot(key -> {
      serverAnswers.await();
      return "tree";
    });
    Object client = new Object();

    Optional<String> now = slot.get(client, Duration.ZERO);
    serverAnswers.countDown();
    assertThat(now).isEmpty();
    executor.shutdown();
    assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    assertThat(slot.get(client, Duration.ZERO)).contains("tree");
  }

  /** Each request for the devices waited 3 s again while a slow server's types were read for minutes. */
  @Test
  void aRequestWaitsOnlyUntilTheLimitAfterTheReadBegan() throws Exception {
    CountDownLatch serverAnswers = new CountDownLatch(1);
    Slot<Object, String> slot = slot(key -> {
      serverAnswers.await();
      return "tree";
    });
    Object client = new Object();
    assertThat(slot.get(client, Duration.ZERO)).isEmpty(); // the read begins
    clock.addAndGet(Duration.ofSeconds(60).toNanos());

    long started = System.nanoTime();
    assertThat(slot.getWithin(client, Duration.ofSeconds(60))).as("the limit has passed").isEmpty();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));

    serverAnswers.countDown();
    assertThat(slot.getWithin(client, Duration.ofSeconds(65))).as("5 s are left").contains("tree");
  }

  @Test
  void aFailureIsRememberedWhileItIsRetriedAndForgottenAfterReset() throws Exception {
    CountDownLatch retryAnswers = new CountDownLatch(1);
    Slot<Object, String> slot = slot(key -> {
      if (loads.incrementAndGet() == 1) {
        throw new IllegalStateException("Bad_Timeout");
      }
      retryAnswers.await();
      return "tree";
    });
    Object client = new Object();

    assertThat(slot.failed(client)).as("not started").isFalse();
    assertThat(slot.get(client, Duration.ofSeconds(5))).isEmpty();
    assertThat(slot.failed(client)).isTrue();
    assertThat(slot.failed(new Object())).as("another client").isFalse();

    clock.addAndGet(RETRY_AFTER.toNanos());
    assertThat(slot.get(client, Duration.ZERO)).isEmpty();
    assertThat(loads.get()).isLessThanOrEqualTo(2);
    assertThat(slot.failed(client)).as("while it is retried").isTrue();

    slot.reset();
    assertThat(slot.get(client, Duration.ZERO)).isEmpty();
    assertThat(slot.failed(client)).as("a new session starts over").isFalse();
    retryAnswers.countDown();
  }

  private Slot<Object, String> slot(Slot.Loader<Object, String> loader) {
    return new Slot<>("TestTree", loader, executor, RETRY_AFTER, clock::get);
  }
}
