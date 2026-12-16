package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.connection.NotConnectedException;
import com.example.opcuademo.client.connection.OpcUaServiceException;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.ValueKind;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Sensor definitions for variables that are monitored because someone asked for them, a Devices
 * page or VDMS's active points, rather than because discovery chose them. The definition goes to
 * {@link SensorRegistry#acquire}.
 *
 * <p>A variable the registry already knows keeps that definition. The others are read once, for
 * their DataType (a numeric one gets the deadband) and to find those that cannot be monitored.
 */
@Component
public class OnDemandSensors {

  /** Statuses for which monitoring cannot work. */
  static final Set<String> NOT_MONITORABLE =
      Set.of("Bad_NotReadable", "Bad_UserAccessDenied", "Bad_NodeIdUnknown", "Bad_AttributeIdInvalid");

  /**
   * @param sensors the definitions to acquire
   * @param notMonitored variables that cannot be monitored now, with the reason
   */
  public record Definitions(List<SensorDefinition> sensors, Map<String, String> notMonitored) {}

  private final SensorRegistry registry;
  private final NodeRegistry nodes;
  private final NodeAttributeReader reader;

  public OnDemandSensors(SensorRegistry registry, NodeRegistry nodes, NodeAttributeReader reader) {
    this.registry = registry;
    this.nodes = nodes;
    this.reader = reader;
  }

  /**
   * @param nodeIds the variables (expanded NodeIds)
   * @param reason the detection reason of a new definition, e.g. why it is monitored
   * @param keepUnreadable true: a variable that cannot be read now (no session, or a Bad status) is
   *     still returned with what is known about it, so it is monitored once possible and its failure
   *     shows; false: it is left out
   */
  public Definitions definitions(Collection<String> nodeIds, String reason, boolean keepUnreadable) {
    List<SensorDefinition> sensors = new ArrayList<>();
    Map<String, String> notMonitored = new LinkedHashMap<>();
    List<String> toRead = new ArrayList<>();
    for (String nodeId : new LinkedHashSet<>(nodeIds)) {
      registry.get(nodeId).ifPresentOrElse(sensors::add, () -> toRead.add(nodeId));
    }
    if (toRead.isEmpty()) {
      return new Definitions(sensors, notMonitored);
    }
    Map<String, DataValueDto> read = Map.of();
    String readError = null;
    try {
      read = reader.readValues(toRead);
    } catch (NotConnectedException | OpcUaServiceException | IllegalArgumentException e) {
      readError = e.getMessage();
    }
    for (String nodeId : toRead) {
      DataValueDto value = read.get(nodeId);
      String status = value == null || value.statusCode() == null ? null : value.statusCode().name();
      boolean readable = value != null && (status == null || !NOT_MONITORABLE.contains(status));
      if (!readable) {
        notMonitored.put(nodeId, readError != null ? "not read: " + readError : status == null ? "no value" : status);
        if (!keepUnreadable) {
          continue;
        }
      }
      sensors.add(definition(nodeId, readable ? value : null, reason));
    }
    return new Definitions(sensors, notMonitored);
  }

  /**
   * A definition for a variable discovery did not choose, from the node inventory and a read value
   * (its DataType); minimal when the node is not in the inventory.
   *
   * @param value the read value, or null when it could not be read
   */
  public SensorDefinition definition(String nodeId, DataValueDto value, String reason) {
    NodeSummary node = nodes.get(nodeId).orElse(null);
    return new SensorDefinition(
        nodeId,
        node == null ? nodeId : node.browseName(),
        node == null ? nodeId : node.displayName(),
        node == null ? List.of() : List.of(node.path()),
        value == null ? null : value.dataType(),
        null,
        value == null ? null : kindOf(value.value()),
        node == null ? null : node.typeDefinition(),
        node == null ? null : node.typeDefinitionId(),
        null,
        null,
        List.of(),
        node == null ? null : node.description(),
        DetectionRule.ON_DEMAND,
        reason);
  }

  /**
   * The definition with the names and browse path browsing found for its node. A definition made on
   * demand before discovery had browsed the node (a VDMS push right after the client started) has
   * the NodeId as its name and no path. Discovery's definitions, and nodes not in the inventory, are
   * returned as they are.
   */
  public SensorDefinition named(SensorDefinition sensor) {
    if (sensor.detectionRule() != DetectionRule.ON_DEMAND) {
      return sensor;
    }
    return nodes.get(sensor.nodeId()).map(sensor::withNode).orElse(sensor);
  }

  /**
   * Gives the variables monitored on demand the names and paths of the node inventory just taken.
   * Discovery never chooses some of them (properties, e.g. the values of the sample server's
   * controllers), so the definition made on demand is the only one they have.
   */
  public void nameFromInventory() {
    registry.updateOnDemand(this::named);
  }

  static ValueKind kindOf(Object value) {
    if (value instanceof Boolean) {
      return ValueKind.BOOLEAN;
    }
    if (value instanceof Number) {
      return ValueKind.NUMERIC;
    }
    if (value instanceof String) {
      return ValueKind.STRING;
    }
    return ValueKind.OTHER;
  }
}
