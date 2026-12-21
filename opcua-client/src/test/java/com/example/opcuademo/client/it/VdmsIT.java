package com.example.opcuademo.client.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.handler.TestReceiver;
import com.example.opcuademo.client.model.ConnectionState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * VDMS's flow end to end against the demo server, with the default {@code monitor: claimed}: the
 * AHU1 device is listed and read, a configuration is served with two active points, only their
 * readings are forwarded, the writable Setpoint is written, and ending the configuration keeps the
 * connection.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class VdmsIT {

  private static final String AHU1 = "nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1";
  private static final String SUPPLY = AHU1 + "/SupplyTemp";
  private static final String SETPOINT = AHU1 + "/Setpoint";
  private static final String RETURN = AHU1 + "/ReturnTemp";

  private static DemoServerFixture server;
  private static TestReceiver receiver;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    server = new DemoServerFixture("vdms").start();
    receiver = new TestReceiver();
    registry.add("opcua.endpoint-url", server::endpointUrl);
    registry.add("opcua.subscription.monitor", () -> "claimed");
    registry.add("opcua.security-policy", () -> "None");
    registry.add("opcua.security-mode", () -> "None");
    registry.add("opcua.identity.type", () -> "anonymous");
    AnonymousConnectionIT.commonProperties(registry, server);
  }

  @AfterAll
  static void stop() {
    if (server != null) {
      server.stop();
    }
    if (receiver != null) {
      receiver.close();
    }
  }

  @Autowired TestRestTemplate rest;
  @Autowired OpcUaConnectionManager connection;
  @Autowired ObjectMapper json;

  private JsonNode get(String path) throws Exception {
    return json.readTree(rest.getForObject(path, String.class));
  }

  private ResponseEntity<String> send(HttpMethod method, String path, Object body) {
    return rest.exchange(path, method, new HttpEntity<>(body), String.class);
  }

  private static Map<String, Object> write(String nodeId, String value) {
    Map<String, Object> body = new HashMap<>();
    body.put("configurationId", "cfg-it");
    body.put("nodeId", nodeId);
    body.put("value", value);
    return body;
  }

  private boolean forwarded(String nodeId, double value) {
    return receiver.readings().stream()
        .anyMatch(r -> nodeId.equals(r.get("nodeId").asText()) && r.get("value").asDouble() == value);
  }

  @Test
  void aDeviceIsOnboardedMonitoredAndWritten() throws Exception {
    await("connected").atMost(Duration.ofSeconds(60)).until(() -> connection.getState() == ConnectionState.CONNECTED);
    await("discovered").atMost(Duration.ofSeconds(60)).until(() -> !get("/api/vdms/devices").get("discoveredAt").isNull());

    // AHU1 is a device of its own (the nearest Object above its variables) with four variables; EURange
    // below SupplyTemp is not one.
    JsonNode ahu1 = StreamSupport.stream(get("/api/vdms/devices").get("devices").spliterator(), false)
        .filter(f -> AHU1.equals(f.get("nodeId").asText())).findFirst().orElseThrow();
    assertThat(ahu1.get("device").asBoolean()).isTrue();
    assertThat(ahu1.get("detectedBy").asText()).isEqualTo("STRUCTURE");
    assertThat(ahu1.get("parts").asInt()).isEqualTo(1);
    assertThat(ahu1.get("variables").asInt()).isEqualTo(4);
    assertThat(ahu1.get("path").asText()).endsWith("/AHU1");
    // A plain Object without a marker: nothing says it is a device, so it stays visible as UNKNOWN.
    assertThat(ahu1.get("category").asText()).isEqualTo("UNKNOWN");
    assertThat(ahu1.get("rule").asText()).isEqualTo("NONE");
    assertThat(ahu1.get("reason").asText()).isNotBlank();

    JsonNode device = get("/api/vdms/device?nodeId=" + AHU1);
    assertThat(device.get("parts")).hasSize(1);
    JsonNode part = device.get("parts").get(0);
    assertThat(part.get("parentNodeId").isNull()).isTrue();
    assertThat(part.get("asset").get("kind").asText()).isEqualTo("device");
    Map<String, JsonNode> points = new HashMap<>();
    part.get("asset").get("points").forEach(p -> points.put(p.get("nodeId").asText(), p));
    assertThat(points).containsOnlyKeys(SUPPLY, RETURN, SETPOINT, AHU1 + "/FanStatus");
    assertThat(points.get(SETPOINT).get("nodeInfo").get("accessLevel").asInt() & 2).as("CurrentWrite").isEqualTo(2);
    assertThat(points.get(SUPPLY).get("nodeInfo").get("accessLevel").asInt() & 2).isZero();
    assertThat(device.get("values").get(SUPPLY).get("value").isNumber()).isTrue();
    JsonNode states = points.get(AHU1 + "/FanStatus").get("nodeInfo").get("stateLabels");
    assertThat(states.get("true").asText()).isEqualTo("Running");
    assertThat(states.get("false").asText()).isEqualTo("Stopped");
    assertThat(points.get(SUPPLY).get("nodeInfo").get("stateLabels").isNull()).isTrue();

    // Serve a configuration with two active points: only their readings are forwarded.
    Map<String, Object> link = new HashMap<>();
    link.put("configurationId", "cfg-it");
    link.put("vdmsId", "vdms-it");
    link.put("endpointUrl", server.endpointUrl());
    link.put("securityPolicyUri", "http://opcfoundation.org/UA/SecurityPolicy#None");
    link.put("messageSecurityMode", "None");
    link.put("userTokenType", "Anonymous");
    link.put("dataUrl", receiver.url());
    assertThat(send(HttpMethod.POST, "/api/vdms/connection", link).getStatusCode().value()).isEqualTo(202);
    JsonNode accepted = json.readTree(send(HttpMethod.PUT, "/api/vdms/points",
        Map.of("configurationId", "cfg-it", "nodeIds", List.of(SUPPLY, SETPOINT))).getBody());
    assertThat(accepted.get("accepted").asInt()).isEqualTo(2);
    await("readings of SupplyTemp forwarded").atMost(Duration.ofSeconds(60)).until(() ->
        receiver.readings().stream().anyMatch(r -> SUPPLY.equals(r.get("nodeId").asText())));
    assertThat(receiver.readings()).extracting(r -> r.get("nodeId").asText()).containsOnly(SUPPLY, SETPOINT);

    // Write the writable Setpoint: the server takes it, and the new value is forwarded.
    JsonNode written = json.readTree(send(HttpMethod.POST, "/api/vdms/write", write(SETPOINT, "21.5")).getBody());
    assertThat(written.get("good").asBoolean()).as(written.toString()).isTrue();
    assertThat(written.get("dataType").asText()).isEqualTo("Double");
    await("the written value forwarded").atMost(Duration.ofSeconds(30)).until(() -> forwarded(SETPOINT, 21.5));

    // The read-only SupplyTemp: the server's StatusCode comes back. ReturnTemp is not active: refused.
    JsonNode refused = json.readTree(send(HttpMethod.POST, "/api/vdms/write", write(SUPPLY, "30")).getBody());
    assertThat(refused.get("good").asBoolean()).isFalse();
    assertThat(refused.get("statusCode").get("name").asText()).startsWith("Bad_");
    assertThat(send(HttpMethod.POST, "/api/vdms/write", write(RETURN, "30")).getStatusCode().value()).isEqualTo(400);
    assertThat(send(HttpMethod.POST, "/api/vdms/write", write(SETPOINT, "warm")).getStatusCode().value()).isEqualTo(400);

    // Ending the configuration keeps the connection.
    JsonNode ended = json.readTree(send(HttpMethod.DELETE, "/api/vdms/connection?configurationId=cfg-it", null).getBody());
    assertThat(ended.get("configurations")).isEmpty();
    assertThat(connection.getState()).isEqualTo(ConnectionState.CONNECTED);
    assertThat(send(HttpMethod.POST, "/api/vdms/write", write(SETPOINT, "20")).getStatusCode().value()).isEqualTo(409);
  }
}
