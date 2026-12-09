package com.example.opcuademo.client.connection;

import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;

/**
 * Converts between Milo {@link NodeId}s and their string forms.
 *
 * <p>A NodeId on the wire carries a <em>namespace index</em> ({@code ns=2;s=Foo}). The index is
 * only meaningful together with the server's NamespaceArray and may change when the server restarts
 * or its configuration changes. This application therefore stores NodeIds in the <em>expanded</em>
 * form with the namespace URI ({@code nsu=urn:demo:opcua:sensors;s=Foo}) and resolves the index
 * against the current NamespaceArray whenever it talks to the server. Namespace 0 (the OPC UA
 * namespace) is written without prefix, e.g. {@code i=85}.
 */
public final class NodeIdMapper {

  private NodeIdMapper() {}

  /**
   * Expanded, namespace-URI based string of {@code nodeId}.
   *
   * @throws IllegalArgumentException if the namespace index is not in {@code namespaceTable}
   */
  public static String toExpandedString(NodeId nodeId, NamespaceTable namespaceTable) {
    if (nodeId.getNamespaceIndex().intValue() == 0) {
      return nodeId.toParseableString();
    }
    try {
      return nodeId.expanded(namespaceTable).toParseableString();
    } catch (IllegalStateException e) {
      throw new IllegalArgumentException(
          "Namespace index " + nodeId.getNamespaceIndex() + " of " + nodeId.toParseableString()
              + " is not in the NamespaceArray", e);
    }
  }

  /**
   * Parses {@code text} ({@code nsu=...}, {@code ns=...} or a namespace 0 id such as {@code i=85})
   * and resolves it against {@code namespaceTable}.
   *
   * @throws IllegalArgumentException if the text is not a NodeId, refers to another server, or uses
   *     a namespace URI the server does not know
   */
  public static NodeId toNodeId(String text, NamespaceTable namespaceTable) {
    ExpandedNodeId expanded = parse(text);
    if (!expanded.isLocal()) {
      throw new IllegalArgumentException("NodeId '" + text + "' refers to another server (svr/svu)");
    }
    return expanded
        .toNodeId(namespaceTable)
        .orElseThrow(
            () ->
                new IllegalArgumentException(
                    "Namespace '" + expanded.getNamespaceUri() + "' of NodeId '" + text
                        + "' is not in the server's NamespaceArray"));
  }

  /** Converts any accepted NodeId string to the canonical expanded form. */
  public static String normalize(String text, NamespaceTable namespaceTable) {
    return toExpandedString(toNodeId(text, namespaceTable), namespaceTable);
  }

  /** Expanded string of a reference target, falling back to its raw form if it cannot be resolved. */
  public static String toExpandedString(ExpandedNodeId nodeId, NamespaceTable namespaceTable) {
    return nodeId
        .toNodeId(namespaceTable)
        .map(n -> toExpandedString(n, namespaceTable))
        .orElseGet(nodeId::toParseableString);
  }

  /**
   * Parses a NodeId string without resolving it.
   *
   * @throws IllegalArgumentException if {@code text} is not a valid (Expanded)NodeId
   */
  public static ExpandedNodeId parse(String text) {
    if (text == null || text.isBlank()) {
      throw new IllegalArgumentException("NodeId must not be empty");
    }
    try {
      return ExpandedNodeId.parse(text.trim());
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(
          "Invalid NodeId '" + text + "' (expected e.g. i=85, ns=2;s=Foo or nsu=urn:x;s=Foo)", e);
    }
  }
}
