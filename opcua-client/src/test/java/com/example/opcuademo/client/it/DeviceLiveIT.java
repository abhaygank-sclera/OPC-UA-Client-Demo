package com.example.opcuademo.client.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The Devices page's live stream: a per-sensor handler per page that gets only the readings of the
 * devices it shows, with the variables discovery did not choose monitored while it shows them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DeviceLiveIT {

  static final String AHU1 = AnonymousConnectionIT.NS + "BACnet/Device_1001/AHU1";
  /** A plain configuration variable: discovery does not choose it. */
  static final String SETPOINT = AHU1 + "/Setpoint";

  private static DemoServerFixture server;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    server = new DemoServerFixture("live").start();
    registry.add("opcua.endpoint-url", server::endpointUrl);
    registry.add("opcua.security-policy", () -> "None");
    registry.add("opcua.security-mode", () -> "None");
    registry.add("opcua.identity.type", () -> "anonymous");
    registry.add("opcua.discovery.include-all-variables", () -> "false"); // so the setpoint is not chosen
    AnonymousConnectionIT.commonProperties(registry, server);
  }

  @AfterAll
  static void stopServer() {
    if (server != null) {
      server.stop();
    }
  }

  /** One SSE event. */
  record Event(String name, JsonNode data) {}

  /** A Devices page: reads its stream on a thread of its own. */
  final class Page implements AutoCloseable {
    final List<Event> events = new CopyOnWriteArrayList<>();
    final InputStream body;
    final Thread reader;

    Page() throws Exception {
      HttpResponse<InputStream> response = http.send(
          HttpRequest.newBuilder(URI.create(base() + "/api/devices/live")).header("Accept", "text/event-stream").build(),
          HttpResponse.BodyHandlers.ofInputStream());
      assertThat(response.statusCode()).isEqualTo(200);
      body = response.body();
      reader = Thread.ofVirtual().start(() -> {
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
          String name = "message";
          StringBuilder data = new StringBuilder();
          for (String line; (line = lines.readLine()) != null; ) {
            if (line.startsWith("event:")) {
              name = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
              data.append(line.substring(5));
            } else if (line.isEmpty() && !data.isEmpty()) {
              events.add(new Event(name, json.readTree(data.toString())));
              name = "message";
              data.setLength(0);
            }
          }
        } catch (Exception ignored) {
          // closed
        }
      });
    }

    String session() {
      await("hello").atMost(Duration.ofSeconds(10)).until(() -> events.stream().anyMatch(e -> e.name().equals("hello")));
      return events.stream().filter(e -> e.name().equals("hello")).findFirst().orElseThrow().data().get("session").asText();
    }

    JsonNode watch(String... devices) throws Exception {
      HttpResponse<String> response = http.send(
          HttpRequest.newBuilder(URI.create(base() + "/api/devices/live/" + session()))
              .header("Content-Type", "application/json")
              .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(java.util.Map.of("devices", List.of(devices)))))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      return json.readTree(response.body());
    }

    Set<String> readingNodeIds() {
      return events.stream().filter(e -> e.name().equals("reading"))
          .map(e -> e.data().get("nodeId").asText()).collect(Collectors.toSet());
    }

    @Override
    public void close() throws Exception {
      body.close();
      reader.interrupt();
    }
  }

  @LocalServerPort int port;
  @Autowired OpcUaConnectionManager connection;
  @Autowired SensorRegistry registry;
  @Autowired SensorSubscriptionService subscription;
  @Autowired ObjectMapper json;
  final HttpClient http = HttpClient.newHttpClient();

  String base() {
    return "http://127.0.0.1:" + port;
  }

  @Test
  void aPageGetsOnlyItsDevicesReadingsAndTheirUnchosenValuesAreMonitoredWhileItShowsThem() throws Exception {
    await("connected").atMost(Duration.ofSeconds(60)).until(() -> connection.getState() == ConnectionState.CONNECTED);
    await("discovered").atMost(Duration.ofSeconds(60)).until(() -> registry.contains(AnonymousConnectionIT.SUPPLY_TEMP));
    assertThat(registry.contains(SETPOINT)).as("discovery does not choose the setpoint").isFalse();

    try (Page page = new Page()) {
      JsonNode result = page.watch(AHU1);

      assertThat(result.get("devices")).extracting(JsonNode::asText).containsExactly(AHU1);
      assertThat(result.get("monitoredOnDemand").asInt()).as("only the setpoint was missing").isEqualTo(1);
      SensorDefinition setpoint = registry.get(SETPOINT).orElseThrow();
      assertThat(setpoint.detectionRule()).isEqualTo(DetectionRule.ON_DEMAND);
      await("setpoint monitored").atMost(Duration.ofSeconds(15))
          .until(() -> "MONITORED".equals(subscription.monitoringInfo(SETPOINT).status()));

      // The setpoint never changes: its first notification is its only reading. SupplyTemp changes.
      await("readings of AHU1").atMost(Duration.ofSeconds(15)).until(() ->
          page.readingNodeIds().containsAll(Set.of(SETPOINT, AnonymousConnectionIT.SUPPLY_TEMP)));
      assertThat(page.readingNodeIds()).as("nothing of other devices, e.g. Zone3's humidity")
          .allMatch(id -> id.startsWith(AHU1 + "/"));
      JsonNode reading = page.events.stream()
          .filter(e -> e.name().equals("reading") && e.data().get("nodeId").asText().equals(SETPOINT))
          .findFirst().orElseThrow().data();
      assertThat(reading.get("value").asDouble()).isEqualTo(18.0);
      assertThat(reading.get("device").get("nodeId").asText()).isEqualTo(AHU1);

      page.watch();
      await("setpoint released").atMost(Duration.ofSeconds(10)).until(() -> !registry.contains(SETPOINT));
      assertThat(registry.contains(AnonymousConnectionIT.SUPPLY_TEMP)).as("discovered sensors stay").isTrue();

      page.watch(AHU1);
      await("monitored again").atMost(Duration.ofSeconds(10)).until(() -> registry.contains(SETPOINT));
    }

    // The page closed: its stream breaks at the next reading (SupplyTemp changes every second).
    await("released when the page closes").atMost(Duration.ofSeconds(30)).until(() -> !registry.contains(SETPOINT));
  }

  @Test
  void twoPagesShareAnOnDemandValueUntilBothLetGo() throws Exception {
    await("connected").atMost(Duration.ofSeconds(60)).until(() -> connection.getState() == ConnectionState.CONNECTED);
    await("discovered").atMost(Duration.ofSeconds(60)).until(() -> registry.contains(AnonymousConnectionIT.SUPPLY_TEMP));
    try (Page first = new Page(); Page second = new Page()) {
      first.watch(AHU1);
      second.watch(AHU1);
      await().atMost(Duration.ofSeconds(15)).until(() -> second.readingNodeIds().contains(SETPOINT));

      first.watch();
      Thread.sleep(500);
      assertThat(registry.contains(SETPOINT)).as("the second page still shows AHU1").isTrue();

      second.watch();
      await().atMost(Duration.ofSeconds(10)).until(() -> !registry.contains(SETPOINT));
    }
  }
}
