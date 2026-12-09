package com.example.opcuademo.client.discovery;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.NodeIdMapper;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.connection.OpcUaServiceException;
import com.example.opcuademo.client.model.BrowseEntry;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** One-level browsing for the address-space tree of the web page ({@code GET /api/browse}). */
@Service
public class AddressSpaceExplorer {

  private static final Logger log = LoggerFactory.getLogger(AddressSpaceExplorer.class);

  private final OpcUaConnectionManager connection;
  private final SensorRegistry registry;
  private final OpcUaClientProperties.Discovery config;

  public AddressSpaceExplorer(OpcUaConnectionManager connection, SensorRegistry registry, OpcUaClientProperties props) {
    this.connection = connection;
    this.registry = registry;
    this.config = props.discovery();
  }

  /**
   * The hierarchical children of a node (forward HierarchicalReferences of every node class), with
   * a flag telling whether each child has children of its own.
   *
   * <p>The flag is found with a second Browse of all children with {@code
   * requestedMaxReferencesPerNode = 1}; any continuation points of that probe are released at once
   * with {@code BrowseNext(releaseContinuationPoints=true)}, as the server keeps them otherwise.
   *
   * @param nodeId NodeId in any accepted form ({@code i=85}, {@code ns=2;s=...}, {@code nsu=...;s=...})
   * @throws IllegalArgumentException if the NodeId cannot be parsed or its namespace is unknown
   */
  public List<BrowseEntry> browse(String nodeId) {
    OpcUaClient client = connection.requireClient();
    NamespaceTable namespaces = client.getNamespaceTable();
    NodeId parent = NodeIdMapper.toNodeId(nodeId, namespaces);
    try {
      List<ReferenceDescription> references =
          AddressSpaceBrowser.browseAll(client, List.of(children(parent)), config.maxReferencesPerNode(),
              new AddressSpaceBrowser.Counters()).get(0).references();

      List<NodeId> childIds = new ArrayList<>();
      for (ReferenceDescription reference : references) {
        childIds.add(reference.getNodeId().toNodeId(namespaces).orElse(null));
      }
      boolean[] hasChildren = probeChildren(client, childIds);

      List<BrowseEntry> entries = new ArrayList<>();
      for (int i = 0; i < references.size(); i++) {
        ReferenceDescription r = references.get(i);
        NodeId child = childIds.get(i);
        String key = child == null ? r.getNodeId().toParseableString() : NodeIdMapper.toExpandedString(child, namespaces);
        NodeId typeDefinition =
            r.getTypeDefinition() == null ? null : r.getTypeDefinition().toNodeId(namespaces).orElse(null);
        entries.add(
            new BrowseEntry(
                key,
                r.getBrowseName() == null ? null : r.getBrowseName().name(),
                r.getDisplayName() == null ? null : r.getDisplayName().text(),
                r.getNodeClass() == null ? null : r.getNodeClass().name(),
                WellKnownNodes.name(r.getReferenceTypeId()),
                typeDefinition == null || typeDefinition.isNull() ? null : WellKnownNodes.name(typeDefinition),
                hasChildren[i],
                registry.contains(key)));
      }
      return entries;
    } catch (UaException e) {
      throw OpcUaServiceException.of("Browse of " + nodeId, e);
    }
  }

  private boolean[] probeChildren(OpcUaClient client, List<NodeId> childIds) throws UaException {
    boolean[] result = new boolean[childIds.size()];
    List<Integer> indexes = new ArrayList<>();
    List<BrowseDescription> probes = new ArrayList<>();
    for (int i = 0; i < childIds.size(); i++) {
      if (childIds.get(i) != null) {
        indexes.add(i);
        probes.add(children(childIds.get(i)));
      }
    }
    for (int from = 0; from < probes.size(); from += config.browseBatchSize()) {
      int to = Math.min(probes.size(), from + config.browseBatchSize());
      BrowseResponse response = client.browse(AddressSpaceBrowser.DEFAULT_VIEW, uint(1), probes.subList(from, to));
      BrowseResult[] results = response.getResults();
      List<ByteString> toRelease = new ArrayList<>();
      for (int i = 0; results != null && i < results.length; i++) {
        BrowseResult r = results[i];
        boolean any = r.getReferences() != null && r.getReferences().length > 0;
        result[indexes.get(from + i)] = any;
        if (r.getContinuationPoint() != null && !r.getContinuationPoint().isNullOrEmpty()) {
          toRelease.add(r.getContinuationPoint());
        }
      }
      if (!toRelease.isEmpty()) {
        try {
          client.browseNext(true, toRelease);
        } catch (UaException e) {
          log.debug("Releasing {} continuation points failed: {}", toRelease.size(), e.getMessage());
        }
      }
    }
    return result;
  }

  private static BrowseDescription children(NodeId nodeId) {
    return new BrowseDescription(
        nodeId,
        BrowseDirection.Forward,
        NodeIds.HierarchicalReferences,
        true,
        uint(0), // all node classes
        uint(BrowseResultMask.All.getValue()));
  }
}
