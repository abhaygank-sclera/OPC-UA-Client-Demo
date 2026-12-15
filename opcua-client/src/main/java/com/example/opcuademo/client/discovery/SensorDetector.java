package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.ValueKind;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;

/**
 * Decides whether a Variable is a sensor, and records which rule matched.
 *
 * <ol>
 *   <li><b>Type definition</b>: the VariableType is AnalogItemType, AnalogUnitType,
 *       TwoStateDiscreteType, MultiStateDiscreteType or DataItemType, or a subtype of one of them.
 *       These are the OPC UA Data Access (Part 8) types for measured values.
 *   <li><b>Engineering properties</b>: the Variable has an EngineeringUnits or EURange property -
 *       typical for gateways that expose plain BaseDataVariables with metadata.
 *   <li><b>Name heuristic</b> (optional, off by default): numeric or boolean DataType, readable, and
 *       the name matches a configurable pattern.
 *   <li><b>Any variable</b> (on by default, {@code opcua.discovery.include-all-variables}): every
 *       readable Variable, whatever its name, type or DataType. Used when everything a server exposes
 *       should be shown, e.g. a simulator whose variables carry no metadata at all. With it on, rules
 *       1 and 2 still record why a Variable is a measurement, and also select measurements the user
 *       may not read.
 * </ol>
 *
 * Pure logic without I/O, so it is unit tested directly.
 */
public final class SensorDetector {

  /** Result of a positive detection. */
  public record Detection(DetectionRule rule, String reason) {}

  private record SensorType(NodeId nodeId, String name) {}

  /** Checked in this order: the specific types first, the generic DataItemType last. */
  private static final List<SensorType> SENSOR_TYPES =
      List.of(
          new SensorType(NodeIds.AnalogItemType, "AnalogItemType"),
          new SensorType(NodeIds.AnalogUnitType, "AnalogUnitType"),
          new SensorType(NodeIds.TwoStateDiscreteType, "TwoStateDiscreteType"),
          new SensorType(NodeIds.MultiStateDiscreteType, "MultiStateDiscreteType"),
          new SensorType(NodeIds.DataItemType, "DataItemType"));

  private final boolean fallbackEnabled;
  private final Pattern namePattern;
  private final boolean includeAllVariables;

  public SensorDetector(boolean fallbackEnabled, String namePattern) {
    this(fallbackEnabled, namePattern, false);
  }

  public SensorDetector(boolean fallbackEnabled, String namePattern, boolean includeAllVariables) {
    this.fallbackEnabled = fallbackEnabled;
    this.namePattern = Pattern.compile(namePattern);
    this.includeAllVariables = includeAllVariables;
  }

  public Optional<Detection> detect(VariableCandidate candidate, TypeHierarchy types) {
    NodeId typeDefinition = candidate.typeDefinition();
    if (typeDefinition != null && typeDefinition.isNotNull()) {
      for (SensorType sensorType : SENSOR_TYPES) {
        if (typeDefinition.equals(sensorType.nodeId())) {
          return Optional.of(new Detection(DetectionRule.TYPE_DEFINITION, "TypeDefinition is " + sensorType.name()));
        }
        if (types.isSameOrSubtypeOf(typeDefinition, sensorType.nodeId())) {
          return Optional.of(
              new Detection(
                  DetectionRule.TYPE_DEFINITION,
                  "TypeDefinition " + candidate.typeDefinitionName() + " is a subtype of " + sensorType.name()));
        }
      }
    }

    if (candidate.propertyNames().contains("EngineeringUnits")) {
      return Optional.of(new Detection(DetectionRule.ENGINEERING_PROPERTY, "Has an EngineeringUnits property"));
    }
    if (candidate.propertyNames().contains("EURange")) {
      return Optional.of(new Detection(DetectionRule.ENGINEERING_PROPERTY, "Has an EURange property"));
    }

    if (fallbackEnabled
        && (candidate.valueKind() == ValueKind.NUMERIC || candidate.valueKind() == ValueKind.BOOLEAN)
        && candidate.readable()
        && candidate.name() != null
        && namePattern.matcher(candidate.name()).find()) {
      return Optional.of(
          new Detection(
              DetectionRule.NAME_HEURISTIC,
              "Fallback: " + candidate.valueKind().name().toLowerCase() + ", readable, name matches '"
                  + namePattern.pattern() + "'"));
    }
    if (includeAllVariables && candidate.readable()) {
      return Optional.of(
          new Detection(
              DetectionRule.ANY_VARIABLE,
              "Readable variable (" + candidate.valueKind().name().toLowerCase() + "), include-all-variables"));
    }
    return Optional.empty();
  }
}
