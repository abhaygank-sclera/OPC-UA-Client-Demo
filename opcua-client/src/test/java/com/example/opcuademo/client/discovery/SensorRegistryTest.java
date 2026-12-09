package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.ValueKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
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
}
