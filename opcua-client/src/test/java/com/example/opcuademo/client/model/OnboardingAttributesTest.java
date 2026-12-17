package com.example.opcuademo.client.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The onboarding attributes of {@link SensorDefinition} and {@link NodeSummary}. */
class OnboardingAttributesTest {

  /** Fails on unknown properties, stricter than the application's mapper. */
  private final ObjectMapper mapper = JsonMapper.builder().build();

  private static SensorDefinition sensor() {
    return new SensorDefinition("nsu=urn:test;s=A", "2:A", "A", List.of("Objects/A"), "Double", "i=11",
        ValueKind.NUMERIC, "AnalogItemType", "i=2368", new EngineeringUnitsInfo("°C", "degree Celsius", 4408,
            "http://www.opcfoundation.org/UA/units/un/cefact"),
        new EuRange(0.0, 50.0), List.of("CurrentRead"), "Supply temperature", DetectionRule.TYPE_DEFINITION, "AnalogItemType");
  }

  private static SensorDefinition withOnboardingAttributes(SensorDefinition s) {
    return new SensorDefinition(s.nodeId(), s.browseName(), s.displayName(), s.paths(), s.dataType(), s.dataTypeId(),
        s.valueKind(), s.typeDefinition(), s.typeDefinitionId(), s.engineeringUnits(), s.euRange(), s.accessLevel(),
        s.description(), s.detectionRule(), s.detectionReason(),
        -1, null, List.of("CurrentRead"), 100.0, true, new EuRange(-100.0, 200.0),
        Map.of("true", "Running", "false", "Stopped"), "From the fan relay");
  }

  @Test
  void aDefinitionMadeTheOldWayHasNoOnboardingAttributes() {
    SensorDefinition s = sensor();

    assertThat(s.valueRank()).isNull();
    assertThat(s.arrayDimensions()).isNull();
    assertThat(s.userAccessLevel()).isNull();
    assertThat(s.minimumSamplingInterval()).isNull();
    assertThat(s.historizing()).isNull();
    assertThat(s.instrumentRange()).isNull();
    assertThat(s.stateLabels()).isNull();
    assertThat(s.definition()).isNull();
    assertThat(s.withDetectionReason("other").detectionReason()).isEqualTo("other");
    assertThat(withOnboardingAttributes(s).withDetectionReason("other").historizing()).isTrue();
    assertThat(withOnboardingAttributes(s).withDetectionReason("other").stateLabels()).containsEntry("true", "Running");
    assertThat(withOnboardingAttributes(s).withAccessLevels(List.of(), List.of()).definition()).isEqualTo("From the fan relay");
  }

  @Test
  void onlyAttributesTheClientUsesCountAsADifference() {
    SensorDefinition s = sensor();

    assertThat(s.differsInUse(withOnboardingAttributes(s))).isFalse();
    assertThat(withOnboardingAttributes(s).differsInUse(s)).isFalse();
    assertThat(s.differsInUse(s.withDetectionReason("other"))).isTrue();
    assertThat(s).isNotEqualTo(withOnboardingAttributes(s));
  }

  @Test
  void theIdentifierTypeFollowsTheNodeId() {
    assertThat(new NodeSummary("i=85", "0:Objects", "Objects", "Object", "Objects", null, null, null,
        "FolderType", "i=61", null).identifierType()).isEqualTo("Numeric");
    assertThat(sensor().identifierType()).isEqualTo("String");
    assertThat(IdentifierTypes.of("nsu=urn:test;g=09087e75-8e5e-499b-954f-f2a9603db28a")).isEqualTo("Guid");
    assertThat(IdentifierTypes.of("ns=1;b=M/RbKBsRVkePCePcx24oRA==")).isEqualTo("Opaque");
    assertThat(IdentifierTypes.of("not a node id")).isNull();
    assertThat(IdentifierTypes.of(null)).isNull();
  }

  @Test
  void aNodeMadeTheOldWayHasNoOnboardingAttributes() {
    NodeSummary node = new NodeSummary("nsu=urn:test;s=Pump", "2:Pump", "Pump", "Object", "Objects/Pump",
        "i=85", null, "Organizes", "BaseObjectType", "i=58", null);

    assertThat(node.description()).isNull();
    assertThat(node.eventNotifier()).isNull();
    assertThat(node.inputArguments()).isEmpty();
    assertThat(node.outputArguments()).isEmpty();
  }

  @Test
  void theJsonCarriesTheOnboardingAttributesAndTheIdentifierType() throws Exception {
    SensorDefinition s = withOnboardingAttributes(sensor());

    ObjectNode json = mapper.valueToTree(s);

    assertThat(json.get("identifierType").asText()).isEqualTo("String");
    assertThat(json.get("historizing").asBoolean()).isTrue();
    assertThat(json.get("instrumentRange").get("high").asDouble()).isEqualTo(200.0);
    assertThat(json.get("stateLabels").get("false").asText()).isEqualTo("Stopped");
    assertThat(mapper.treeToValue(json, SensorDefinition.class)).as("identifierType is ignored when read").isEqualTo(s);
  }

  /** The discovery cache of an older version has none of the new fields and still loads. */
  @Test
  void aCacheEntryWithoutTheOnboardingAttributesStillLoads() throws Exception {
    ObjectNode json = mapper.valueToTree(sensor());
    json.remove(List.of("identifierType", "valueRank", "arrayDimensions", "userAccessLevel",
        "minimumSamplingInterval", "historizing", "instrumentRange", "stateLabels", "definition"));

    assertThat(mapper.treeToValue(json, SensorDefinition.class)).isEqualTo(sensor());
  }

  @Test
  void methodArgumentsAreListedInTheNodeJson() {
    MethodArgument setpoint = new MethodArgument("Setpoint", "Double", "i=11", -1, null, "New setpoint");
    NodeSummary method = new NodeSummary("nsu=urn:test;s=Pump/Start", "2:Start", "Start", "Method", "Objects/Pump/Start",
        "nsu=urn:test;s=Pump", null, "HasComponent", null, null, null, "Starts the pump", null,
        List.of(setpoint), List.of());

    ObjectNode json = mapper.valueToTree(method);

    assertThat(json.get("inputArguments").get(0).get("name").asText()).isEqualTo("Setpoint");
    assertThat(json.get("outputArguments")).isEmpty();
    assertThat(json.get("description").asText()).isEqualTo("Starts the pump");
  }
}
