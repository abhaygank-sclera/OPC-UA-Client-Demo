package com.example.opcuademo.client.discovery;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectType;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.util.Tree;

/**
 * Reads the server's ObjectType hierarchy one level at a time, many types per request.
 *
 * <p>The device list is final only when this tree is in. Milo's own builder sends one more Read for
 * every type that has subtypes; on a remote server each request costs a round trip (the sample
 * server: 306 types, 67 of them with subtypes, 9 levels, about 0.3 s per request).
 */
public final class ObjectTypeTreeReader {

  /** No limit of ours; the server's applies, and the rest comes with BrowseNext. */
  private static final int ALL_REFERENCES = 0;

  private record Type(QualifiedName browseName, NodeId nodeId, Boolean isAbstract) implements ObjectType {
    @Override
    public QualifiedName getBrowseName() {
      return browseName;
    }

    @Override
    public NodeId getNodeId() {
      return nodeId;
    }
  }

  /** @param supertype null for BaseObjectType */
  private record Found(QualifiedName browseName, NodeId supertype) {}

  private ObjectTypeTreeReader() {}

  /**
   * @param nodesPerBrowse types per Browse request
   * @param nodesPerRead attributes per Read request
   * @throws UaException if a request fails, or the session was replaced meanwhile: the namespace
   *     indexes of the types already read may be others then
   */
  public static ObjectTypeTree read(OpcUaClient client, int nodesPerBrowse, int nodesPerRead) throws UaException {
    NodeId session = client.getSession().getSessionId();
    NamespaceTable namespaces = client.readNamespaceTable();

    Map<NodeId, Found> found = new LinkedHashMap<>(); // a supertype always before its subtypes
    found.put(NodeIds.BaseObjectType, new Found(new QualifiedName(0, "BaseObjectType"), null));
    List<NodeId> level = List.of(NodeIds.BaseObjectType);
    while (!level.isEmpty()) {
      List<NodeId> parents = level;
      List<AddressSpaceBrowser.Outcome> outcomes = inBatches(parents, nodesPerBrowse, batch -> AddressSpaceBrowser.browseAll(
          client, batch.stream().map(ObjectTypeTreeReader::subtypes).toList(), ALL_REFERENCES, new AddressSpaceBrowser.Counters()));
      List<NodeId> next = new ArrayList<>();
      for (int i = 0; i < parents.size(); i++) {
        for (ReferenceDescription reference : outcomes.get(i).references()) {
          NodeId type = reference.getNodeId().toNodeId(namespaces).orElse(null); // null: on another server
          if (type != null && found.putIfAbsent(type, new Found(reference.getBrowseName(), parents.get(i))) == null) {
            next.add(type);
          }
        }
      }
      level = next;
    }

    List<NodeId> ids = List.copyOf(found.keySet());
    List<DataValue> isAbstract = inBatches(ids, nodesPerRead, batch -> List.of(client.read(0, TimestampsToReturn.Neither,
        batch.stream().map(ObjectTypeTreeReader::isAbstract).toList()).getResults()));

    if (!session.equals(client.getSession().getSessionId())) {
      throw new UaException(StatusCodes.Bad_SessionClosed, "the session was replaced while the ObjectTypes were read");
    }

    Map<NodeId, Tree<ObjectType>> trees = new HashMap<>();
    for (int i = 0; i < ids.size(); i++) {
      NodeId id = ids.get(i);
      Found f = found.get(id);
      Type type = new Type(f.browseName(), id, Boolean.TRUE.equals(isAbstract.get(i).getValue().getValue()));
      trees.put(id, f.supertype() == null ? new Tree<>(null, type) : trees.get(f.supertype()).addChild(type));
    }
    return new ObjectTypeTree(trees.get(NodeIds.BaseObjectType));
  }

  private static BrowseDescription subtypes(NodeId type) {
    return new BrowseDescription(type, BrowseDirection.Forward, NodeIds.HasSubtype, true,
        uint(NodeClass.ObjectType.getValue()), uint(BrowseResultMask.All.getValue()));
  }

  private static ReadValueId isAbstract(NodeId type) {
    return new ReadValueId(type, AttributeId.IsAbstract.uid(), null, QualifiedName.NULL_VALUE);
  }

  @FunctionalInterface
  private interface Request<R> {
    List<R> send(List<NodeId> batch) throws UaException;
  }

  /**
   * One result per node. A server that finds a batch too large (some have a limit without saying so)
   * is asked for one node at a time from there on.
   */
  private static <R> List<R> inBatches(List<NodeId> nodes, int size, Request<R> request) throws UaException {
    List<R> results = new ArrayList<>(nodes.size());
    int batchSize = size;
    while (results.size() < nodes.size()) {
      List<NodeId> batch = nodes.subList(results.size(), Math.min(nodes.size(), results.size() + batchSize));
      try {
        List<R> answer = request.send(batch);
        if (answer.size() != batch.size()) {
          throw new UaException(StatusCodes.Bad_UnexpectedError, answer.size() + " results for " + batch.size() + " nodes");
        }
        results.addAll(answer);
      } catch (UaException e) {
        if (batch.size() == 1 || e.getStatusCode().value() != StatusCodes.Bad_TooManyOperations) {
          throw e;
        }
        batchSize = 1;
      }
    }
    return results;
  }
}
