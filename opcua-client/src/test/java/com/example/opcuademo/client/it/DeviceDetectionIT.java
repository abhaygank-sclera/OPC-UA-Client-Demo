package com.example.opcuademo.client.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.model.ConnectionState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.typetree.ObjectTypeTreeBuilder;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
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
 * The standard device rules end to end, against the demo server with its DI devices on
 * ({@code demo.di-devices}): a DeviceType subtype, a child of DI's DeviceSet, an Object with a
 * nameplate Interface, next to the structure rule for the rest of the demo address space.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DeviceDetectionIT {

  static final String DI = "nsu=http://opcfoundation.org/UA/DI/;s=";

  private static DemoServerFixture server;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    DemoServerFixture fixture = new DemoServerFixture("devices");
    fixture.settings().setDiDevices(true);
    server = fixture.start();
    registry.add("opcua.endpoint-url", server::endpointUrl);
    // These tests expect every discovered variable to be monitored (the default is only what VDMS onboards).
    registry.add("opcua.subscription.monitor", () -> "all");
    registry.add("opcua.security-policy", () -> "None");
    registry.add("opcua.security-mode", () -> "None");
    registry.add("opcua.identity.type", () -> "anonymous");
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
  @Autowired ObjectMapper json;

  @Test
  void devicesReportTheStandardRuleThatFoundThem() {
    await("connected").atMost(Duration.ofSeconds(60)).until(() -> connection.getState() == ConnectionState.CONNECTED);
    // DemoPumpType is a DeviceType subtype only the server's type tree knows; discovery reads the
    // interfaces, so wait until both are in.
    await("devices found by the standard rules").atMost(Duration.ofSeconds(30)).until(() -> {
      JsonNode list = get("/api/devices", HttpStatus.OK);
      Map<String, String> rules = rules(list);
      return list.get("typeTreeLoaded").asBoolean()
          && "DI_TYPE".equals(rules.get(DI + "DeviceSet/DemoPump"))
          && "NAMEPLATE_INTERFACE".equals(rules.get(DI + "Utilities/Meter7"));
    });

    JsonNode list = get("/api/devices", HttpStatus.OK);
    assertThat(rules(list)).containsAllEntriesOf(Map.of(
        DI + "DeviceSet/DemoPump", "DI_TYPE",
        DI + "DeviceSet/DemoValve", "ENTRY_POINT",
        DI + "Utilities/Meter7", "NAMEPLATE_INTERFACE",
        AnonymousConnectionIT.NS + "BACnet/Device_1001/AHU1", "STRUCTURE"));
    assertThat(rules(list)).doesNotContainKey("nsu=http://opcfoundation.org/UA/DI/;i=5001"); // DeviceSet only groups

    JsonNode pump = get("/api/devices/" + encode(DI + "DeviceSet/DemoPump"), HttpStatus.OK);
    assertThat(pump.get("device").get("detectedReason").asText()).contains("DemoPumpType");
    assertThat(pump.get("values")).hasSize(1);
    assertThat(pump.get("values").get(0).get("name").asText()).isEqualTo("ParameterSet/Speed");
    JsonNode manufacturer = pump.get("properties").get(0);
    assertThat(manufacturer.get("name").asText()).isEqualTo("Manufacturer");
    assertThat(manufacturer.get("identification").asBoolean()).isTrue();
    assertThat(manufacturer.get("value").get("value").toString()).contains("Demo Pumps Inc.");
    assertThat(pump.get("values").get(0).get("value").get("value").asDouble()).isEqualTo(1450.0);

    JsonNode valve = get("/api/devices/" + encode(DI + "DeviceSet/DemoValve"), HttpStatus.OK);
    assertThat(valve.get("device").get("detectedReason").asText()).isEqualTo("child of DI DeviceSet");

    // The devices VDMS onboards from: a device marker makes them DEVICE.
    Map<String, String> listed = new HashMap<>();
    get("/api/vdms/devices", HttpStatus.OK).get("devices")
        .forEach(f -> listed.put(f.get("nodeId").asText(), f.get("category").asText() + " " + f.get("rule").asText()));
    assertThat(listed).containsEntry(DI + "Utilities/Meter7", "DEVICE DEVICE_MARKER")
        .containsEntry(DI + "DeviceSet/DemoPump", "DEVICE DEVICE_MARKER")
        .doesNotContainKey(DI + "DeviceSet/DemoPump/ParameterSet");

    // The pump is one part: its own variables, ParameterSet's included, and its nameplate.
    JsonNode pumpParts = get("/api/vdms/device?nodeId=" + encode(DI + "DeviceSet/DemoPump"), HttpStatus.OK).get("parts");
    assertThat(pumpParts).hasSize(1);
    JsonNode pumpAsset = pumpParts.get(0).get("asset");
    assertThat(pumpAsset.get("kind").asText()).isEqualTo("device");
    assertThat(pumpAsset.get("nodeInfo").get("deviceInfo").get("manufacturer").textValue()).isEqualTo("Demo Pumps Inc.");
    assertThat(pumpAsset.get("points")).anySatisfy(p -> assertThat(p.get("browsePath").asText()).endsWith("ParameterSet/Speed"));

    // A configuration made from the ParameterSet folder before devices were listed: still one part, and it
    // holds the pump's value but not its nameplate, so VDMS gets that of the pump above it.
    JsonNode parameterSetParts =
        get("/api/vdms/device?nodeId=" + encode(DI + "DeviceSet/DemoPump/ParameterSet"), HttpStatus.OK).get("parts");
    assertThat(parameterSetParts).hasSize(1);
    JsonNode parameterSet = parameterSetParts.get(0).get("asset");
    assertThat(parameterSet.get("kind").asText()).isEqualTo("object");
    JsonNode info = parameterSet.get("nodeInfo");
    assertThat(info.get("deviceInfo").get("manufacturer").textValue()).isEqualTo("Demo Pumps Inc.");
    assertThat(info.get("device").get("name").asText()).isEqualTo("DemoPump");
    assertThat(info.get("device").get("type").asText()).isEqualTo("DemoPumpType");
    assertThat(info.get("device").get("partOf").isNull()).isTrue();
  }

  /** The client reads the ObjectTypes itself, with fewer requests; the tree must be the one Milo reads. */
  @Test
  void theObjectTypeTreeIsTheOneMiloReads() throws Exception {
    await("connected").atMost(Duration.ofSeconds(60)).until(() -> connection.getState() == ConnectionState.CONNECTED);
    OpcUaClient client = connection.getClient().orElseThrow();

    Map<NodeId, String> milo = types(ObjectTypeTreeBuilder.build(client));

    assertThat(milo).hasSizeGreaterThan(50);
    assertThat(types(client.getObjectTypeTree())).isEqualTo(milo);
  }

  /** Each type with its name, supertype and whether it is abstract. */
  private static Map<NodeId, String> types(ObjectTypeTree tree) {
    Map<NodeId, String> types = new HashMap<>();
    tree.getRoot().traverseNodes(node -> types.put(node.getValue().getNodeId(), node.getValue().getBrowseName()
        + " of " + (node.getParent() == null ? null : node.getParent().getValue().getNodeId())
        + (node.getValue().isAbstract() ? ", abstract" : "")));
    return types;
  }

  private static Map<String, String> rules(JsonNode list) {
    Map<String, String> rules = new HashMap<>();
    list.get("devices").forEach(d -> rules.put(d.get("nodeId").asText(), d.get("detectedBy").asText()));
    return rules;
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

  private static String encode(String nodeId) {
    return URLEncoder.encode(nodeId, StandardCharsets.UTF_8);
  }
}
