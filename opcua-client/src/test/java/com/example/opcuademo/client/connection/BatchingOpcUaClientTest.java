package com.example.opcuademo.client.connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import org.eclipse.milo.opcua.sdk.client.OperationLimits;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.junit.jupiter.api.Test;

/** The request sizes Milo reads the type trees with. */
class BatchingOpcUaClientTest {

  private static OperationLimits server(UInteger perRead, UInteger perBrowse, UInteger monitoredItems) {
    return new OperationLimits(perRead, null, null, perBrowse, null, null, null, monitoredItems, null, null, null, null);
  }

  /** Milo takes 0, which means "no limit", for one node per request. */
  @Test
  void aServerWithoutLimitsIsAskedInBatches() {
    for (UInteger none : new UInteger[] {uint(0), null}) {
      OperationLimits limits = BatchingOpcUaClient.withBatches(server(none, none, none), 50, 100);

      assertThat(limits.maxNodesPerBrowse()).contains(uint(50));
      assertThat(limits.maxNodesPerRead()).contains(uint(100));
      assertThat(limits.maxMonitoredItemsPerCall()).as("the others are the server's").isEqualTo(
          server(none, none, none).maxMonitoredItemsPerCall());
    }
  }

  @Test
  void theLimitsOfTheServerAreKept() {
    OperationLimits limits = BatchingOpcUaClient.withBatches(server(uint(10), uint(5), uint(1000)), 50, 100);

    assertThat(limits.maxNodesPerRead()).contains(uint(10));
    assertThat(limits.maxNodesPerBrowse()).contains(uint(5));
    assertThat(limits.maxMonitoredItemsPerCall()).contains(uint(1000));
  }
}
