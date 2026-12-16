package com.example.opcuademo.client.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import com.example.opcuademo.server.SensorNamespace;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A server restart that changes NodeIds: the sensor namespace moves from ns=2 to ns=3 and one
 * sensor gets a new identifier. Periodic rescans are off, so only the rescan that follows the
 * reconnect can find the new identifier.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ServerRestartIT {

  private static final List<String> SENSORS = AnonymousConnectionIT.EXPECTED_SENSORS;

  private static DemoServerFixture server;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    server = new DemoServerFixture("restart").start();
    registry.add("opcua.endpoint-url", server::endpointUrl);
    // These tests expect every discovered variable to be monitored (the default is only what VDMS onboards).
    registry.add("opcua.subscription.monitor", () -> "all");
    registry.add("opcua.security-policy", () -> "None");
    registry.add("opcua.security-mode", () -> "None");
    registry.add("opcua.identity.type", () -> "anonymous");
    registry.add("opcua.discovery.rescan-interval", () -> "0s");
    registry.add("opcua.discovery.include-all-variables", () -> "false");
    AnonymousConnectionIT.commonProperties(registry, server);
  }

  @AfterAll
  static void stopServer() {
    if (server != null) {
      server.stop();
    }
  }

  @LocalServerPort int port;
  @Autowired TestRestTemplate rest;
  @Autowired OpcUaConnectionManager connection;
  @Autowired SensorRegistry registry;
  @Autowired ReadingStore store;
  @Autowired SensorSubscriptionService subscription;
  @Autowired ObjectMapper json;

  @Test
  void survivesANamespaceIndexShiftAndAChangedNodeIdAcrossAServerRestart() {
    await("connected and subscribed").atMost(Duration.ofSeconds(60))
        .until(() -> connection.getState() == ConnectionState.CONNECTED && subscription.info().monitoredItems() == 6);
    assertThat(get("/api/discovery", HttpStatus.OK).get("changeDetection").get("details").get("rescanIntervalSeconds").asLong())
        .as("periodic rescans are off").isZero();

    // Announced, so the model change event makes the client rescan and monitor it.
    String v1 = server.server().getNamespace().addRuntimeSensor("Line4/Pump", "PT-301", 4.0, true, "Plant/Line4/Pump/PT-301@v1");
    await("first identifier monitored").atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
      assertThat(registry.contains(v1)).isTrue();
      assertThat(store.latest(v1)).isPresent();
    });
    JsonNode before = get("/api/connection", HttpStatus.OK);
    assertThat(sensorNamespaceIndex(before)).isEqualTo(2);
    String startTimeBefore = before.get("serverStartTime").asText();
    assertThat(startTimeBefore).isNotBlank().isNotEqualTo("null");
    long reconnectRescansBefore = reconnectRescans();

    server.stop();
    await("connection loss detected").atMost(Duration.ofSeconds(30)).until(() -> connection.getState() != ConnectionState.CONNECTED);
    server.settings().setExtraNamespaces(List.of("urn:demo:opcua:shift"));
    server.start();
    Instant restarted = Instant.now();
    // The same sensor, numbered anew by the restarted server and added without a model change event.
    String v2 = server.server().getNamespace().addRuntimeSensor("Line4/Pump", "PT-301", 4.0, false, "Plant/Line4/Pump/PT-301@v2");

    await("reconnected").atMost(Duration.ofSeconds(60)).until(() -> connection.getState() == ConnectionState.CONNECTED);
    await("the old identifier is replaced by the new one, the other sensors keep theirs")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> {
          assertThat(registry.contains(v1)).isFalse();
          assertThat(registry.contains(v2)).isTrue();
          assertThat(registry.all()).extracting(SensorDefinition::nodeId).containsAll(SENSORS);
          assertThat(subscription.info().monitoredItems()).isEqualTo(7);
          assertThat(subscription.info().failedItems()).isZero();
          for (String id : List.of(AnonymousConnectionIT.SUPPLY_TEMP, AnonymousConnectionIT.TT101, v2)) {
            assertThat(store.latest(id)).isPresent();
            assertThat(store.latest(id).orElseThrow().receivedAt()).isAfter(restarted);
          }
        });

    JsonNode after = get("/api/connection", HttpStatus.OK);
    assertThat(sensorNamespaceIndex(after)).as("sensor namespace moved one index up").isEqualTo(3);
    assertThat(after.get("serverStartTime").asText()).as("ServerStatus.StartTime of the new server").isNotEqualTo(startTimeBefore);
    assertThat(reconnectRescans()).as("the reconnect started a rescan").isGreaterThan(reconnectRescansBefore);
    String encodedV2 = AnonymousConnectionIT.encode(v2);
    assertThat(get("/api/sensors/" + encodedV2, HttpStatus.OK).get("monitoring").get("status").asText()).isEqualTo("MONITORED");
    get("/api/sensors/" + AnonymousConnectionIT.encode(v1), HttpStatus.NOT_FOUND);
  }

  private static int sensorNamespaceIndex(JsonNode connectionInfo) {
    List<String> namespaces = new ArrayList<>();
    connectionInfo.get("namespaceArray").forEach(n -> namespaces.add(n.asText()));
    return namespaces.indexOf(SensorNamespace.NAMESPACE_URI);
  }

  private long reconnectRescans() {
    return get("/api/discovery", HttpStatus.OK).get("changeDetection").get("details").get("reconnectRescans").asLong();
  }

  private JsonNode get(String path, HttpStatus expected) {
    ResponseEntity<String> response = rest.getForEntity(URI.create("http://localhost:" + port + path), String.class);
    assertThat(response.getStatusCode()).as("GET %s -> %s", path, response.getBody()).isEqualTo(expected);
    try {
      return json.readTree(response.getBody());
    } catch (Exception e) {
      throw new AssertionError("Not JSON: " + response.getBody(), e);
    }
  }
}
