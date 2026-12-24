package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaSession;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The ObjectType hierarchy, read with few requests. */
class ObjectTypeTreeReaderTest {

  private static final NodeId DRUM = type(1); // a FolderType, as on the sample server
  private static final NodeId BOILER = type(2);

  private final OpcUaClient client = mock(OpcUaClient.class);
  private final OpcUaSession session = mock(OpcUaSession.class);
  private final Map<NodeId, List<NodeId>> subtypes = new HashMap<>();
  private final List<Integer> browsed = new ArrayList<>(); // nodes of each Browse request
  private final List<Integer> read = new ArrayList<>();    // nodes of each Read request
  private int serverAccepts = Integer.MAX_VALUE;

  private static NodeId type(int id) {
    return new NodeId(1, id);
  }

  @BeforeEach
  void server() throws Exception {
    subtypes.put(NodeIds.BaseObjectType, new ArrayList<>(List.of(NodeIds.FolderType, BOILER)));
    subtypes.put(NodeIds.FolderType, List.of(DRUM));
    when(client.getSession()).thenReturn(session);
    when(session.getSessionId()).thenReturn(new NodeId(1, "session"));
    when(client.readNamespaceTable()).thenReturn(new NamespaceTable("urn:test"));
    when(client.browse(any(), any(), anyList())).thenAnswer(call -> {
      List<BrowseDescription> nodes = call.getArgument(2);
      accept(nodes.size());
      browsed.add(nodes.size());
      return new BrowseResponse(null, nodes.stream().map(n -> new BrowseResult(StatusCode.GOOD, null,
          subtypes.getOrDefault(n.getNodeId(), List.of()).stream().map(ObjectTypeTreeReaderTest::reference)
              .toArray(ReferenceDescription[]::new))).toArray(BrowseResult[]::new), null);
    });
    when(client.read(anyDouble(), any(), anyList())).thenAnswer(call -> {
      List<ReadValueId> nodes = call.getArgument(2);
      accept(nodes.size());
      read.add(nodes.size());
      return new ReadResponse(null, nodes.stream().map(n -> new DataValue(new Variant(n.getNodeId().equals(BOILER))))
          .toArray(DataValue[]::new), null);
    });
  }

  private void accept(int nodes) throws UaException {
    if (nodes > serverAccepts) {
      throw new UaException(StatusCodes.Bad_TooManyOperations);
    }
  }

  private static ReferenceDescription reference(NodeId type) {
    return new ReferenceDescription(NodeIds.HasSubtype, true, type.expanded(),
        new QualifiedName(type.getNamespaceIndex(), "Type" + type.getIdentifier()), LocalizedText.NULL_VALUE,
        NodeClass.ObjectType, NodeId.NULL_VALUE.expanded());
  }

  @Test
  void theTreeHasEachTypeBelowItsSupertype() throws Exception {
    ObjectTypeTree tree = ObjectTypeTreeReader.read(client, 50, 500);

    assertThat(tree.isSubtypeOf(DRUM, NodeIds.FolderType)).isTrue();
    assertThat(tree.isSubtypeOf(BOILER, NodeIds.FolderType)).isFalse();
    assertThat(tree.isSubtypeOf(BOILER, NodeIds.BaseObjectType)).isTrue();
    assertThat(tree.getType(BOILER).getBrowseName()).isEqualTo(new QualifiedName(1, "Type2"));
    assertThat(tree.getType(BOILER).isAbstract()).isTrue();
    assertThat(tree.getType(DRUM).isAbstract()).isFalse();
  }

  /** One request per type took 2 minutes for the 306 types of a remote server. */
  @Test
  void aLevelIsReadInBatchesNotTypeByType() throws Exception {
    for (int id = 100; id < 218; id++) {
      subtypes.get(NodeIds.BaseObjectType).add(type(id)); // 120 types in the first level
    }

    ObjectTypeTree tree = ObjectTypeTreeReader.read(client, 50, 500);

    assertThat(tree.containsType(type(217))).isTrue();
    assertThat(browsed).as("the root, 120 types, the drum").containsExactly(1, 50, 50, 20, 1);
    assertThat(read).containsExactly(122);
  }

  @Test
  void aServerThatRefusesABatchIsAskedForOneTypeAtATime() throws Exception {
    serverAccepts = 1;

    ObjectTypeTree tree = ObjectTypeTreeReader.read(client, 50, 500);

    assertThat(tree.isSubtypeOf(DRUM, NodeIds.FolderType)).isTrue();
    assertThat(browsed).containsExactly(1, 1, 1, 1);
    assertThat(read).containsExactly(1, 1, 1, 1);
  }

  @Test
  void aFailedRequestFailsTheReadInsteadOfGivingATreeWithGaps() throws Exception {
    when(client.read(anyDouble(), any(), anyList())).thenThrow(new UaException(StatusCodes.Bad_Timeout));

    assertThatThrownBy(() -> ObjectTypeTreeReader.read(client, 50, 500)).isInstanceOf(UaException.class);
  }

  /** The namespace indexes of a new session may be others. */
  @Test
  void aSessionReplacedMeanwhileFailsTheRead() {
    when(session.getSessionId()).thenReturn(new NodeId(1, "session"), new NodeId(1, "another"));

    assertThatThrownBy(() -> ObjectTypeTreeReader.read(client, 50, 500))
        .isInstanceOfSatisfying(UaException.class,
            e -> assertThat(e.getStatusCode().value()).isEqualTo(StatusCodes.Bad_SessionClosed));
  }
}
