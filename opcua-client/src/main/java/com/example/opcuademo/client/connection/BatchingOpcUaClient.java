package com.example.opcuademo.client.connection;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.example.opcuademo.client.discovery.ObjectTypeTreeReader;
import java.util.Optional;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.sdk.client.OperationLimits;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.util.NonBlockingLazy;
import org.eclipse.milo.opcua.stack.transport.client.OpcClientTransport;

/**
 * Milo's client, reading the server's type trees with few requests.
 *
 * <p>Milo sizes the requests for its type trees by the server's OperationLimits. A server that reports
 * none, or 0 ("no limit", OPC UA Part 5), is asked for one node at a time: more than 600 requests for
 * the 306 ObjectTypes of the OPC Foundation sample server, which took 2 minutes, and 4 for its
 * DataTypes. Here such a server gets batches of the size discovery uses. A limit the server does
 * report is kept, and Milo goes on with single nodes if the server refuses a batch.
 */
class BatchingOpcUaClient extends OpcUaClient {

  /** Milo also reads DataTypeDefinitions in these batches, and those can be long. */
  private static final int MAX_NODES_PER_READ = 100;

  private final int nodesPerBrowse;
  private final int nodesPerRead;
  private final NonBlockingLazy<ObjectTypeTree> objectTypeTree = new NonBlockingLazy<>();

  /** @param nodesPerBrowse and {@code nodesPerRead}: per request, unless the server allows fewer */
  BatchingOpcUaClient(OpcUaClientConfig config, OpcClientTransport transport, int nodesPerBrowse, int nodesPerRead) {
    super(config, transport);
    this.nodesPerBrowse = nodesPerBrowse;
    this.nodesPerRead = nodesPerRead;
  }

  @Override
  public OperationLimits getOperationLimits() throws UaException {
    return withBatches(super.getOperationLimits(), nodesPerBrowse, Math.min(nodesPerRead, MAX_NODES_PER_READ));
  }

  /** The server's limits, with these batch sizes for Browse and Read where it reports no limit. */
  static OperationLimits withBatches(OperationLimits server, int nodesPerBrowse, int nodesPerRead) {
    return new OperationLimits(
        limit(server.maxNodesPerRead()).orElse(uint(nodesPerRead)),
        server.maxNodesPerWrite().orElse(null),
        server.maxNodesPerMethodCall().orElse(null),
        limit(server.maxNodesPerBrowse()).orElse(uint(nodesPerBrowse)),
        server.maxNodesPerRegisterNodes().orElse(null),
        server.maxNodesPerTranslateBrowsePathsToNodeIds().orElse(null),
        server.maxNodesPerNodeManagement().orElse(null),
        server.maxMonitoredItemsPerCall().orElse(null),
        server.maxNodesPerHistoryReadData().orElse(null),
        server.maxNodesPerHistoryReadEvents().orElse(null),
        server.maxNodesPerHistoryUpdateData().orElse(null),
        server.maxNodesPerHistoryUpdateEvents().orElse(null));
  }

  private static Optional<UInteger> limit(Optional<UInteger> reported) {
    return reported.filter(l -> l.longValue() > 0);
  }

  /** Read by {@link ObjectTypeTreeReader}, and kept until {@link #resetObjectTypeTree}, as Milo does. */
  @Override
  public ObjectTypeTree getObjectTypeTree() throws UaException {
    return objectTypeTree.getOrThrow(() -> {
      OperationLimits server = super.getOperationLimits();
      return ObjectTypeTreeReader.read(this, atMost(nodesPerBrowse, server.maxNodesPerBrowse()),
          atMost(nodesPerRead, server.maxNodesPerRead()));
    });
  }

  @Override
  public void resetObjectTypeTree() {
    objectTypeTree.reset();
  }

  private static int atMost(int size, Optional<UInteger> reported) {
    return (int) Math.min(size, limit(reported).map(UInteger::longValue).orElse((long) size));
  }
}
