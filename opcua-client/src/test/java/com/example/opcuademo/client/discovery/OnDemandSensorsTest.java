package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Variables claimed before discovery has browsed them, as when VDMS pushes its configurations right
 * after the client started. They are properties (the values of the sample server's controllers), so
 * discovery never chooses them and the definition made on demand is the only one they get.
 */
class OnDemandSensorsTest {

  private static final String NS = "nsu=http://opcfoundation.org/UA/Boiler/;";
  private static final String FOLDER = NS + "i=1273";
  private static final String SET_POINT = NS + "i=1275";

  private final List<SensorsChangedEvent> published = new ArrayList<>();
  private final OpcUaMetrics metrics = new OpcUaMetrics(new SimpleMeterRegistry());
  private final SensorRegistry registry =
      new SensorRegistry(event -> published.add((SensorsChangedEvent) event), metrics);
  private final NodeRegistry nodes = new NodeRegistry(metrics);
  /** No reader: {@code definition} and {@code named} do not read. */
  private final OnDemandSensors onDemand = new OnDemandSensors(registry, nodes, null);

  private static final List<NodeSummary> INVENTORY = List.of(
      new NodeSummary(FOLDER, "4:FCX001", "FCX001", "Object", "Objects/Boilers/Boiler #1/FCX001", null, List.of(),
          "HasComponent", "FlowControllerType", null, List.of()),
      new NodeSummary(SET_POINT, "4:SetPoint", "SetPoint", "Variable", "Objects/Boilers/Boiler #1/FCX001/SetPoint",
          FOLDER, List.of(FOLDER), "HasProperty", "PropertyType", null, List.of()));

  private static DataValueDto value(double v) {
    return new DataValueDto(SET_POINT, v, "Double", null, null, null, null);
  }

  @Test
  void aVariableClaimedBeforeDiscoveryGetsItsNamesWhenDiscoveryEnds() {
    SensorDefinition early = onDemand.definition(SET_POINT, value(1.5), "onboarded in VDMS");
    registry.acquire("vdms:cfg", List.of(early));
    assertThat(early.browseName()).as("not browsed yet: named by its NodeId").isEqualTo(SET_POINT);
    assertThat(early.paths()).isEmpty();
    published.clear();

    nodes.replaceAll(INVENTORY); // the discovery run ends
    onDemand.nameFromInventory();

    SensorDefinition named = registry.get(SET_POINT).orElseThrow();
    assertThat(named.browseName()).isEqualTo("4:SetPoint");
    assertThat(named.displayName()).isEqualTo("SetPoint");
    assertThat(named.paths()).containsExactly("Objects/Boilers/Boiler #1/FCX001/SetPoint");
    assertThat(named.typeDefinition()).isEqualTo("PropertyType");
    assertThat(named.dataType()).as("what the read found is kept").isEqualTo("Double");
    assertThat(registry.acquiredBy("vdms:cfg")).as("still claimed by VDMS").containsExactly(SET_POINT);
    assertThat(registry.claimed()).containsExactly(named);
    assertThat(published).singleElement().satisfies(e -> {
      assertThat(e.getTrigger()).isEqualTo(SensorRegistry.ON_DEMAND_TRIGGER);
      assertThat(e.getChanged()).containsExactly(SET_POINT);
      assertThat(e.getAdded()).isEmpty();
      assertThat(e.getRemoved()).isEmpty();
    });

    published.clear();
    onDemand.nameFromInventory();
    assertThat(published).as("the next rescan finds nothing to rename").isEmpty();
  }

  @Test
  void discoveryDefinitionsAndNodesNotBrowsedAreLeftAsTheyAre() {
    SensorDefinition notBrowsed = onDemand.definition(NS + "i=9999", value(2), "onboarded in VDMS");
    nodes.replaceAll(INVENTORY);
    SensorDefinition discovered = new SensorDefinition(SET_POINT, "4:SetPoint", "Set point", List.of("Objects/Other/SetPoint"),
        "Double", "i=11", null, "PropertyType", "i=68", null, null, List.of(), null,
        DetectionRule.ANY_VARIABLE, "discovered");

    assertThat(onDemand.named(notBrowsed)).as("not in the inventory").isSameAs(notBrowsed);
    assertThat(onDemand.named(discovered)).as("discovery's own definition").isSameAs(discovered);
  }
}
