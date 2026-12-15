package com.example.opcuademo.client.model;

import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;

/** The IdType of a NodeId, for the records that carry one as text. */
final class IdentifierTypes {

  private IdentifierTypes() {}

  /**
   * {@code Numeric} ({@code i=}), {@code String} ({@code s=}), {@code Guid} ({@code g=}) or
   * {@code Opaque} ({@code b=}); null if {@code nodeId} is not a NodeId.
   */
  static String of(String nodeId) {
    if (nodeId == null || nodeId.isBlank()) {
      return null;
    }
    try {
      return ExpandedNodeId.parse(nodeId.trim()).getType().name();
    } catch (RuntimeException e) {
      return null;
    }
  }
}
