package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.NodeSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

class NodeRegistryTest {

  private final NodeRegistry registry = new NodeRegistry(new OpcUaMetrics(new SimpleMeterRegistry()));

  private static NodeSummary node(String id, String nodeClass) {
    return new NodeSummary(id, "2:" + id, id, nodeClass, "Objects/" + id, "i=85", null, "Organizes", null, null, null);
  }

  @Test
  void keepsEveryNodeClassAndCountsThem() {
    registry.replaceAll(List.of(node("a", "Object"), node("b", "Variable"), node("c", "Variable"), node("d", "Method")));

    assertThat(registry.size()).isEqualTo(4);
    assertThat(registry.countByClass()).containsEntry("Object", 1).containsEntry("Variable", 2).containsEntry("Method", 1);
    assertThat(registry.get("d")).map(NodeSummary::nodeClass).contains("Method");
    assertThat(registry.updatedAt()).isNotNull();
  }

  @Test
  void aNodeReachedTwiceIsListedOnceAndAReplacementForgetsRemovedNodes() {
    registry.replaceAll(List.of(node("a", "Object"), node("a", "Object"), node("b", "Variable")));
    assertThat(registry.all()).extracting(NodeSummary::nodeId).containsExactly("a", "b");

    registry.replaceAll(List.of(node("b", "Variable")));
    assertThat(registry.get("a")).isEmpty();
    assertThat(registry.countByClass()).containsOnlyKeys("Variable");
  }

  @Test
  void clearedItIsAsBeforeTheFirstDiscoveryRun() {
    registry.replaceAll(List.of(node("a", "Object")));

    registry.clear();

    assertThat(registry.size()).isZero();
    assertThat(registry.countByClass()).isEmpty();
    assertThat(registry.updatedAt()).as("not discovered yet, unlike an empty run").isNull();
  }
}
