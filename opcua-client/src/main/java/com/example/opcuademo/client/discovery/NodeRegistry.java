package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.NodeSummary;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/**
 * Every node the last discovery run reached below the browse roots, of any NodeClass. This is the
 * client's inventory of the server; which of these nodes are monitored is decided separately (see
 * {@link SensorRegistry}), so a node that cannot be subscribed to is still listed here.
 *
 * <p>Replaced atomically by each discovery run; readers never see a partial inventory.
 */
@Component
public class NodeRegistry {

  private record Snapshot(Map<String, NodeSummary> nodes, Map<String, Integer> byClass, Instant updatedAt) {}

  private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of(), null);

  public NodeRegistry(OpcUaMetrics metrics) {
    metrics.gauge("opcua.nodes.discovered", "Nodes of any NodeClass found by discovery", () -> snapshot.nodes().size());
  }

  /** Replaces the inventory with the nodes of a discovery run. */
  public void replaceAll(Collection<NodeSummary> nodes) {
    Map<String, NodeSummary> next = new LinkedHashMap<>();
    Map<String, Integer> byClass = new TreeMap<>();
    for (NodeSummary node : nodes) {
      if (next.putIfAbsent(node.nodeId(), node) == null) {
        byClass.merge(node.nodeClass() == null ? "Unknown" : node.nodeClass(), 1, Integer::sum);
      }
    }
    snapshot = new Snapshot(Collections.unmodifiableMap(next), Collections.unmodifiableMap(byClass), Instant.now());
  }

  /**
   * Forgets every node, as if no discovery had run: {@link #updatedAt()} is null again until the next
   * run. For a switch to another server, whose nodes are not known yet.
   */
  public void clear() {
    snapshot = new Snapshot(Map.of(), Map.of(), null);
  }

  public List<NodeSummary> all() {
    return List.copyOf(snapshot.nodes().values());
  }

  public Optional<NodeSummary> get(String nodeId) {
    return Optional.ofNullable(snapshot.nodes().get(nodeId));
  }

  public int size() {
    return snapshot.nodes().size();
  }

  /** Number of nodes per NodeClass, e.g. {@code {Method=3, Object=40, Variable=410}}. */
  public Map<String, Integer> countByClass() {
    return snapshot.byClass();
  }

  /** When the inventory was last replaced, or null before the first discovery run. */
  public Instant updatedAt() {
    return snapshot.updatedAt();
  }
}
