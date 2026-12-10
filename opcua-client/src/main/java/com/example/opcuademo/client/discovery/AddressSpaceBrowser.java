package com.example.opcuademo.client.discovery;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseNextResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription;

/**
 * Thin wrapper around the Browse and BrowseNext services.
 *
 * <p>A server returns at most {@code maxReferencesPerNode} references per node (and may apply a
 * lower limit of its own). When there are more, the BrowseResult carries a <b>continuation
 * point</b>; the remaining references must be fetched with BrowseNext until no continuation point
 * is returned. Continuation points are a limited server resource, so they are always consumed.
 */
public final class AddressSpaceBrowser {

  /** Browse the whole address space (no View). */
  static final ViewDescription DEFAULT_VIEW = new ViewDescription(NodeId.NULL_VALUE, DateTime.MIN_VALUE, uint(0));

  /** Mutable call counters for statistics. */
  public static final class Counters {
    int browseCalls;
    int browseNextCalls;
  }

  /** Outcome per browsed node. */
  public record Outcome(List<ReferenceDescription> references, StatusCode status) {}

  private AddressSpaceBrowser() {}

  /**
   * Forward HierarchicalReferences (including subtypes) to nodes of every NodeClass, all result
   * fields. Discovery records every node it reaches, so Methods and Views are not filtered out.
   */
  public static BrowseDescription hierarchicalChildren(NodeId nodeId) {
    return new BrowseDescription(
        nodeId,
        BrowseDirection.Forward,
        NodeIds.HierarchicalReferences,
        true,
        uint(0), // all node classes
        uint(BrowseResultMask.All.getValue()));
  }

  /**
   * Forward HasInterface references (OPC UA Part 3 4.10.2): the Interfaces an Object or ObjectType
   * implements. HasInterface is non-hierarchical, so {@link #hierarchicalChildren} does not see it.
   */
  public static BrowseDescription interfacesOf(NodeId nodeId) {
    return new BrowseDescription(
        nodeId,
        BrowseDirection.Forward,
        NodeIds.HasInterface,
        true,
        uint(0),
        uint(BrowseResultMask.All.getValue()));
  }

  /** References of every type in both directions, to nodes of every NodeClass, all result fields. */
  public static BrowseDescription allReferences(NodeId nodeId) {
    return new BrowseDescription(
        nodeId,
        BrowseDirection.Both,
        NodeIds.References,
        true,
        uint(0),
        uint(BrowseResultMask.All.getValue()));
  }

  /**
   * Browses all {@code nodes} and follows every continuation point with BrowseNext, so each node's
   * reference list is complete. The result list has the same order as {@code nodes}.
   */
  public static List<Outcome> browseAll(
      OpcUaClient client, List<BrowseDescription> nodes, int maxReferencesPerNode, Counters counters)
      throws UaException {

    List<List<ReferenceDescription>> references = new ArrayList<>(nodes.size());
    StatusCode[] statuses = new StatusCode[nodes.size()];
    for (int i = 0; i < nodes.size(); i++) {
      references.add(new ArrayList<>());
      statuses[i] = StatusCode.GOOD;
    }

    BrowseResponse response = client.browse(DEFAULT_VIEW, uint(maxReferencesPerNode), nodes);
    counters.browseCalls++;

    Map<Integer, ByteString> pending = new LinkedHashMap<>();
    List<Integer> noContinuationPoints = new ArrayList<>();
    List<Integer> all = new ArrayList<>(nodes.size());
    for (int i = 0; i < nodes.size(); i++) {
      all.add(i);
    }
    collect(response.getResults(), all, references, statuses, pending, noContinuationPoints);
    drain(client, references, statuses, pending, noContinuationPoints, counters);

    // The server ran out of continuation points for some nodes: browse those one at a time.
    for (Integer index : List.copyOf(noContinuationPoints)) {
      noContinuationPoints.remove(index);
      references.get(index).clear();
      BrowseResponse single = client.browse(DEFAULT_VIEW, uint(maxReferencesPerNode), List.of(nodes.get(index)));
      counters.browseCalls++;
      collect(single.getResults(), List.of(index), references, statuses, pending, new ArrayList<>());
      drain(client, references, statuses, pending, new ArrayList<>(), counters);
    }

    List<Outcome> outcomes = new ArrayList<>(nodes.size());
    for (int i = 0; i < nodes.size(); i++) {
      outcomes.add(new Outcome(references.get(i), statuses[i]));
    }
    return outcomes;
  }

  private static void drain(
      OpcUaClient client,
      List<List<ReferenceDescription>> references,
      StatusCode[] statuses,
      Map<Integer, ByteString> pending,
      List<Integer> noContinuationPoints,
      Counters counters)
      throws UaException {

    while (!pending.isEmpty()) {
      List<Integer> indexes = new ArrayList<>(pending.keySet());
      List<ByteString> continuationPoints = indexes.stream().map(pending::get).toList();
      pending.clear();
      BrowseNextResponse next = client.browseNext(false, continuationPoints);
      counters.browseNextCalls++;
      collect(next.getResults(), indexes, references, statuses, pending, noContinuationPoints);
    }
  }

  private static void collect(
      BrowseResult[] results,
      List<Integer> indexes,
      List<List<ReferenceDescription>> references,
      StatusCode[] statuses,
      Map<Integer, ByteString> pending,
      List<Integer> noContinuationPoints) {

    if (results == null) {
      return;
    }
    for (int i = 0; i < results.length && i < indexes.size(); i++) {
      BrowseResult result = results[i];
      int index = indexes.get(i);
      StatusCode status = result.getStatusCode();
      if (status != null && (status.value() & 0xFFFF0000L) == StatusCodes.Bad_NoContinuationPoints) {
        noContinuationPoints.add(index);
        continue;
      }
      if (status != null && status.isBad()) {
        statuses[index] = status;
        continue;
      }
      if (result.getReferences() != null) {
        references.get(index).addAll(Arrays.asList(result.getReferences()));
      }
      ByteString continuationPoint = result.getContinuationPoint();
      if (continuationPoint != null && !continuationPoint.isNullOrEmpty()) {
        pending.put(index, continuationPoint);
      }
    }
  }
}
