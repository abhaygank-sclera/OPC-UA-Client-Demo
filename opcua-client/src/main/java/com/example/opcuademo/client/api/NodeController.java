package com.example.opcuademo.client.api;

import com.example.opcuademo.client.discovery.NodeAttributeReader;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.NodeDetails;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.ReferenceInfo;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Nodes of any NodeClass, independent of what the server represents. {@code {nodeId}} is the
 * URL-encoded NodeId in any accepted form ({@code nsu=...;s=...}, {@code ns=3;i=1001}, {@code i=2253}).
 */
@RestController
@RequestMapping("/api/nodes")
@Validated
@Tag(name = "Nodes", description = "Inventory of discovered nodes; attributes and references of any node")
public class NodeController {

  /** A discovered node and whether a MonitoredItem delivers its value. */
  public record NodeListItem(@JsonUnwrapped NodeSummary node, boolean monitored) {}

  /**
   * @param total nodes in the inventory
   * @param matched nodes matching the filters (at most {@code limit} of them are listed)
   * @param byClass the inventory counted per NodeClass
   * @param discoveredAt when the inventory was last replaced by discovery
   */
  public record NodeInventory(int total, int matched, Map<String, Integer> byClass, Instant discoveredAt, List<NodeListItem> nodes) {}

  private final NodeRegistry nodes;
  private final SensorRegistry monitoredVariables;
  private final NodeAttributeReader reader;
  private final SensorSubscriptionService subscription;

  public NodeController(
      NodeRegistry nodes, SensorRegistry monitoredVariables, NodeAttributeReader reader, SensorSubscriptionService subscription) {
    this.nodes = nodes;
    this.monitoredVariables = monitoredVariables;
    this.reader = reader;
    this.subscription = subscription;
  }

  @GetMapping
  @Operation(
      summary = "Every node discovery found below the browse roots, of any NodeClass",
      description = "Objects, Variables (including properties), Methods and Views, whether or not they are monitored.")
  public NodeInventory inventory(
      @Parameter(description = "only this NodeClass, e.g. Variable, Object or Method") @RequestParam(required = false) String nodeClass,
      @Parameter(description = "text contained in the name, browse path or NodeId (case ignored)") @RequestParam(required = false) String q,
      @Parameter(description = "true: only monitored nodes; false: only nodes that are not monitored") @RequestParam(required = false) Boolean monitored,
      @RequestParam(defaultValue = "1000") @Min(1) @Max(100000) int limit) {
    Predicate<NodeSummary> filter = n -> nodeClass == null || nodeClass.equalsIgnoreCase(n.nodeClass());
    if (q != null && !q.isBlank()) {
      String needle = q.toLowerCase(Locale.ROOT);
      filter = filter.and(n -> contains(n.displayName(), needle) || contains(n.path(), needle) || contains(n.nodeId(), needle));
    }
    if (monitored != null) {
      filter = filter.and(n -> monitoredVariables.contains(n.nodeId()) == monitored);
    }
    List<NodeSummary> matching = nodes.all().stream().filter(filter).toList();
    List<NodeListItem> listed = matching.stream()
        .limit(limit)
        .map(n -> new NodeListItem(n, monitoredVariables.contains(n.nodeId())))
        .toList();
    return new NodeInventory(nodes.size(), matching.size(), nodes.countByClass(), nodes.updatedAt(), listed);
  }

  @GetMapping("/{nodeId}")
  @Operation(
      summary = "All attributes of a node, read from the server now",
      description = "Only the attributes its NodeClass defines. Works for any node of the server, discovered or not.")
  public NodeDetails node(@Parameter(description = "URL-encoded NodeId") @PathVariable String nodeId) {
    NodeDetails details = reader.read(nodeId);
    return details.with(
        nodes.get(details.nodeId()).orElse(null),
        monitoredVariables.contains(details.nodeId()),
        subscription.monitoringInfo(details.nodeId()));
  }

  @GetMapping("/{nodeId}/references")
  @Operation(summary = "All references of a node, forward and inverse, of every reference type")
  public List<ReferenceInfo> references(@Parameter(description = "URL-encoded NodeId") @PathVariable String nodeId) {
    return reader.references(nodeId);
  }

  @GetMapping("/{nodeId}/value")
  @Operation(summary = "Read the Value attribute now (Read service, maxAge 0), with status and timestamps")
  public DataValueDto value(@Parameter(description = "URL-encoded NodeId") @PathVariable String nodeId) {
    return reader.readValue(nodeId);
  }

  private static boolean contains(String text, String needle) {
    return text != null && text.toLowerCase(Locale.ROOT).contains(needle);
  }
}
