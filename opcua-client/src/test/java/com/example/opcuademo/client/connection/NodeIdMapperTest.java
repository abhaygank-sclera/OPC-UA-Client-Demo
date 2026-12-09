package com.example.opcuademo.client.connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.util.UUID;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NodeIdMapperTest {

  private static final String SENSORS = "urn:demo:opcua:sensors";

  /** Index 2 = sensors, as on the demo server. */
  private final NamespaceTable server = new NamespaceTable("urn:demo:opcua:server", SENSORS);

  @Test
  void stringNodeIdRoundTripsThroughExpandedForm() {
    NodeId nodeId = new NodeId(2, "BACnet/Device_1001/AHU1/SupplyTemp");

    String expanded = NodeIdMapper.toExpandedString(nodeId, server);

    assertThat(expanded).isEqualTo("nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/SupplyTemp");
    assertThat(NodeIdMapper.toNodeId(expanded, server)).isEqualTo(nodeId);
  }

  @Test
  void otherIdentifierTypesRoundTrip() {
    for (NodeId nodeId : new NodeId[] {
        new NodeId(2, uint(1234)),
        new NodeId(2, UUID.fromString("2f6b8e2a-7c43-4a16-a1b5-2a0b2c6f0d11")),
        new NodeId(2, ByteString.of(new byte[] {1, 2, 3})),
        new NodeId(2, "Plant/Line2/Boiler/Sensors/TT-101/Value")}) {
      String expanded = NodeIdMapper.toExpandedString(nodeId, server);
      assertThat(expanded).startsWith("nsu=" + SENSORS + ";");
      assertThat(NodeIdMapper.toNodeId(expanded, server)).isEqualTo(nodeId);
    }
  }

  @Test
  void expandedFormSurvivesANamespaceIndexChange() {
    String expanded = NodeIdMapper.toExpandedString(new NodeId(2, "BACnet/Device_1002/Zone3/CO2"), server);

    // After a server reconfiguration the same namespace may get another index.
    NamespaceTable reordered = new NamespaceTable("urn:other", "urn:demo:opcua:server", SENSORS);

    assertThat(NodeIdMapper.toNodeId(expanded, reordered)).isEqualTo(new NodeId(3, "BACnet/Device_1002/Zone3/CO2"));
  }

  @Test
  void namespaceZeroIsWrittenWithoutUri() {
    assertThat(NodeIdMapper.toExpandedString(NodeIds.ObjectsFolder, server)).isEqualTo("i=85");
    assertThat(NodeIdMapper.toNodeId("i=85", server)).isEqualTo(NodeIds.ObjectsFolder);
  }

  @Test
  void indexFormIsNormalizedToExpandedForm() {
    assertThat(NodeIdMapper.normalize("ns=2;s=Config/PollRate", server)).isEqualTo("nsu=urn:demo:opcua:sensors;s=Config/PollRate");
    assertThat(NodeIdMapper.normalize("nsu=urn:demo:opcua:sensors;s=Config/PollRate", server))
        .isEqualTo("nsu=urn:demo:opcua:sensors;s=Config/PollRate");
  }

  @Test
  void unknownNamespaceIsRejected() {
    assertThatThrownBy(() -> NodeIdMapper.toNodeId("nsu=urn:unknown;s=X", server))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("urn:unknown");
    assertThatThrownBy(() -> NodeIdMapper.toExpandedString(new NodeId(9, "X"), server))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "  ", "not a node id", "ns=x;s=Foo"})
  void invalidTextIsRejected(String text) {
    assertThatThrownBy(() -> NodeIdMapper.toNodeId(text, server)).isInstanceOf(IllegalArgumentException.class);
  }
}
