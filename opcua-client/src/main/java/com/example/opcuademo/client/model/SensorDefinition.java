package com.example.opcuademo.client.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A Variable that discovery classified as a sensor, with the metadata needed to subscribe to it and
 * to display it.
 *
 * <p>The last eight components are onboarding attributes: they describe the Variable to an
 * application that stores it (e.g. an edge's point list), and nothing in this client acts on them.
 * Each is null when it was not read: when the server does not support it, the read failed, or the
 * definition comes from a discovery cache written before these attributes were read.
 *
 * @param nodeId expanded NodeId with namespace URI, e.g. {@code nsu=urn:demo:opcua:sensors;s=...};
 *     stable across namespace index changes and used as the key everywhere
 * @param paths every browse path (from the browse roots) under which the node was found
 * @param accessLevel AccessLevel flags, e.g. {@code [CurrentRead]}
 * @param detectionReason human readable explanation of the matched rule
 * @param valueRank -1 for a scalar, 0 or more for an array (OPC UA Part 3 5.6.2)
 * @param arrayDimensions the length of each dimension of an array (0: any length)
 * @param userAccessLevel the AccessLevel flags of the logged-in user, e.g. {@code [CurrentRead]}
 * @param minimumSamplingInterval the fastest the server samples the value, in ms (0: it reports
 *     every change, -1: it cannot say)
 * @param historizing whether the server keeps a history of the value
 * @param instrumentRange the range the instrument can measure (InstrumentRange property)
 * @param stateLabels what the values mean, by the value as text: {@code {"true": "Running", "false": "Stopped"}}
 *     (TrueState and FalseState) or {@code {"0": "Off", "1": "Auto"}} (EnumValues, else EnumStrings)
 * @param definition how the value is produced, in the vendor's words (Definition property)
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
    String detectionReason,
    Integer valueRank,
    List<Long> arrayDimensions,
    List<String> userAccessLevel,
    Double minimumSamplingInterval,
    Boolean historizing,
    EuRange instrumentRange,
    Map<String, String> stateLabels,
    String definition) {

  public SensorDefinition {
    paths = paths == null ? List.of() : List.copyOf(paths);
    accessLevel = accessLevel == null ? List.of() : List.copyOf(accessLevel);
    arrayDimensions = arrayDimensions == null ? null : List.copyOf(arrayDimensions);
    userAccessLevel = userAccessLevel == null ? null : List.copyOf(userAccessLevel);
    stateLabels = stateLabels == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(stateLabels));
  }

  /** A definition without onboarding attributes. */
  public SensorDefinition(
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
    this(nodeId, browseName, displayName, paths, dataType, dataTypeId, valueKind, typeDefinition, typeDefinitionId,
        engineeringUnits, euRange, accessLevel, description, detectionRule, detectionReason,
        null, null, null, null, null, null, null, null);
  }

  /** The same sensor with another detection reason. */
  public SensorDefinition withDetectionReason(String reason) {
    return new SensorDefinition(nodeId, browseName, displayName, paths, dataType, dataTypeId, valueKind, typeDefinition,
        typeDefinitionId, engineeringUnits, euRange, accessLevel, description, detectionRule, reason,
        valueRank, arrayDimensions, userAccessLevel, minimumSamplingInterval, historizing, instrumentRange, stateLabels,
        definition);
  }

  /** The same sensor with these AccessLevel and UserAccessLevel flags. */
  public SensorDefinition withAccessLevels(List<String> access, List<String> userAccess) {
    return new SensorDefinition(nodeId, browseName, displayName, paths, dataType, dataTypeId, valueKind, typeDefinition,
        typeDefinitionId, engineeringUnits, euRange, access, description, detectionRule, detectionReason,
        valueRank, arrayDimensions, userAccess, minimumSamplingInterval, historizing, instrumentRange, stateLabels,
        definition);
  }

  /**
   * The same sensor with the names, browse path, type and description that browsing found for its
   * node; the value's attributes (DataType, access levels, ...) are kept.
   */
  public SensorDefinition withNode(NodeSummary node) {
    return new SensorDefinition(nodeId, node.browseName(), node.displayName(),
        node.path() == null ? paths : List.of(node.path()), dataType, dataTypeId, valueKind, node.typeDefinition(),
        node.typeDefinitionId(), engineeringUnits, euRange, accessLevel, node.description(), detectionRule,
        detectionReason, valueRank, arrayDimensions, userAccessLevel, minimumSamplingInterval, historizing,
        instrumentRange, stateLabels, definition);
  }

  /**
   * Whether the two differ in anything but their onboarding attributes: those are kept up to date,
   * but a change of them alone is no reason to tell the subscription, handlers and pages.
   */
  public boolean differsInUse(SensorDefinition other) {
    return !withoutOnboardingAttributes().equals(other.withoutOnboardingAttributes());
  }

  private SensorDefinition withoutOnboardingAttributes() {
    return new SensorDefinition(nodeId, browseName, displayName, paths, dataType, dataTypeId, valueKind, typeDefinition,
        typeDefinitionId, engineeringUnits, euRange, accessLevel, description, detectionRule, detectionReason);
  }

  /** The IdType of the NodeId: Numeric, String, Guid or Opaque. */
  @JsonProperty(value = "identifierType", access = JsonProperty.Access.READ_ONLY)
  public String identifierType() {
    return IdentifierTypes.of(nodeId);
  }

  /** Display name of the engineering unit, or null. */
  public String unit() {
    return engineeringUnits == null ? null : engineeringUnits.displayName();
  }
}
