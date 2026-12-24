package com.example.opcuademo.client.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.device.DeviceService.DeviceSummary;
import com.example.opcuademo.client.device.DeviceService.Snapshot;
import com.example.opcuademo.client.discovery.NodeAttributeReader;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.discovery.TypeTrees;
import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** How devices are told apart while the server's ObjectTypeTree has not been read yet. */
class DeviceServiceTest {

  @Test
  void withoutTheTypeTreeFoldersAreRecognisedByName() {
    assertThat(DeviceService.isFolderTypeName("FunctionalGroupType")).isTrue(); // DI's Identification, ParameterSet
    assertThat(DeviceService.isFolderTypeName("MyFolderType")).isTrue();
    assertThat(DeviceService.isFolderTypeName("BaseObjectType")).isFalse();
    assertThat(DeviceService.isFolderTypeName("DeviceType")).isFalse();
    assertThat(DeviceService.isFolderTypeName(null)).isFalse();
  }

  @Test
  void withoutTheTypeTreeEventsAndStateMachinesAreRecognisedByName() {
    assertThat(DeviceService.isExcludedTypeName("ExclusiveLevelAlarmType")).isTrue();
    assertThat(DeviceService.isExcludedTypeName("AcknowledgeableConditionType")).isTrue();
    assertThat(DeviceService.isExcludedTypeName("FiniteStateMachineType")).isTrue();
    assertThat(DeviceService.isExcludedTypeName("BaseEventType")).isTrue();
    assertThat(DeviceService.isExcludedTypeName("BaseObjectType")).isFalse();
    assertThat(DeviceService.isExcludedTypeName(null)).isFalse();
  }

  // region the snapshot, on the OPC Foundation sample server's nodes

  private static final String BOILERS = "Objects/Boilers/Boiler #2";
  private static final Set<String> PIPES_AND_DRUM = Set.of("PipeX001", "PipeX002", "DrumX001");

  private final OpcUaConnectionManager connection = mock(OpcUaConnectionManager.class);
  private final TypeTrees typeTrees = mock(TypeTrees.class);
  private final OpcUaClient client = mock(OpcUaClient.class);

  private DeviceService sampleServer() throws Exception {
    NodeRegistry nodes = new NodeRegistry(new OpcUaMetrics(new SimpleMeterRegistry()));
    try (InputStream in = getClass().getResourceAsStream("/sample-server-nodes.json")) {
      nodes.replaceAll(new ObjectMapper().readValue(in, new TypeReference<List<NodeSummary>>() {}));
    }
    when(client.getNamespaceTable()).thenReturn(new NamespaceTable("http://opcfoundation.org/UA/Boiler/"));
    when(connection.getClient()).thenReturn(Optional.of(client));
    OpcUaClientProperties props = new Binder(new MapConfigurationPropertySource(
        Map.of("opcua.endpoint-url", "opc.tcp://test:4840"))).bindOrCreate("opcua", OpcUaClientProperties.class);
    return new DeviceService(nodes, mock(SensorRegistry.class), mock(SensorSubscriptionService.class),
        mock(ReadingStore.class), connection, mock(NodeAttributeReader.class), typeTrees, props);
  }

  /** The boiler's drum and pipes have types of their own that are subtypes of FolderType. */
  private static ObjectTypeTree objectTypes() {
    ObjectTypeTree tree = mock(ObjectTypeTree.class);
    for (int folderType : new int[] {1101, 1116, 1124}) {
      when(tree.isSubtypeOf(eq(new NodeId(1, folderType)), eq(NodeIds.FolderType))).thenReturn(true);
    }
    return tree;
  }

  private static List<String> partsOfBoiler2(Snapshot snapshot) {
    return snapshot.devices().stream().map(DeviceSummary::path).filter(p -> p.startsWith(BOILERS + "/"))
        .map(p -> p.substring(p.lastIndexOf('/') + 1)).sorted().toList();
  }

  @Test
  void untilTheTypesAreReadTheSnapshotIsProvisionalAndTakesPipesForDevices() throws Exception {
    DeviceService service = sampleServer();
    ObjectTypeTree types = objectTypes();
    when(typeTrees.objectTypesForRequest(client)).thenReturn(Optional.empty(), Optional.of(types));

    Snapshot before = service.snapshot();
    Snapshot after = service.snapshot();

    assertThat(before.typesPending()).isTrue();
    assertThat(partsOfBoiler2(before)).hasSize(10).containsAll(PIPES_AND_DRUM);
    assertThat(after.typesPending()).isFalse();
    assertThat(partsOfBoiler2(after))
        .containsExactly("CCX001", "FCX001", "FTX001", "FTX002", "LCX001", "LIX001", "ValveX001");
    for (Snapshot s : List.of(before, after)) {
      assertThat(s.variablesOfDevice().keySet()).as("each device of the list has its variables in the same snapshot")
          .containsExactlyInAnyOrderElementsOf(s.devices().stream().map(DeviceSummary::nodeId).toList());
    }
    verify(typeTrees, times(2)).objectTypesForRequest(any()); // once per snapshot
  }

  @Test
  void typesThatCannotBeReadDoNotKeepTheSnapshotProvisionalForEver() throws Exception {
    DeviceService service = sampleServer();
    when(typeTrees.objectTypesForRequest(client)).thenReturn(Optional.empty());
    when(typeTrees.objectTypesFailed(client)).thenReturn(true);

    assertThat(service.snapshot().typesPending()).isFalse();
  }

  // endregion
}
