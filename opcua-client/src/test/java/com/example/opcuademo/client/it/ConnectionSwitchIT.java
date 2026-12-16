package com.example.opcuademo.client.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The Connect dialog of the web page: the client is switched from server A (configured) to server
 * B with a user name and password, disconnected, and sent back to A. Each server's sensors replace
 * the other's, and the password appears neither in the remembered file nor in the API or the log.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConnectionSwitchIT {

  private static final String PASSWORD = "opcpass";

  private static DemoServerFixture serverA;
  private static DemoServerFixture serverB;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    serverA = new DemoServerFixture("switch-a").start();
    serverB = new DemoServerFixture("switch-b").start();
    registry.add("opcua.endpoint-url", serverA::endpointUrl);
    // These tests expect every discovered variable to be monitored (the default is only what VDMS onboards).
    registry.add("opcua.subscription.monitor", () -> "all");
    registry.add("opcua.security-policy", () -> "None");
    registry.add("opcua.security-mode", () -> "None");
    registry.add("opcua.identity.type", () -> "anonymous");
    registry.add("opcua.discovery.rescan-interval", () -> "0s");
    registry.add("opcua.discovery.include-all-variables", () -> "false");
    // The user name token is encrypted with the server certificate, which this test does not copy to
    // the client's trust list.
    registry.add("opcua.trust-all-server-certs", () -> "true");
    AnonymousConnectionIT.commonProperties(registry, serverA);
  }

  @AfterAll
  static void stopServers() {
    if (serverA != null) {
      serverA.stop();
    }
    if (serverB != null) {
      serverB.stop();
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
  void switchesToAnotherServerDisconnectsAndGoesBackToTheConfiguredOne() throws Exception {
    String onlyOnB = serverB.server().getNamespace().addRuntimeSensor("Line9/OnlyOnB", "PT-900", 9.0, false);
    Path connectionFile = serverA.baseDir().resolve("connection.json");

    await("connected to A and subscribed").atMost(Duration.ofSeconds(60))
        .until(() -> connection.getState() == ConnectionState.CONNECTED && subscription.info().monitoredItems() == 6);
    JsonNode atA = call(HttpMethod.GET, "/api/connection", null, HttpStatus.OK);
    assertThat(atA.get("configuredEndpointUrl").asText()).isEqualTo(serverA.endpointUrl());
    assertThat(atA.get("defaultEndpointUrl").asText()).isEqualTo(serverA.endpointUrl());
    assertThat(atA.get("targetSource").asText()).isEqualTo("configuration");
    assertThat(atA.get("endpointChangeAllowed").asBoolean()).isTrue();

    // Invalid requests change nothing.
    call(HttpMethod.POST, "/api/connection/connect", body("http://localhost:4840", "None", "None", "anonymous", null, null),
        HttpStatus.BAD_REQUEST);
    call(HttpMethod.POST, "/api/connection/connect", body(serverB.endpointUrl(), "None", "SignAndEncrypt", "anonymous", null, null),
        HttpStatus.BAD_REQUEST);
    call(HttpMethod.POST, "/api/connection/connect", body(serverB.endpointUrl(), "None", "None", "username", "opcuser", null),
        HttpStatus.BAD_REQUEST);
    call(HttpMethod.GET, "/api/endpoints?url=" + AnonymousConnectionIT.encode("opc.tcp://"), null, HttpStatus.BAD_REQUEST);
    assertThat(connection.getTarget().endpointUrl()).isEqualTo(serverA.endpointUrl());
    assertThat(connectionFile).doesNotExist();

    // Get endpoints of B, as the dialog does before connecting.
    JsonNode endpointsOfB = call(HttpMethod.GET, "/api/endpoints?refresh=true&url=" + AnonymousConnectionIT.encode(serverB.endpointUrl()),
        null, HttpStatus.OK);
    assertThat(endpointsOfB).isNotEmpty();
    assertThat(endpointsOfB.findValuesAsText("securityPolicy")).contains("None", "Basic256Sha256");

    // Switch to B with a user name and password.
    Instant switched = Instant.now();
    JsonNode accepted = call(HttpMethod.POST, "/api/connection/connect",
        body(serverB.endpointUrl(), "None", "None", "username", "opcuser", PASSWORD), HttpStatus.ACCEPTED);
    assertThat(accepted.toString()).doesNotContain(PASSWORD);
    await("connected to B and its sensors monitored").atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
      assertThat(connection.getState()).isEqualTo(ConnectionState.CONNECTED);
      assertThat(registry.contains(onlyOnB)).isTrue();
      assertThat(registry.all()).extracting(SensorDefinition::nodeId).containsAll(AnonymousConnectionIT.EXPECTED_SENSORS);
      assertThat(subscription.info().monitoredItems()).isEqualTo(7);
      assertThat(store.latest(onlyOnB)).isPresent();
      assertThat(store.latest(AnonymousConnectionIT.SUPPLY_TEMP).orElseThrow().receivedAt()).isAfter(switched);
    });
    JsonNode atB = call(HttpMethod.GET, "/api/connection", null, HttpStatus.OK);
    assertThat(atB.get("configuredEndpointUrl").asText()).isEqualTo(serverB.endpointUrl());
    assertThat(atB.get("defaultEndpointUrl").asText()).isEqualTo(serverA.endpointUrl());
    assertThat(atB.get("targetSource").asText()).isEqualTo("web UI");
    assertThat(atB.get("identityType").asText()).isEqualTo("USERNAME");
    assertThat(atB.get("username").asText()).isEqualTo("opcuser");
    assertThat(atB.get("reconnects").asLong()).as("a new server is not a reconnect").isZero();
    assertThat(atB.toString()).doesNotContain(PASSWORD);

    String remembered = Files.readString(connectionFile);
    assertThat(remembered).contains(serverB.endpointUrl(), "opcuser").doesNotContain(PASSWORD).doesNotContainIgnoringCase("password");

    // Disconnect: no session, no subscription, and no automatic reconnect.
    call(HttpMethod.POST, "/api/connection/disconnect", null, HttpStatus.ACCEPTED);
    await("disconnected").atMost(Duration.ofSeconds(15)).until(() -> connection.getState() == ConnectionState.DISCONNECTED);
    await("subscription dropped").atMost(Duration.ofSeconds(5)).until(() -> subscription.info().monitoredItems() == 0);
    Thread.sleep(3000); // longer than the reconnect back-off of this test (max 2 s)
    assertThat(connection.getState()).isEqualTo(ConnectionState.DISCONNECTED);
    assertThat(connection.getClient()).isEmpty();

    // Back to the configured server A: the remembered file is removed and B's extra sensor is gone.
    call(HttpMethod.POST, "/api/connection/reset", null, HttpStatus.ACCEPTED);
    await("connected to A again").atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
      assertThat(connection.getState()).isEqualTo(ConnectionState.CONNECTED);
      assertThat(registry.contains(onlyOnB)).isFalse();
      assertThat(registry.all()).extracting(SensorDefinition::nodeId).containsExactlyInAnyOrderElementsOf(AnonymousConnectionIT.EXPECTED_SENSORS);
      assertThat(subscription.info().monitoredItems()).isEqualTo(6);
    });
    JsonNode backAtA = call(HttpMethod.GET, "/api/connection", null, HttpStatus.OK);
    assertThat(backAtA.get("configuredEndpointUrl").asText()).isEqualTo(serverA.endpointUrl());
    assertThat(backAtA.get("targetSource").asText()).isEqualTo("configuration");
    assertThat(backAtA.get("identityType").asText()).isEqualTo("ANONYMOUS");
    assertThat(connectionFile).doesNotExist();

    JsonNode log = call(HttpMethod.GET, "/api/client-log?limit=500", null, HttpStatus.OK);
    assertThat(log.toString()).as("the password is never logged").doesNotContain(PASSWORD);
    assertThat(log.findValuesAsText("message")).anyMatch(m -> m.contains("Connecting to " + serverB.endpointUrl()));
  }

  private static Map<String, String> body(String url, String policy, String mode, String identity, String user, String password) {
    Map<String, String> body = new LinkedHashMap<>();
    body.put("endpointUrl", url);
    body.put("securityPolicy", policy);
    body.put("securityMode", mode);
    body.put("identityType", identity);
    body.put("username", user);
    body.put("password", password);
    return body;
  }

  private JsonNode call(HttpMethod method, String path, Object body, HttpStatus expected) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    ResponseEntity<String> response =
        rest.exchange(URI.create("http://localhost:" + port + path), method, new HttpEntity<>(body, headers), String.class);
    assertThat(response.getStatusCode()).as("%s %s -> %s", method, path, response.getBody()).isEqualTo(expected);
    try {
      return json.readTree(response.getBody());
    } catch (Exception e) {
      throw new AssertionError("Not JSON: " + response.getBody(), e);
    }
  }
}
