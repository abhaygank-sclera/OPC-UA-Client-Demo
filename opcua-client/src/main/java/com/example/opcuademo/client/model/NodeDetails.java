package com.example.opcuademo.client.model;

import java.util.List;

/**
 * Everything the client knows about one node: the attributes read from the server just now (only
 * those its NodeClass defines), and, if discovery found it, where and whether it is monitored.
 *
 * @param attributes the node's attributes in AttributeId order
 * @param value the Value attribute with status and timestamps (Variables and VariableTypes only)
 * @param discovered the discovery record, or null when the node is outside the browse roots
 * @param monitored true when a MonitoredItem delivers this node's value
 * @param monitoring the MonitoredItem state
 */
public record NodeDetails(
    String nodeId,
    String nodeClass,
    String browseName,
    String displayName,
    List<AttributeInfo> attributes,
    DataValueDto value,
    NodeSummary discovered,
    boolean monitored,
    MonitoringInfo monitoring) {

  public NodeDetails {
    attributes = attributes == null ? List.of() : List.copyOf(attributes);
  }

  /** The same details with discovery and monitoring information added. */
  public NodeDetails with(NodeSummary discovered, boolean monitored, MonitoringInfo monitoring) {
    return new NodeDetails(nodeId, nodeClass, browseName, displayName, attributes, value, discovered, monitored, monitoring);
  }
}
