package com.example.opcuademo.client.model;

import java.util.List;

/**
 * A Variable that discovery classified as a sensor, with the metadata needed to subscribe to it and
 * to display it.
 *
 * @param nodeId expanded NodeId with namespace URI, e.g. {@code nsu=urn:demo:opcua:sensors;s=...};
 *     stable across namespace index changes and used as the key everywhere
 * @param paths every browse path (from the browse roots) under which the node was found
 * @param accessLevel AccessLevel flags, e.g. {@code [CurrentRead]}
 * @param detectionReason human readable explanation of the matched rule
 */
public record SensorDefinition(
    String nodeId,
    String browseName,
    String displayName,
    List<String> paths,
    String dataType,
    String dataTypeId,
    ValueKind valueKind,
    String typeDefinition,
    String typeDefinitionId,
    EngineeringUnitsInfo engineeringUnits,
    EuRange euRange,
    List<String> accessLevel,
    String description,
    DetectionRule detectionRule,
    String detectionReason) {

  public SensorDefinition {
    paths = paths == null ? List.of() : List.copyOf(paths);
    accessLevel = accessLevel == null ? List.of() : List.copyOf(accessLevel);
  }

  /** The same sensor with another detection reason. */
  public SensorDefinition withDetectionReason(String reason) {
    return new SensorDefinition(nodeId, browseName, displayName, paths, dataType, dataTypeId, valueKind, typeDefinition,
        typeDefinitionId, engineeringUnits, euRange, accessLevel, description, detectionRule, reason);
  }

  /** Display name of the engineering unit, or null. */
  public String unit() {
    return engineeringUnits == null ? null : engineeringUnits.displayName();
  }
}
