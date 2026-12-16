package com.example.opcuademo.client.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.handler.TestReceiver;
import com.example.opcuademo.client.model.ConnectionState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A per-sensor handler end to end: the demo server, the client with one handler attached to the
 * AHU1 device's sensors, and a local HTTP endpoint that records what the handler POSTs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HandlerIT {

  private static DemoServerFixture server;
  private static TestReceiver receiver;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    server = new DemoServerFixture("handlers").start();
    receiver = new TestReceiver();
    registry.add("opcua.endpoint-url", server::endpointUrl);
    // These tests expect every discovered variable to be monitored (the default is only what VDMS onboards).
    registry.add("opcua.subscription.monitor", () -> "all");
    registry.add("opcua.security-policy", () -> "None");
    registry.add("opcua.security-mode", () -> "None");
    registry.add("opcua.identity.type", () -> "anonymous");
    AnonymousConnectionIT.commonProperties(registry, server);
    registry.add("opcua.handlers[0].name", () -> "ahu1");
    registry.add("opcua.handlers[0].paths[0]", () -> "**/AHU1/**");
    registry.add("opcua.handlers[0].forward.url", receiver::url);
    registry.add("opcua.handlers[0].forward.flush-interval-ms", () -> "200");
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

  @Test
  void onlyTheMatchedSensorsAreForwardedWithTheirDevice() throws Exception {
    await("connected").atMost(Duration.ofSeconds(60)).until(() -> connection.getState() == ConnectionState.CONNECTED);
    String supplyId = "nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/SupplyTemp";
    await("readings of SupplyTemp forwarded").atMost(Duration.ofSeconds(60)).until(() ->
        receiver.readings().stream().anyMatch(r -> supplyId.equals(r.get("nodeId").asText())));

    // every forwarded sensor is reached through AHU1, even when it is linked from elsewhere too
    List<JsonNode> readings = receiver.readings();
    assertThat(readings).allSatisfy(r -> assertThat(r.get("paths").toString()).contains("/AHU1/"));
    JsonNode supply = readings.stream()
        .filter(r -> supplyId.equals(r.get("nodeId").asText())).findFirst().orElseThrow();
    assertThat(supply.get("paths").toString()).contains("Objects/Favorites/SupplyTemp");
    assertThat(supply.get("server").asText()).isEqualTo(server.endpointUrl());
    assertThat(supply.get("quality").asText()).isIn("GOOD", "UNCERTAIN", "BAD");
    assertThat(supply.get("value").isNumber() || supply.get("value").isNull()).isTrue();

    // once the device is known, the path below it is the one sent
    await("the device is known").atMost(Duration.ofSeconds(60)).until(() -> receiver.readings().stream()
        .anyMatch(r -> supplyId.equals(r.get("nodeId").asText()) && r.get("device").hasNonNull("displayName")
            && "AHU1".equals(r.get("device").get("displayName").asText())
            && "Objects/BACnet/Device_1001/AHU1/SupplyTemp".equals(r.get("path").asText())));

    JsonNode status = json.readTree(rest.getForObject("/api/handlers", String.class)).get(0);
    assertThat(status.get("name").asText()).isEqualTo("ahu1");
    assertThat(status.get("matchedSensors").asInt()).isPositive();
    assertThat(status.get("sent").asLong()).isPositive();
    assertThat(status.get("dropped").asLong()).isZero();
    assertThat(status.get("target").asText()).isEqualTo(receiver.url());
  }
}
