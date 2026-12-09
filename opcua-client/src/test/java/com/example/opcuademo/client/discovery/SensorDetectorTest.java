package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.ValueKind;
import java.util.Optional;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SensorDetectorTest {

  private static final String DEFAULT_PATTERN = "(?i)temp|humid|co2|pressure|flow|level|pv|value";
  /** A vendor-specific subtype of AnalogItemType, as e.g. Kepware or a PLC may define. */
  private static final NodeId VENDOR_ANALOG_TYPE = new NodeId(3, uint(5001));

  private final SensorDetector detector = new SensorDetector(false, DEFAULT_PATTERN);
  private final SensorDetector withFallback = new SensorDetector(true, DEFAULT_PATTERN);

  private final TypeHierarchy hierarchy =
      (type, superType) -> type.equals(superType)
          || (type.equals(VENDOR_ANALOG_TYPE) && (superType.equals(NodeIds.AnalogItemType) || superType.equals(NodeIds.DataItemType)))
          || (type.equals(NodeIds.AnalogItemType) && superType.equals(NodeIds.DataItemType))
          || (type.equals(NodeIds.TwoStateDiscreteType) && superType.equals(NodeIds.DataItemType));

  private static VariableCandidate variable(String name, NodeId type, ValueKind kind, boolean readable, String... properties) {
    return new VariableCandidate("nsu=urn:test;s=" + name, name, type, String.valueOf(type), kind, readable, Set.of(properties));
  }

  @Nested
  class TypeDefinitionRule {

    @Test
    void analogItemTypeIsASensor() {
      var result = detector.detect(variable("SupplyTemp", NodeIds.AnalogItemType, ValueKind.NUMERIC, true, "EngineeringUnits", "EURange"), hierarchy);
      assertThat(result).hasValueSatisfying(d -> {
        assertThat(d.rule()).isEqualTo(DetectionRule.TYPE_DEFINITION);
        assertThat(d.reason()).isEqualTo("TypeDefinition is AnalogItemType");
      });
    }

    @Test
    void twoStateDiscreteTypeIsASensor() {
      var result = detector.detect(variable("FanStatus", NodeIds.TwoStateDiscreteType, ValueKind.BOOLEAN, true, "TrueState", "FalseState"), hierarchy);
      assertThat(result).map(SensorDetector.Detection::reason).contains("TypeDefinition is TwoStateDiscreteType");
    }

    @Test
    void otherDataItemTypesAreSensors() {
      assertThat(detector.detect(variable("Mode", NodeIds.MultiStateDiscreteType, ValueKind.NUMERIC, true), hierarchy))
          .map(SensorDetector.Detection::rule).contains(DetectionRule.TYPE_DEFINITION);
      assertThat(detector.detect(variable("Flow", NodeIds.AnalogUnitType, ValueKind.NUMERIC, true), hierarchy))
          .map(SensorDetector.Detection::rule).contains(DetectionRule.TYPE_DEFINITION);
      assertThat(detector.detect(variable("Generic", NodeIds.DataItemType, ValueKind.NUMERIC, true), hierarchy))
          .map(SensorDetector.Detection::reason).contains("TypeDefinition is DataItemType");
    }

    @Test
    void subtypeOfAnalogItemTypeIsRecognisedThroughTheHierarchy() {
      var result = detector.detect(variable("VendorTemp", VENDOR_ANALOG_TYPE, ValueKind.NUMERIC, true), hierarchy);
      assertThat(result).map(SensorDetector.Detection::reason).hasValueSatisfying(r -> assertThat(r).contains("subtype of AnalogItemType"));
    }

    @Test
    void subtypeIsNotRecognisedWithoutTheHierarchy() {
      var result = detector.detect(variable("VendorTemp", VENDOR_ANALOG_TYPE, ValueKind.NUMERIC, true), TypeHierarchy.equalityOnly());
      assertThat(result).isEmpty();
    }
  }

  @Nested
  class EngineeringPropertyRule {

    @Test
    void baseDataVariableWithEngineeringUnitsIsASensor() {
      var result = detector.detect(variable("Value", NodeIds.BaseDataVariableType, ValueKind.NUMERIC, true, "EngineeringUnits"), hierarchy);
      assertThat(result).hasValueSatisfying(d -> {
        assertThat(d.rule()).isEqualTo(DetectionRule.ENGINEERING_PROPERTY);
        assertThat(d.reason()).isEqualTo("Has an EngineeringUnits property");
      });
    }

    @Test
    void euRangeAloneIsEnough() {
      var result = detector.detect(variable("Level", NodeIds.BaseDataVariableType, ValueKind.NUMERIC, true, "EURange"), hierarchy);
      assertThat(result).map(SensorDetector.Detection::reason).contains("Has an EURange property");
    }

    @Test
    void otherPropertiesDoNotMakeASensor() {
      var result = detector.detect(variable("Setpoint", NodeIds.BaseDataVariableType, ValueKind.NUMERIC, true, "Description", "NodeVersion"), hierarchy);
      assertThat(result).isEmpty();
    }
  }

  @Nested
  class Negatives {

    @Test
    void writableSetpointIsNotASensor() {
      VariableCandidate setpoint = variable("Setpoint", NodeIds.BaseDataVariableType, ValueKind.NUMERIC, true);
      assertThat(detector.detect(setpoint, hierarchy)).isEmpty();
      assertThat(withFallback.detect(setpoint, hierarchy)).as("name does not match the fallback pattern").isEmpty();
    }

    @Test
    void pollRateIsNotASensor() {
      VariableCandidate pollRate = variable("PollRate", NodeIds.BaseDataVariableType, ValueKind.NUMERIC, true);
      assertThat(detector.detect(pollRate, hierarchy)).isEmpty();
      assertThat(withFallback.detect(pollRate, hierarchy)).isEmpty();
    }

    @Test
    void siteNameIsNotASensor() {
      VariableCandidate siteName = variable("SiteName", NodeIds.BaseDataVariableType, ValueKind.STRING, true);
      assertThat(detector.detect(siteName, hierarchy)).isEmpty();
      assertThat(withFallback.detect(siteName, hierarchy)).isEmpty();
    }

    @Test
    void variableWithoutTypeDefinitionIsNotASensor() {
      assertThat(detector.detect(variable("Unknown", null, ValueKind.NUMERIC, true), hierarchy)).isEmpty();
      assertThat(detector.detect(variable("Unknown", NodeId.NULL_VALUE, ValueKind.NUMERIC, true), hierarchy)).isEmpty();
    }
  }

  @Nested
  class FallbackHeuristic {

    @ParameterizedTest
    @ValueSource(strings = {"BoilerPressure", "TEMP_1", "zone_humidity", "CO2ppm", "FlowRate", "TankLevel", "PV", "Value"})
    void numericVariableWithMatchingNameIsASensorWhenEnabled(String name) {
      VariableCandidate candidate = variable(name, NodeIds.BaseDataVariableType, ValueKind.NUMERIC, true);
      assertThat(withFallback.detect(candidate, hierarchy)).map(SensorDetector.Detection::rule).contains(DetectionRule.NAME_HEURISTIC);
      assertThat(detector.detect(candidate, hierarchy)).as("fallback is off by default").isEmpty();
    }

    @Test
    void booleanVariableQualifies() {
      VariableCandidate candidate = variable("HighLevelAlarm", NodeIds.BaseDataVariableType, ValueKind.BOOLEAN, true);
      assertThat(withFallback.detect(candidate, hierarchy)).isPresent();
    }

    @Test
    void stringVariableDoesNotQualify() {
      VariableCandidate candidate = variable("TemperatureLabel", NodeIds.BaseDataVariableType, ValueKind.STRING, true);
      assertThat(withFallback.detect(candidate, hierarchy)).isEmpty();
    }

    @Test
    void unreadableVariableDoesNotQualify() {
      VariableCandidate candidate = variable("Temperature", NodeIds.BaseDataVariableType, ValueKind.NUMERIC, false);
      assertThat(withFallback.detect(candidate, hierarchy)).isEmpty();
    }

    @Test
    void typeRuleWinsOverFallback() {
      Optional<SensorDetector.Detection> result =
          withFallback.detect(variable("Temperature", NodeIds.AnalogItemType, ValueKind.NUMERIC, true), hierarchy);
      assertThat(result).map(SensorDetector.Detection::rule).contains(DetectionRule.TYPE_DEFINITION);
    }
  }

  @Nested
  class AnyVariableRule {

    private final SensorDetector includeAll = new SensorDetector(false, DEFAULT_PATTERN, true);

    @ParameterizedTest
    @ValueSource(strings = {"NUMERIC", "BOOLEAN", "STRING", "OTHER"})
    void everyReadableVariableQualifiesWhateverItsNameOrDataType(ValueKind kind) {
      VariableCandidate candidate = variable("Test", NodeIds.BaseDataVariableType, kind, true);
      assertThat(includeAll.detect(candidate, hierarchy)).map(SensorDetector.Detection::rule).contains(DetectionRule.ANY_VARIABLE);
      assertThat(detector.detect(candidate, hierarchy)).as("off by default").isEmpty();
    }

    @Test
    void unreadableVariableStillDoesNotQualify() {
      assertThat(includeAll.detect(variable("WriteOnly", NodeIds.BaseDataVariableType, ValueKind.NUMERIC, false), hierarchy)).isEmpty();
    }

    @Test
    void specificRulesStillWinSoTheReasonStaysInformative() {
      assertThat(includeAll.detect(variable("SupplyTemp", NodeIds.AnalogItemType, ValueKind.NUMERIC, true), hierarchy))
          .map(SensorDetector.Detection::rule).contains(DetectionRule.TYPE_DEFINITION);
      assertThat(includeAll.detect(variable("Value", NodeIds.BaseDataVariableType, ValueKind.NUMERIC, true, "EngineeringUnits"), hierarchy))
          .map(SensorDetector.Detection::rule).contains(DetectionRule.ENGINEERING_PROPERTY);
    }
  }
}
