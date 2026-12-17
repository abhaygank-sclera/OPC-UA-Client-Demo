package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.ValueKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SensorRegistryTest {

  private final List<SensorsChangedEvent> published = new ArrayList<>();
  private final SensorRegistry registry =
      new SensorRegistry(event -> published.add((SensorsChangedEvent) event), new OpcUaMetrics(new SimpleMeterRegistry()));

  private static SensorDefinition sensor(String name, String path) {
    return new SensorDefinition("nsu=urn:test;s=" + name, name, name, List.of(path), "Double", "i=11", ValueKind.NUMERIC,
        "BaseDataVariableType", "i=63", null, null, List.of("CurrentRead"), null, DetectionRule.ANY_VARIABLE, "test");
  }

  @Test
  void reportsAddedRemovedAndChangedSensors() {
    registry.replaceAll(List.of(sensor("A", "Objects/A"), sensor("B", "Objects/B")), "startup");
    assertThat(published).singleElement().satisfies(e -> assertThat(e.getAdded()).hasSize(2));

    SensorRegistry.Diff diff = registry.replaceAll(List.of(sensor("A", "Objects/Moved/A"), sensor("C", "Objects/C")), "rescan");

    assertThat(diff.added()).containsExactly("nsu=urn:test;s=C");
    assertThat(diff.removed()).containsExactly("nsu=urn:test;s=B");
    assertThat(diff.changed()).as("A has a new browse path").containsExactly("nsu=urn:test;s=A");
    assertThat(published).hasSize(2);
    SensorsChangedEvent event = published.get(1);
    assertThat(event.getTrigger()).isEqualTo("rescan");
    assertThat(event.getChanged()).containsExactly("nsu=urn:test;s=A");
    assertThat(event.getSensors()).extracting(SensorDefinition::browseName).containsExactly("A", "C");
    assertThat(registry.size()).isEqualTo(2);
  }

  @Test
  void anUnchangedRescanPublishesNothing() {
    registry.replaceAll(List.of(sensor("A", "Objects/A")), "startup");
    published.clear();

    SensorRegistry.Diff diff = registry.replaceAll(List.of(sensor("A", "Objects/A")), "rescan");

    assertThat(diff.isEmpty()).isTrue();
    assertThat(published).as("no subscription or UI work for a rescan that found nothing new").isEmpty();
  }

  /**
   * A discovery cache from before onboarding attributes were read has none; the first rescan that
   * reads them must not count every sensor as changed.
   */
  @Test
  void onboardingAttributesAloneAreStoredButNotPublished() {
    SensorDefinition cached = sensor("A", "Objects/A");
    registry.replaceAll(List.of(cached), "cache");
    published.clear();
    SensorDefinition read = new SensorDefinition(cached.nodeId(), cached.browseName(), cached.displayName(),
        cached.paths(), cached.dataType(), cached.dataTypeId(), cached.valueKind(), cached.typeDefinition(),
        cached.typeDefinitionId(), cached.engineeringUnits(), cached.euRange(), cached.accessLevel(),
        cached.description(), cached.detectionRule(), cached.detectionReason(),
        -1, null, List.of("CurrentRead"), 100.0, false, null, Map.of("true", "On", "false", "Off"), null);

    SensorRegistry.Diff diff = registry.replaceAll(List.of(read), "rescan");

    assertThat(diff.isEmpty()).isTrue();
    assertThat(published).isEmpty();
    assertThat(registry.get(read.nodeId())).as("kept as found").hasValueSatisfying(s ->
        assertThat(s.minimumSamplingInterval()).isEqualTo(100.0));
  }

  @Test
  void onDemandVariablesAreMonitoredWhileSomeoneNeedsThemAndSurviveRescans() {
    SensorDefinition a = sensor("A", "Objects/A");
    SensorDefinition b = sensor("B", "Objects/B");
    SensorDefinition c = sensor("C", "Objects/C");
    registry.replaceAll(List.of(a), "startup");
    published.clear();

    SensorRegistry.Diff diff = registry.acquire("page-1", List.of(a, b));
    registry.acquire("page-2", List.of(b, c));

    assertThat(diff.added()).as("A is discovered already").containsExactly(b.nodeId());
    assertThat(published).extracting(SensorsChangedEvent::getTrigger).containsOnly(SensorRegistry.ON_DEMAND_TRIGGER);
    assertThat(registry.nodeIds()).containsExactlyInAnyOrder(a.nodeId(), b.nodeId(), c.nodeId());
    assertThat(registry.discoveredSize()).isEqualTo(1);
    assertThat(registry.prioritized()).as("on demand first: a user is looking at them")
        .extracting(SensorDefinition::nodeId).containsExactly(b.nodeId(), c.nodeId(), a.nodeId());

    registry.replaceAll(List.of(), "rescan");
    assertThat(registry.nodeIds()).as("a rescan keeps what pages need, A included")
        .containsExactlyInAnyOrder(a.nodeId(), b.nodeId(), c.nodeId());

    registry.releaseAll("page-1");
    assertThat(registry.nodeIds()).as("B is still needed by page 2").containsExactlyInAnyOrder(b.nodeId(), c.nodeId());
    assertThat(registry.acquiredBy("page-2")).containsExactlyInAnyOrder(b.nodeId(), c.nodeId());

    SensorRegistry.Diff released = registry.release("page-2", List.of(b.nodeId(), c.nodeId()));
    assertThat(released.removed()).containsExactlyInAnyOrder(b.nodeId(), c.nodeId());
    assertThat(registry.size()).isZero();
  }

  @Test
  void aVariableDiscoveryChoosesKeepsItsOwnDefinition() {
    SensorDefinition onDemand = sensor("A", "Objects/A").withDetectionReason("on demand");
    registry.acquire("page", List.of(onDemand));
    SensorDefinition discovered = sensor("A", "Objects/A");

    registry.replaceAll(List.of(discovered), "rescan");
    registry.releaseAll("page");

    assertThat(registry.get(discovered.nodeId())).contains(discovered);
    assertThat(registry.size()).as("still monitored: discovery chose it").isEqualTo(1);
  }

  /** What opcua.subscription.monitor=claimed monitors: only what an owner asked for, with discovery's definition. */
  @Test
  void claimedListsOnlyWhatOwnersAskedFor() {
    SensorDefinition a = sensor("A", "Objects/A");
    SensorDefinition b = sensor("B", "Objects/B");
    registry.replaceAll(List.of(a, b), "startup");
    assertThat(registry.claimed()).isEmpty();

    SensorDefinition bAsAsked = new SensorDefinition(b.nodeId(), "B", "B", List.of(), null, null, null, null, null,
        null, null, List.of(), null, DetectionRule.ON_DEMAND, "asked");
    SensorDefinition extra = sensor("X", "Objects/X");
    registry.acquire("vdms", List.of(bAsAsked, extra));

    assertThat(registry.claimed()).extracting(SensorDefinition::nodeId).containsExactly(b.nodeId(), extra.nodeId());
    assertThat(registry.claimed().get(0)).as("discovery's definition wins").isEqualTo(b);
    assertThat(registry.isClaimed(b.nodeId())).isTrue();
    assertThat(registry.isClaimed(a.nodeId())).isFalse();

    registry.releaseAll("vdms");
    assertThat(registry.claimed()).isEmpty();
    assertThat(registry.contains(b.nodeId())).as("discovered sensors stay known").isTrue();
  }

  /** In claimed mode the claim is what adds the item, so it is announced even though the view is unchanged. */
  @Test
  void claimingAndReleasingADiscoveredSensorIsAnnounced() {
    SensorDefinition a = sensor("A", "Objects/A");
    registry.replaceAll(List.of(a), "startup");
    published.clear();

    registry.acquire("vdms", List.of(a));
    assertThat(published).singleElement().satisfies(e -> {
      assertThat(e.getTrigger()).isEqualTo(SensorRegistry.ON_DEMAND_TRIGGER);
      assertThat(e.getAdded()).isEmpty();
      assertThat(e.getRemoved()).isEmpty();
    });

    registry.acquire("page", List.of(a));
    assertThat(published).as("a second owner changes nothing").hasSize(1);

    registry.release("vdms", List.of(a.nodeId()));
    assertThat(published).as("still claimed by the page").hasSize(1);
    registry.releaseAll("page");
    assertThat(published).hasSize(2);
    assertThat(registry.isClaimed(a.nodeId())).isFalse();
  }
}
