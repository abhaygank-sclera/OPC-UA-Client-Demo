package com.example.opcuademo.client.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.ConnectionInfo;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.Quality;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import com.example.opcuademo.server.SensorNamespace;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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
 * End to end against the in-process demo server with SecurityPolicy None and an anonymous
 * identity: discovery, subscription, quality mapping, REST and reconnect after a server restart.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AnonymousConnectionIT {

  static final String NS = "nsu=urn:demo:opcua:sensors;s=";
  static final String SUPPLY_TEMP = NS + "BACnet/Device_1001/AHU1/SupplyTemp";
  static final String RETURN_TEMP = NS + "BACnet/Device_1001/AHU1/ReturnTemp";
  static final String FAN_STATUS = NS + "BACnet/Device_1001/AHU1/FanStatus";
  static final String HUMIDITY = NS + "BACnet/Device_1002/Zone3/Humidity";
  static final String CO2 = NS + "BACnet/Device_1002/Zone3/CO2";
  static final String TT101 = NS + "Plant/Line2/Boiler/Sensors/TT-101/Value";
  static final List<String> EXPECTED_SENSORS = List.of(SUPPLY_TEMP, RETURN_TEMP, FAN_STATUS, HUMIDITY, CO2, TT101);

  private static DemoServerFixture server;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    server = new DemoServerFixture("anonymous").start();
    registry.add("opcua.endpoint-url", server::endpointUrl);
    // These tests expect every discovered variable to be monitored (the default is only what VDMS onboards).
    registry.add("opcua.subscription.monitor", () -> "all");
    registry.add("opcua.security-policy", () -> "None");
    registry.add("opcua.security-mode", () -> "None");
    registry.add("opcua.identity.type", () -> "anonymous");
    registry.add("opcua.discovery.rescan-interval", () -> "3s");
    // These tests check the sensor detection rules on the demo server, so only sensors are monitored.
    registry.add("opcua.discovery.include-all-variables", () -> "false");
    commonProperties(registry, server);
  }

  static void commonProperties(DynamicPropertyRegistry registry, DemoServerFixture server) {
    registry.add("opcua.security-dir", () -> server.baseDir().resolve("client").toString());
    registry.add("opcua.discovery.cache-file", () -> server.baseDir().resolve("discovered-sensors.json").toString());
    registry.add("opcua.connection-file", () -> server.baseDir().resolve("connection.json").toString());
    registry.add("opcua.reconnect.max-delay-ms", () -> "2000");
    registry.add("opcua.release-shared-resources-on-shutdown", () -> "false");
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

  @BeforeEach
  void awaitConnectedAndSubscribed() {
    await("connected").atMost(Duration.ofSeconds(60)).until(() -> connection.getState() == ConnectionState.CONNECTED);
    await("6 sensors discovered and monitored").atMost(Duration.ofSeconds(30))
        .until(() -> registry.size() == 6 && subscription.info().monitoredItems() == 6);
  }

  @Test
  @Order(1)
  void connectsWithSecurityNoneAndAnonymousIdentity() {
    ConnectionInfo info = connection.snapshot(subscription.info());
    assertThat(info.state()).isEqualTo(ConnectionState.CONNECTED);
    assertThat(info.securityPolicy()).isEqualTo("None");
    assertThat(info.securityMode()).isEqualTo("None");
    assertThat(info.identityType()).isEqualTo("ANONYMOUS");
    assertThat(info.namespaceArray()).contains("urn:demo:opcua:sensors");
    assertThat(info.subscription().failedItems()).isZero();
  }

  @Test
  @Order(2)
  void discoversExactlyTheSixSensors() {
    assertThat(registry.all()).extracting(SensorDefinition::nodeId).containsExactlyInAnyOrderElementsOf(EXPECTED_SENSORS);
    assertThat(registry.all()).extracting(SensorDefinition::nodeId)
        .noneMatch(id -> id.endsWith("/Setpoint") || id.endsWith("Config/PollRate") || id.endsWith("Config/SiteName"))
        .noneMatch(id -> id.startsWith("i="));
    assertThat(registry.all()).flatExtracting(SensorDefinition::paths).noneMatch(path -> path.startsWith("Objects/Server"));

    Map<String, SensorDefinition> byId = registry.all().stream().collect(Collectors.toMap(SensorDefinition::nodeId, Function.identity()));
    assertThat(byId.get(SUPPLY_TEMP).detectionReason()).isEqualTo("TypeDefinition is AnalogItemType");
    assertThat(byId.get(SUPPLY_TEMP).unit()).isEqualTo("°C");
    assertThat(byId.get(SUPPLY_TEMP).euRange()).isNotNull();
    assertThat(byId.get(FAN_STATUS).detectionReason()).isEqualTo("TypeDefinition is TwoStateDiscreteType");
    assertThat(byId.get(TT101).detectionReason()).isEqualTo("Has an EngineeringUnits property");
    assertThat(byId.get(TT101).typeDefinition()).isEqualTo("BaseDataVariableType");
  }

  @Test
  @Order(3)
  void sensorsReachableTwiceAreListedOnceWithBothPaths() {
    Map<String, Long> counts = registry.all().stream().collect(Collectors.groupingBy(SensorDefinition::nodeId, Collectors.counting()));
    assertThat(counts).allSatisfy((id, count) -> assertThat(count).isEqualTo(1L));

    assertThat(registry.get(SUPPLY_TEMP).orElseThrow().paths())
        .containsExactlyInAnyOrder("Objects/Favorites/SupplyTemp", "Objects/BACnet/Device_1001/AHU1/SupplyTemp");
    assertThat(registry.get(HUMIDITY).orElseThrow().paths())
        .containsExactlyInAnyOrder("Objects/Favorites/Humidity", "Objects/BACnet/Device_1002/Zone3/Humidity");
    assertThat(registry.get(CO2).orElseThrow().paths()).containsExactly("Objects/BACnet/Device_1002/Zone3/CO2");
  }

  @Test
  @Order(4)
  void initialValuesForAllSensorsArriveWithinFiveSeconds() {
    await("initial values").atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(store.latestAll().keySet()).containsAll(EXPECTED_SENSORS));
    SensorReading supply = store.latest(SUPPLY_TEMP).orElseThrow();
    assertThat(supply.sourceTimestamp()).isNotNull();
    assertThat(supply.engineeringUnits()).isEqualTo("°C");
  }

  @Test
  @Order(5)
  void laterUpdatesArrive() {
    Instant after = store.latest(SUPPLY_TEMP).orElseThrow().receivedAt();
    await("a newer SupplyTemp value").atMost(Duration.ofSeconds(10))
        .until(() -> store.latest(SUPPLY_TEMP).orElseThrow().receivedAt().isAfter(after));
    assertThat(store.history(SUPPLY_TEMP, 100)).hasSizeGreaterThan(1);
    assertThat(subscription.info().notificationsReceived()).isGreaterThan(6);
  }

  @Test
  @Order(6)
  void communicationErrorIsReportedAsBadQuality() {
    long window = (DemoServerFixture.COMM_ERROR_INTERVAL_S + 2) * 1000;
    await("Device_1002 goes Bad_CommunicationError").atMost(Duration.ofMillis(window)).untilAsserted(() -> {
      SensorReading humidity = store.latest(HUMIDITY).orElseThrow();
      assertThat(humidity.quality()).isEqualTo(Quality.BAD);
      assertThat(humidity.statusCode().name()).isEqualTo("Bad_CommunicationError");
      assertThat(humidity.statusCode().hex()).isEqualTo("0x80050000");
      assertThat(store.latest(CO2).orElseThrow().quality()).isEqualTo(Quality.BAD);
    });
    assertThat(store.latest(SUPPLY_TEMP).orElseThrow().quality()).as("Device_1001 is unaffected").isEqualTo(Quality.GOOD);

    await("Device_1002 recovers").atMost(Duration.ofMillis(window))
        .until(() -> store.latest(HUMIDITY).orElseThrow().quality() == Quality.GOOD);
  }

  @Test
  @Order(7)
  void restApiServesSensorsValuesHistoryAndBrowse() throws Exception {
    JsonNode sensors = get("/api/sensors", HttpStatus.OK);
    assertThat(sensors).hasSize(6);

    JsonNode supply = get("/api/sensors/" + encode(SUPPLY_TEMP), HttpStatus.OK);
    assertThat(supply.get("nodeId").asText()).isEqualTo(SUPPLY_TEMP);
    assertThat(supply.get("paths")).hasSize(2);
    assertThat(supply.get("monitoring").get("status").asText()).isEqualTo("MONITORED");
    assertThat(supply.get("latest").get("quality").asText()).isEqualTo("GOOD");
    // Onboarding attributes, read by discovery.
    assertThat(supply.get("identifierType").asText()).isEqualTo("String");
    assertThat(supply.get("valueRank").asInt()).isEqualTo(-1);
    assertThat(supply.get("userAccessLevel")).extracting(JsonNode::asText).contains("CurrentRead");
    assertThat(supply.get("minimumSamplingInterval").isNumber()).isTrue();
    assertThat(supply.get("historizing").isBoolean()).isTrue();

    // The ns=<index> form is accepted too.
    assertThat(get("/api/sensors/" + encode("ns=2;s=BACnet/Device_1002/Zone3/CO2"), HttpStatus.OK).get("nodeId").asText()).isEqualTo(CO2);

    JsonNode value = get("/api/sensors/" + encode(TT101) + "/value", HttpStatus.OK);
    assertThat(value.get("value").isNumber()).isTrue();
    assertThat(value.get("statusCode").get("name").asText()).isEqualTo("Good");

    assertThat(get("/api/sensors/" + encode(SUPPLY_TEMP) + "/history?limit=2", HttpStatus.OK)).hasSize(2);

    JsonNode notFound = get("/api/sensors/" + encode(NS + "Config/PollRate"), HttpStatus.NOT_FOUND);
    assertThat(notFound.get("message").asText()).contains("Config/PollRate");

    JsonNode unknownNode = get("/api/sensors/" + encode(NS + "Does/Not/Exist") + "/value", HttpStatus.OK);
    assertThat(unknownNode.get("statusCode").get("name").asText()).isEqualTo("Bad_NodeIdUnknown");

    get("/api/browse?nodeId=" + encode("not a node id"), HttpStatus.BAD_REQUEST);
    JsonNode objects = get("/api/browse?nodeId=i=85", HttpStatus.OK);
    assertThat(objects.findValuesAsText("browseName")).contains("BACnet", "Plant", "Config", "Favorites", "Server");

    JsonNode health = get("/actuator/health", HttpStatus.OK);
    assertThat(health.get("components").get("opcua").get("status").asText()).isEqualTo("UP");

    JsonNode metric = get("/actuator/metrics/opcua.notifications.received", HttpStatus.OK);
    assertThat(metric.get("measurements").get(0).get("value").asDouble()).isGreaterThan(0);
    assertThat(get("/actuator/metrics/opcua.sensors.discovered", HttpStatus.OK).get("measurements").get(0).get("value").asInt()).isEqualTo(6);

    JsonNode log = get("/api/client-log?limit=500", HttpStatus.OK);
    assertThat(log.findValuesAsText("logger")).contains("SensorDiscoveryService", "SensorSubscriptionService");
    List<Long> seqs = log.findValues("seq").stream().map(JsonNode::asLong).toList();
    assertThat(seqs).as("oldest first").isSorted();
    assertThat(log.findValuesAsText("level")).doesNotContain("DEBUG", "TRACE");
    get("/api/client-log?limit=0", HttpStatus.BAD_REQUEST);
  }

  @Test
  @Order(7)
  void nodeApiListsEveryNodeClassAndReadsAttributesAndReferencesOfAnyNode() {
    // The inventory holds every node below the browse roots, monitored or not.
    JsonNode inventory = get("/api/nodes", HttpStatus.OK);
    assertThat(inventory.get("total").asInt()).isGreaterThan(9);
    assertThat(inventory.get("byClass").has("Object")).isTrue();
    assertThat(inventory.get("byClass").get("Variable").asInt()).isGreaterThanOrEqualTo(9);
    List<String> ids = inventory.get("nodes").findValuesAsText("nodeId");
    assertThat(ids).contains(SUPPLY_TEMP, NS + "Config/PollRate");
    assertThat(inventory.get("nodes").findValuesAsText("referenceType")).contains("HasProperty", "Organizes", "HasComponent");
    JsonNode ahu1 = get("/api/nodes?q=AHU1&nodeClass=Object", HttpStatus.OK).get("nodes").get(0);
    assertThat(ahu1.get("nodeId").asText()).isEqualTo(NS + "BACnet/Device_1001/AHU1");
    assertThat(ahu1.get("description").asText()).as("onboarding attribute").isEqualTo("Air handling unit 1");
    assertThat(ahu1.get("eventNotifier").isArray()).isTrue();
    assertThat(ahu1.get("identifierType").asText()).isEqualTo("String");

    JsonNode monitored = get("/api/nodes?nodeClass=Variable&monitored=true", HttpStatus.OK);
    assertThat(monitored.get("matched").asInt()).isEqualTo(6);
    JsonNode notMonitored = get("/api/nodes?q=PollRate&monitored=false", HttpStatus.OK);
    assertThat(notMonitored.get("nodes").findValuesAsText("nodeId")).contains(NS + "Config/PollRate");

    // All attributes of a Variable, read now.
    JsonNode supply = get("/api/nodes/" + encode(SUPPLY_TEMP), HttpStatus.OK);
    assertThat(supply.get("nodeClass").asText()).isEqualTo("Variable");
    assertThat(supply.get("attributes").findValuesAsText("name"))
        .contains("NodeId", "NodeClass", "BrowseName", "DisplayName", "Value", "DataType", "ValueRank", "AccessLevel", "UserAccessLevel")
        .doesNotContain("EventNotifier", "Executable");
    JsonNode accessLevel = attribute(supply, "AccessLevel");
    assertThat(accessLevel.get("text").asText()).contains("CurrentRead");
    assertThat(attribute(supply, "DataType").get("text").asText()).startsWith("Double");
    assertThat(supply.get("value").get("statusCode").get("name").asText()).isEqualTo("Good");
    assertThat(supply.get("monitored").asBoolean()).isTrue();
    assertThat(supply.get("discovered").get("path").asText()).startsWith("Objects/");

    // An Object outside the inventory (namespace 0) works too, with the Object attributes.
    JsonNode objects = get("/api/nodes/" + encode("i=85"), HttpStatus.OK);
    assertThat(objects.get("nodeClass").asText()).isEqualTo("Object");
    assertThat(objects.get("attributes").findValuesAsText("name")).contains("EventNotifier").doesNotContain("Value");
    assertThat(objects.get("discovered").isNull()).isTrue();

    // References in both directions, with readable reference type names.
    JsonNode references = get("/api/nodes/" + encode(SUPPLY_TEMP) + "/references", HttpStatus.OK);
    assertThat(references.findValuesAsText("referenceType")).contains("HasTypeDefinition", "HasProperty");
    assertThat(references.findValues("forward")).extracting(JsonNode::asBoolean).contains(true, false);

    assertThat(get("/api/nodes/" + encode(TT101) + "/value", HttpStatus.OK).get("value").isNumber()).isTrue();
    get("/api/nodes/" + encode(NS + "Does/Not/Exist"), HttpStatus.NOT_FOUND);
    get("/api/nodes/" + encode(NS + "Does/Not/Exist") + "/references", HttpStatus.NOT_FOUND);
  }

  @Test
  @Order(7)
  void deviceApiGroupsVariablesUnderTheirNearestObjectWithFreshValues() {
    String ahu1 = NS + "BACnet/Device_1001/AHU1";
    // The ObjectTypeTree is read in the background; the list says when the full rule applies.
    await("devices grouped with the server's ObjectTypeTree").atMost(Duration.ofSeconds(15))
        .until(() -> get("/api/devices", HttpStatus.OK).get("typeTreeLoaded").asBoolean());
    JsonNode list = get("/api/devices", HttpStatus.OK);
    // Device_1001 owns no variable itself, folders (Plant/..., Config, Favorites) are never devices.
    assertThat(list.get("devices").findValuesAsText("nodeId"))
        .containsExactlyInAnyOrder(ahu1, NS + "BACnet/Device_1002/Zone3", NS + "Plant/Line2/Boiler/Sensors/TT-101");
    assertThat(list.get("variablesOutsideDevices").asInt()).isGreaterThanOrEqualTo(2); // Config/PollRate, SiteName
    // The demo server uses no device standard: every device is found by the structure rule, as before.
    assertThat(list.get("detection").asText()).isEqualTo("standard");
    assertThat(list.get("devices").findValuesAsText("detectedBy")).containsOnly("STRUCTURE");

    // SupplyTemp is met below Favorites first, but belongs to AHU1; Setpoint is a device value that is not monitored.
    JsonNode device = get("/api/devices/" + encode("ns=2;s=BACnet/Device_1001/AHU1"), HttpStatus.OK);
    assertThat(device.get("device").get("nodeId").asText()).isEqualTo(ahu1);
    List<String> names = new ArrayList<>();
    JsonNode supply = null;
    for (JsonNode v : device.get("values")) {
      names.add(v.get("name").asText());
      if (SUPPLY_TEMP.equals(v.get("nodeId").asText())) {
        supply = v;
      }
    }
    assertThat(names).containsExactlyInAnyOrder("SupplyTemp", "ReturnTemp", "FanStatus", "Setpoint");
    assertThat(device.get("properties")).isEmpty();
    assertThat(device.get("device").get("monitored").asInt()).isEqualTo(3);
    assertThat(supply).isNotNull();
    assertThat(supply.get("monitored").asBoolean()).isTrue();
    assertThat(supply.get("unit").asText()).isEqualTo("°C");
    assertThat(supply.get("value").get("value").isNumber()).isTrue();
    assertThat(device.get("readError").isNull()).isTrue();
    assertThat(attribute(device, "BrowseName").toString()).contains("AHU1");

    JsonNode values = get("/api/devices/" + encode(ahu1) + "/values", HttpStatus.OK);
    assertThat(values.get("values").get(SUPPLY_TEMP).get("quality").asText()).isEqualTo("GOOD");
    assertThat(values.get("values").get(NS + "BACnet/Device_1001/AHU1/Setpoint").get("value").isNumber()).isTrue();

    get("/api/devices/" + encode(NS + "Config"), HttpStatus.NOT_FOUND);
    get("/api/devices/" + encode(SUPPLY_TEMP) + "/values", HttpStatus.NOT_FOUND);
  }

  @Test
  @Order(8)
  void rediscoveryTerminatesDespiteTheCycleAndChangesNothing() throws Exception {
    long start = System.nanoTime();
    ResponseEntity<String> response = rest.postForEntity(url("/api/discovery/run"), null, String.class);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));

    JsonNode body = json.readTree(response.getBody());
    JsonNode summary = body.get("summary");
    assertThat(summary.get("sensorsFound").asInt()).isEqualTo(6);
    assertThat(summary.get("variablesSeen").asInt()).as("6 sensors + Setpoint, PollRate, SiteName").isEqualTo(9);
    assertThat(summary.get("duplicateReferences").asInt()).as("Favorites references and the cycle").isGreaterThan(0);
    assertThat(summary.get("sensorsAdded").asInt()).isZero();
    assertThat(summary.get("sensorsRemoved").asInt()).isZero();
    assertThat(body.get("subscription").get("monitoredItems").asInt()).isEqualTo(6);
  }

  @Test
  @Order(9)
  void sensorsAddedAndRemovedAtRuntimeAreFollowedWithoutARestart() {
    SensorNamespace namespace = server.server().getNamespace();
    long eventsBefore = get("/api/discovery", HttpStatus.OK).get("changeDetection").get("details").get("modelChangeEventsReceived").asLong();

    // 1. Announced with a GeneralModelChangeEvent: the client rescans about a second later.
    String announced = namespace.addRuntimeSensor("Line3/Mixer", "PT-201", 2.5, true);
    await("announced sensor discovered, monitored and delivering").atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
      assertThat(registry.contains(announced)).isTrue();
      assertThat(subscription.info().monitoredItems()).isEqualTo(7);
      assertThat(store.latest(announced)).isPresent();
    });
    assertThat(registry.get(announced).orElseThrow().paths()).containsExactly("Objects/Plant/Line3/Mixer/PT-201");
    JsonNode detection = get("/api/discovery", HttpStatus.OK).get("changeDetection");
    assertThat(detection.get("modelChangeEvents").asText()).isEqualTo("subscribed");
    assertThat(detection.get("details").get("modelChangeEventsReceived").asLong()).isGreaterThan(eventsBefore);
    assertThat(detection.get("details").get("rescanIntervalSeconds").asLong()).isEqualTo(3);

    // 2. Added silently, as many servers do: the periodic rescan finds it.
    String silent = namespace.addRuntimeSensor("Line3/Mixer", "FT-202", 7.0, false);
    await("silently added sensor found by the periodic rescan").atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
      assertThat(registry.contains(silent)).isTrue();
      assertThat(subscription.info().monitoredItems()).isEqualTo(8);
      assertThat(store.latest(silent)).isPresent();
    });

    // 3. Removed again: back to the six original sensors, as the other tests expect.
    namespace.removeRuntimeNodes(true);
    await("runtime sensors removed").atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
      assertThat(registry.all()).extracting(SensorDefinition::nodeId).containsExactlyInAnyOrderElementsOf(EXPECTED_SENSORS);
      assertThat(subscription.info().monitoredItems()).isEqualTo(6);
    });
  }

  @Test
  @Order(10)
  void reconnectsAndResubscribesAfterServerRestart() {
    long recreationsBefore = subscription.info().recreations();
    long reconnectsBefore = connection.getReconnectCount();

    server.stop();
    await("connection loss detected").atMost(Duration.ofSeconds(30)).until(() -> connection.getState() != ConnectionState.CONNECTED);
    assertThat(get("/actuator/health", HttpStatus.SERVICE_UNAVAILABLE).get("components").get("opcua").get("status").asText()).isEqualTo("DOWN");

    server.start();
    Instant restarted = Instant.now();

    await("reconnected").atMost(Duration.ofSeconds(60)).until(() -> connection.getState() == ConnectionState.CONNECTED);
    await("subscription recreated, values flowing again").atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
      assertThat(subscription.info().monitoredItems()).isEqualTo(6);
      for (String id : List.of(SUPPLY_TEMP, RETURN_TEMP, TT101)) {
        assertThat(store.latest(id).orElseThrow().receivedAt()).isAfter(restarted);
      }
    });
    assertThat(connection.getReconnectCount()).isGreaterThan(reconnectsBefore);
    assertThat(subscription.info().recreations()).as("the restarted server cannot transfer the old subscription").isGreaterThan(recreationsBefore);
  }

  // helpers

  private JsonNode get(String path, HttpStatus expected) {
    ResponseEntity<String> response = rest.getForEntity(url(path), String.class);
    assertThat(response.getStatusCode()).as("GET %s -> %s", path, response.getBody()).isEqualTo(expected);
    try {
      return json.readTree(response.getBody());
    } catch (Exception e) {
      throw new AssertionError("Not JSON: " + response.getBody(), e);
    }
  }

  private URI url(String path) {
    return URI.create("http://localhost:" + port + path);
  }

  private static JsonNode attribute(JsonNode details, String name) {
    for (JsonNode attribute : details.get("attributes")) {
      if (name.equals(attribute.get("name").asText())) {
        return attribute;
      }
    }
    throw new AssertionError("No attribute " + name + " in " + details);
  }

  static String encode(String nodeId) {
    return URLEncoder.encode(nodeId, StandardCharsets.UTF_8);
  }
}
