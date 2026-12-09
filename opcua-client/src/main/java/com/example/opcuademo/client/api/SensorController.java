package com.example.opcuademo.client.api;

import com.example.opcuademo.client.connection.NodeIdMapper;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.NodeAttributeReader;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.model.SensorView;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.Optional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Sensors and their values. {@code {nodeId}} is the URL-encoded expanded NodeId, e.g. {@code
 * nsu%3Durn%3Ademo%3Aopcua%3Asensors%3Bs%3DBACnet%2FDevice_1001%2FAHU1%2FSupplyTemp}; the {@code
 * ns=<index>;...} form is accepted as well while connected.
 */
@RestController
@RequestMapping("/api/sensors")
@Validated
@Tag(name = "Sensors", description = "Discovered sensors, live values and history")
public class SensorController {

  private final SensorRegistry registry;
  private final ReadingStore store;
  private final SensorSubscriptionService subscription;
  private final OpcUaConnectionManager connection;
  private final NodeAttributeReader reader;

  public SensorController(
      SensorRegistry registry, ReadingStore store, SensorSubscriptionService subscription, OpcUaConnectionManager connection,
      NodeAttributeReader reader) {
    this.registry = registry;
    this.store = store;
    this.subscription = subscription;
    this.connection = connection;
    this.reader = reader;
  }

  @GetMapping
  @Operation(summary = "All sensors with metadata, latest value and MonitoredItem state")
  public List<SensorView> sensors() {
    return registry.all().stream().map(this::view).toList();
  }

  @GetMapping("/{nodeId}")
  @Operation(summary = "One sensor")
  public SensorView sensor(@Parameter(description = "URL-encoded NodeId") @PathVariable String nodeId) {
    return view(resolve(nodeId));
  }

  @GetMapping("/{nodeId}/value")
  @Operation(summary = "Read the current Value attribute from the server (Read service, maxAge 0), bypassing the subscription")
  public DataValueDto value(@Parameter(description = "URL-encoded NodeId; any readable node is accepted") @PathVariable String nodeId) {
    return reader.readValue(find(nodeId).map(SensorDefinition::nodeId).orElse(nodeId));
  }

  @GetMapping("/{nodeId}/history")
  @Operation(summary = "Readings received by the subscription, newest first (in-memory ring buffer)")
  public List<SensorReading> history(
      @Parameter(description = "URL-encoded NodeId") @PathVariable String nodeId,
      @RequestParam(defaultValue = "100") @Min(1) @Max(100000) int limit) {
    return store.history(resolve(nodeId).nodeId(), limit);
  }

  private SensorView view(SensorDefinition sensor) {
    return new SensorView(sensor, store.latest(sensor.nodeId()).orElse(null), subscription.monitoringInfo(sensor.nodeId()));
  }

  private SensorDefinition resolve(String nodeId) {
    return find(nodeId).orElseThrow(() -> new SensorNotFoundException(nodeId));
  }

  /** By the key as given, else by its expanded form (needs the namespace table of a session). */
  private Optional<SensorDefinition> find(String nodeId) {
    Optional<SensorDefinition> direct = registry.get(nodeId);
    if (direct.isPresent()) {
      return direct;
    }
    return connection.getClient().flatMap(client -> {
      try {
        return registry.get(NodeIdMapper.normalize(nodeId, client.getNamespaceTable()));
      } catch (IllegalArgumentException e) {
        return Optional.empty();
      }
    });
  }
}
