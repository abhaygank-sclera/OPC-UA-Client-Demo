package com.example.opcuademo.client.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.device.DeviceService.DeviceRef;
import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.Quality;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.StatusCodeInfo;
import com.example.opcuademo.client.model.ValueKind;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class HttpForwardHandlerTest {

  private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
      .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  private final TestReceiver receiver = new TestReceiver();
  private final List<HttpForwardHandler> started = new ArrayList<>();

  @AfterEach
  void tearDown() {
    started.forEach(HttpForwardHandler::stop);
    receiver.close();
  }

  static SensorDefinition sensor(String id, String path) {
    return new SensorDefinition("nsu=urn:test;s=" + id, id, id, List.of(path), "Double", "i=11", ValueKind.NUMERIC,
        "BaseDataVariableType", "i=63", null, null, List.of("CurrentRead"), null, DetectionRule.ANY_VARIABLE, "test");
  }

  static ForwardedReading reading(String id, Object value) {
    return new ForwardedReading("opc.tcp://test:4840", "nsu=urn:test;s=" + id, "Objects/" + id, List.of("Objects/" + id), id,
        new DeviceRef("nsu=urn:test;s=Dev", "Dev", "Objects/Dev"), value, "Double", "°C", Quality.GOOD,
        new StatusCodeInfo("Good", "0x00000000"), Instant.parse("2026-12-10T10:00:00Z"), null, Instant.now());
  }

  private OpcUaClientProperties.Handler config(String url, int batchSize, long flushMs, int capacity,
      List<String> paths, List<String> nodeIds, boolean enabled, Map<String, String> headers) {
    return new OpcUaClientProperties.Handler("test", enabled, paths, nodeIds,
        new OpcUaClientProperties.Forward(url, headers, batchSize, flushMs, capacity, 2000, 2000));
  }

  private HttpForwardHandler start(OpcUaClientProperties.Handler config, Supplier<List<ForwardedReading>> snapshot) {
    HttpForwardHandler handler = new HttpForwardHandler(config, "unit-test", json, snapshot);
    handler.start();
    started.add(handler);
    return handler;
  }

  @Test
  void matchesByPathPatternOrNodeIdAndNothingWhenDisabled() {
    HttpForwardHandler byPath = new HttpForwardHandler(
        config(receiver.url(), 10, 100, 100, List.of("Objects/Boilers/Boiler #1/**"), List.of(), true, Map.of()),
        "t", json, List::of);
    HttpForwardHandler byId = new HttpForwardHandler(
        config(receiver.url(), 10, 100, 100, List.of(), List.of("nsu=urn:test;s=Other"), true, Map.of()),
        "t", json, List::of);
    HttpForwardHandler disabled = new HttpForwardHandler(
        config(receiver.url(), 10, 100, 100, List.of("**"), List.of(), false, Map.of()), "t", json, List::of);

    SensorDefinition inBoiler = sensor("Output", "Objects/Boilers/Boiler #1/PipeX001/FTX001/Output");
    SensorDefinition elsewhere = sensor("Other", "Objects/Data/Static/Scalar/Other");

    assertThat(byPath.matches(inBoiler)).isTrue();
    assertThat(byPath.matches(elsewhere)).isFalse();
    assertThat(byId.matches(elsewhere)).isTrue();
    assertThat(byId.matches(inBoiler)).isFalse();
    assertThat(disabled.matches(inBoiler)).isFalse();
  }

  @Test
  void sendsFullBatchesAtOnceAndTheRestAfterTheFlushIntervalWithTheHeaders() {
    HttpForwardHandler handler = start(
        config(receiver.url(), 3, 300, 100, List.of("**"), List.of(), true, Map.of("X-Api-Key", "secret")), List::of);

    for (int i = 0; i < 7; i++) {
      handler.offer(reading("S" + i, i));
    }

    await().atMost(Duration.ofSeconds(5)).until(() -> receiver.readings().size() == 7);
    assertThat(receiver.batches).hasSize(3);
    assertThat(receiver.batches.get(0).get("readings")).hasSize(3);
    assertThat(receiver.batches.get(2).get("readings")).hasSize(1);
    JsonNode first = receiver.readings().get(0);
    assertThat(first.get("nodeId").asText()).isEqualTo("nsu=urn:test;s=S0");
    assertThat(first.get("device").get("displayName").asText()).isEqualTo("Dev");
    assertThat(first.get("sourceTimestamp").asText()).isEqualTo("2026-12-10T10:00:00Z");
    assertThat(receiver.batches.get(0).get("handler").asText()).isEqualTo("test");
    assertThat(receiver.batches.get(0).get("source").asText()).isEqualTo("unit-test");
    assertThat(receiver.headers.get(0).get("X-api-key")).containsExactly("secret");
    assertThat(receiver.readings().stream().map(r -> r.get("value").asInt()).toList())
        .containsExactly(0, 1, 2, 3, 4, 5, 6);
    assertThat(handler.status().sent()).isEqualTo(7);
    assertThat(handler.status().headers()).containsExactly("X-Api-Key");
  }

  @Test
  void aFailedBatchIsRetriedInOrderAndTheLatestValuesFollowOnceTheTargetIsBack() {
    receiver.failNext.set(2);
    List<ForwardedReading> latest = List.of(reading("Static", 42));
    HttpForwardHandler handler = start(
        config(receiver.url(), 10, 100, 100, List.of("**"), List.of(), true, Map.of()), () -> latest);

    handler.offer(reading("A", 1));
    handler.offer(reading("B", 2));

    await().atMost(Duration.ofSeconds(15)).until(() -> receiver.readings().size() == 3);
    assertThat(receiver.readings().stream().map(r -> r.get("displayName").asText()).toList())
        .containsExactly("A", "B", "Static");
    HandlerStatus status = handler.status();
    assertThat(status.failedAttempts()).isEqualTo(2);
    assertThat(status.failing()).isFalse();
    assertThat(status.lastError()).startsWith("HTTP 503");
    assertThat(status.dropped()).isZero();
  }

  @Test
  void whenTheBufferIsFullTheOldestAreDroppedAndTheSnapshotGoesAheadOfTheQueue() {
    receiver.failNext.set(1_000_000);
    HttpForwardHandler handler = start(
        config(receiver.url(), 1, 50, 10, List.of("**"), List.of(), true, Map.of()), () -> List.of(reading("Static", 99)));

    handler.offer(reading("first", 0));
    await().atMost(Duration.ofSeconds(5)).until(() -> handler.status().failedAttempts() > 0);
    for (int i = 1; i <= 30; i++) {
      handler.offer(reading("R" + i, i));
    }

    HandlerStatus status = handler.status();
    assertThat(status.buffered()).isEqualTo(10);
    assertThat(status.dropped()).isEqualTo(20);
    assertThat(status.failing()).isTrue();

    receiver.failNext.set(0);
    // the snapshot (99) comes right after the first success, ahead of the readings still queued
    await().atMost(Duration.ofSeconds(10)).until(() -> receiver.readings().size() == 12);
    assertThat(receiver.readings().stream().map(r -> r.get("value").asInt()).toList())
        .containsExactly(0, 99, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30);
  }

  @Test
  void stopSendsWhatIsLeft() {
    HttpForwardHandler handler = new HttpForwardHandler(
        config(receiver.url(), 100, 60_000, 100, List.of("**"), List.of(), true, Map.of()), "t", json, List::of);
    handler.start();
    handler.offer(reading("Last", 1));

    handler.stop();

    assertThat(receiver.readings()).hasSize(1);
  }
}
