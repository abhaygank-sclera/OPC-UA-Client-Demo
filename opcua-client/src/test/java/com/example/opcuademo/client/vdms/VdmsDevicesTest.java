package com.example.opcuademo.client.vdms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.opcuademo.client.discovery.BrowsePathPattern;
import com.example.opcuademo.client.config.DeviceRule;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.device.DeviceClassifier;
import com.example.opcuademo.client.device.DeviceIndex;
import com.example.opcuademo.client.device.DeviceIndex.Kind;
import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.DeviceService.DeviceRef;
import com.example.opcuademo.client.device.DeviceService.DeviceSummary;
import com.example.opcuademo.client.device.DeviceService.Snapshot;
import com.example.opcuademo.client.device.FolderClassifier;
import com.example.opcuademo.client.device.FolderClassifier.Category;
import com.example.opcuademo.client.discovery.NodeAttributeReader;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.OnDemandSensors;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.vdms.VdmsDevices.DeviceAssets;
import com.example.opcuademo.client.vdms.VdmsDevices.DeviceOption;
import com.example.opcuademo.client.vdms.VdmsDevices.Part;
import com.example.opcuademo.client.vdms.VdmsOnboarding.FolderDevice;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** What VDMS can onboard: devices with their parts, and folders of variables outside devices. */
class VdmsDevicesTest {

  private static NodeSummary node(String id, String nodeClass, String reference, String type, String... parents) {
    String name = id.substring(id.lastIndexOf('/') + 1);
    return new NodeSummary(id, "2:" + name, name, nodeClass, "Objects/" + id, parents.length == 0 ? null : parents[0],
        List.of(parents), reference, type, null, List.of());
  }

  // A boiler holding a controller whose values are properties (as on the OPC Foundation sample server),
  // a level indicator whose output has EURange metadata, and an empty pipe; beside it a folder of tags
  // that belong to no device.
  private final List<NodeSummary> nodes = List.of(
      node("Boilers", "Object", "Organizes", "FolderType", "i=85"),
      node("Boilers/Boiler1", "Object", "Organizes", "BoilerType", "Boilers"),
      node("Boilers/Boiler1/FC", "Object", "HasComponent", "FlowControllerType", "Boilers/Boiler1"),
      node("Boilers/Boiler1/FC/Measurement", "Variable", "HasProperty", "PropertyType", "Boilers/Boiler1/FC"),
      node("Boilers/Boiler1/FC/SetPoint", "Variable", "HasProperty", "PropertyType", "Boilers/Boiler1/FC"),
      node("Boilers/Boiler1/FC/ControlOut", "Variable", "HasProperty", "PropertyType", "Boilers/Boiler1/FC"),
      node("Boilers/Boiler1/LI", "Object", "HasComponent", "LevelIndicatorType", "Boilers/Boiler1"),
      node("Boilers/Boiler1/LI/Output", "Variable", "HasComponent", "AnalogItemType", "Boilers/Boiler1/LI"),
      node("Boilers/Boiler1/LI/Output/EURange", "Variable", "HasProperty", "PropertyType", "Boilers/Boiler1/LI/Output"),
      node("Boilers/Boiler1/Pipe", "Object", "HasComponent", "PipeType", "Boilers/Boiler1"),
      node("Boilers/Boiler1/Start", "Method", "HasComponent", null, "Boilers/Boiler1"),
      node("Shared", "Variable", "Organizes", "BaseDataVariableType", "Boilers/Boiler1/LI", "Boilers/Boiler1/FC"),
      node("Tags", "Object", "Organizes", "FolderType", "i=85"),
      node("Tags/Flow", "Variable", "Organizes", "BaseDataVariableType", "Tags"),
      node("Tags/Level", "Variable", "Organizes", "BaseDataVariableType", "Tags"));

  private static DeviceSummary device(String id, String parent) {
    String name = id.substring(id.lastIndexOf('/') + 1);
    return new DeviceSummary(id, name, name + " display", "Objects/" + id, name + "Type", "VENDOR_TYPE", "type "
        + name + "Type", parent, 0, 1, 0, 0);
  }

  private static DeviceRef ref(String id) {
    return new DeviceRef(id, id + " display", "Objects/" + id);
  }

  private static final String BOILER = "Boilers/Boiler1";
  private static final String FC = "Boilers/Boiler1/FC";
  private static final String LI = "Boilers/Boiler1/LI";

  private final List<DeviceSummary> boilerDevices = List.of(device(BOILER, null), device(FC, BOILER), device(LI, BOILER));
  private final Map<String, DeviceRef> boilerVariables = Map.of(
      FC + "/Measurement", ref(FC), FC + "/SetPoint", ref(FC), FC + "/ControlOut", ref(FC),
      LI + "/Output", ref(LI), "Shared", ref(LI));
  private final Map<String, FolderClassifier.Result> categories = Map.of(
      FC, new FolderClassifier.Result(Category.DEVICE, FolderClassifier.Rule.TYPED_ASSEMBLY, "Part of Boiler1", List.of("seen")),
      LI, new FolderClassifier.Result(Category.DEVICE, FolderClassifier.Rule.TYPED_ASSEMBLY, "Part of Boiler1", List.of()));

  // region list

  @Test
  void aDeviceIsListedWithItsPartsAndAFolderOutsideDevicesOnItsOwn() {
    List<DeviceOption> options = VdmsDevices.options(nodes, boilerDevices, boilerVariables, categories);

    assertThat(options).extracting(DeviceOption::nodeId).as("outermost devices and loose folders, by path")
        .containsExactly(BOILER, "Tags");
    DeviceOption boiler = options.get(0);
    assertThat(boiler.device()).isTrue();
    assertThat(boiler.displayName()).isEqualTo("Boiler1 display");
    assertThat(boiler.typeDefinition()).isEqualTo("Boiler1Type");
    assertThat(boiler.detectedBy()).isEqualTo("VENDOR_TYPE");
    assertThat(boiler.parts()).as("the boiler and its two parts; the empty pipe is no device").isEqualTo(3);
    assertThat(boiler.variables()).as("properties count, EURange does not, Shared once").isEqualTo(5);
    assertThat(boiler.names()).containsExactly("FC", "LI");
    assertThat(boiler.category()).isEqualTo(Category.DEVICE);
    assertThat(boiler.rule()).isEqualTo(FolderClassifier.Rule.TYPED_ASSEMBLY);
    assertThat(boiler.reason()).as("the folder that decided is named").isEqualTo("FC: Part of Boiler1");
    assertThat(boiler.evidence()).contains("Device rule VENDOR_TYPE: type Boiler1Type", "Its folders: 2 DEVICE", "seen");

    DeviceOption tags = options.get(1);
    assertThat(tags.device()).isFalse();
    assertThat(tags.detectedBy()).isNull();
    assertThat(tags.parts()).isEqualTo(1);
    assertThat(tags.variables()).isEqualTo(2);
    assertThat(tags.names()).containsExactly("Flow", "Level");
    assertThat(tags.category()).as("a folder without a category is still listed").isEqualTo(Category.UNKNOWN);
  }

  @Test
  void aDeviceWithoutPartsListsItsVariables() {
    List<DeviceOption> options = VdmsDevices.options(nodes, List.of(device(FC, null)),
        Map.of(FC + "/Measurement", ref(FC), FC + "/SetPoint", ref(FC)), Map.of());

    assertThat(options).filteredOn(DeviceOption::device).singleElement().satisfies(fc -> {
      assertThat(fc.parts()).isEqualTo(1);
      assertThat(fc.names()).containsExactly("Measurement", "SetPoint");
      assertThat(fc.category()).isEqualTo(Category.UNKNOWN);
    });
  }

  @Test
  void withoutDevicesEveryFolderIsListedOnItsOwn() {
    assertThat(VdmsDevices.options(nodes, List.of(), Map.of(), categories))
        .extracting(DeviceOption::nodeId, DeviceOption::device, DeviceOption::variables)
        .as("a Variable is never listed; the shared variable is in both folders")
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(FC, false, 4),
            org.assertj.core.groups.Tuple.tuple(LI, false, 2),
            org.assertj.core.groups.Tuple.tuple("Tags", false, 2));
  }

  @Test
  void anEmptyInventoryHasNoDevices() {
    assertThat(VdmsDevices.options(List.of(), List.of(), Map.of(), Map.of())).isEmpty();
  }

  @Test
  void theOutermostDeviceFollowsParentsAndStopsAtCycles() {
    Map<String, DeviceSummary> byId = Map.of("A", device("A", null), "B", device("B", "A"), "C", device("C", "B"),
        "X", device("X", "Y"), "Y", device("Y", "X"));
    assertThat(VdmsDevices.top("C", byId)).isEqualTo("A");
    assertThat(VdmsDevices.top("A", byId)).isEqualTo("A");
    assertThat(VdmsDevices.top("X", byId)).as("a cycle ends").isIn("X", "Y");
    assertThat(VdmsDevices.partsOf("A", byId)).extracting(DeviceSummary::nodeId).containsExactly("A", "B", "C");
  }

  /** The node inventory of opc.tcp://opcua.demo-this.com:51210/UA/SampleServer, taken on 2026-12-17. */
  @Test
  void onTheSampleServerEachBoilerIsOneDeviceAndTestDataAndMemoryAreOther() throws Exception {
    List<NodeSummary> sample;
    try (InputStream in = getClass().getResourceAsStream("/sample-server-nodes.json")) {
      sample = new ObjectMapper().readValue(in, new TypeReference<List<NodeSummary>>() {});
    }
    Set<String> folderTypes = Set.of("FolderType", "BoilerInputPipeType", "BoilerOutputPipeType", "BoilerDrumType");
    DeviceIndex.ObjectKinds kinds = new DeviceIndex.ObjectKinds() {
      @Override
      public boolean isFolder(NodeSummary object) {
        return folderTypes.contains(object.typeDefinition());
      }

      @Override
      public boolean isExcluded(NodeSummary object) {
        return DeviceService.isExcludedTypeName(object.typeDefinition()) || "ServerControl".equals(object.displayName());
      }
    };
    DeviceIndex index = DeviceIndex.build(sample, kinds,
        new DeviceClassifier(EnumSet.allOf(DeviceRule.class), BrowsePathPattern.compileAll(List.of())));
    List<DeviceSummary> devices = new ArrayList<>();
    Map<String, DeviceRef> deviceOfVariable = new HashMap<>();
    for (DeviceIndex.Device d : index.devices()) {
      devices.add(new DeviceSummary(d.node().nodeId(), d.node().browseName(), d.node().displayName(), d.node().path(),
          d.node().typeDefinition(), d.detection().rule().name(), d.detection().reason(), d.parentDeviceId(),
          (int) d.count(Kind.PROPERTY), (int) d.count(Kind.VALUE), 0, (int) d.count(Kind.METHOD)));
      d.members().stream().filter(m -> m.kind() != Kind.METHOD).forEach(m -> deviceOfVariable.putIfAbsent(
          m.node().nodeId(), new DeviceRef(d.node().nodeId(), d.node().displayName(), d.node().path())));
    }

    assertThat(index.devices()).as("every variable of the sample server is claimed by a rule: nothing found by its layout")
        .noneMatch(d -> d.detection().rule() == DeviceRule.REPEATED_LAYOUT);
    List<DeviceOption> options = VdmsDevices.options(sample, devices, deviceOfVariable,
        FolderClassifier.classify(sample, index, kinds));
    Map<String, DeviceOption> byPath = options.stream()
        .collect(Collectors.toMap(o -> o.path().substring("Objects/".length()), Function.identity(), (a, b) -> a,
            LinkedHashMap::new));

    assertThat(byPath.get("Boilers/Boiler #1")).satisfies(b -> {
      assertThat(b.device()).isTrue();
      assertThat(b.category()).isEqualTo(Category.DEVICE);
      assertThat(b.parts()).as("the boiler and its seven parts").isEqualTo(8);
      assertThat(b.names()).as("as in the paths: CC1001 is the display name of CCX001")
          .containsExactly("CCX001", "LIX001", "FCX001", "LCX001");
    });
    assertThat(byPath.get("Boilers/Boiler #2").category()).isEqualTo(Category.DEVICE);
    assertThat(byPath).as("no part of a boiler is listed on its own")
        .noneSatisfy((path, o) -> assertThat(path).matches("Boilers/Boiler #\\d/.+"));
    for (String kind : List.of("Static", "Dynamic")) {
      for (String set : List.of("Scalar", "Array", "UserScalar", "UserArray", "AnalogScalar", "AnalogArray")) {
        assertThat(byPath.get("Data/" + kind + "/" + set).category()).as(kind + "/" + set).isEqualTo(Category.SYSTEM);
      }
    }
    assertThat(byPath.get("MemoryBuffers/UInt32").category()).isEqualTo(Category.SYSTEM);
    assertThat(byPath.get("MemoryBuffers/Double").category()).isEqualTo(Category.SYSTEM);
    assertThat(options).filteredOn(o -> o.category() == Category.DEVICE).extracting(DeviceOption::displayName)
        .containsExactly("Boiler #1", "Boiler #2");
  }

  // endregion

  // region one device

  private final OpcUaMetrics metrics = new OpcUaMetrics(new SimpleMeterRegistry());
  private final SensorRegistry sensors = new SensorRegistry(event -> { }, metrics);
  private final NodeRegistry inventory = new NodeRegistry(metrics);
  private final NodeAttributeReader reader = mock(NodeAttributeReader.class);
  private final OnDemandSensors onDemand = new OnDemandSensors(sensors, inventory, reader);
  private final DeviceService devices = mock(DeviceService.class);
  private final OpcUaConnectionManager connection = mock(OpcUaConnectionManager.class);
  private final VdmsDevices vdmsDevices = new VdmsDevices(inventory, sensors, onDemand, reader,
      new VdmsOnboarding(sensors, inventory, devices, connection), devices, connection);

  private void readsValues() {
    inventory.replaceAll(nodes);
    when(reader.readValues(anyList())).thenAnswer(call -> {
      Map<String, DataValueDto> values = new HashMap<>();
      for (Object id : (List<?>) call.getArgument(0)) {
        values.put((String) id, new DataValueDto((String) id, 1.5, "Double", null, null, null, null));
      }
      return values;
    });
  }

  /** The boiler with its two parts, as device detection gives it. */
  private Snapshot snapshot(boolean typesPending) {
    return new Snapshot(typesPending, boilerDevices, boilerVariables, Map.of(BOILER, List.of(),
        FC, nodes(FC + "/Measurement", FC + "/SetPoint", FC + "/ControlOut"), LI, nodes(LI + "/Output", "Shared")),
        categories);
  }

  private List<NodeSummary> nodes(String... ids) {
    return List.of(ids).stream().map(id -> nodes.stream().filter(n -> n.nodeId().equals(id)).findFirst().orElseThrow())
        .toList();
  }

  @Test
  void aDeviceIsReadWithEachPartAndItsOwnVariables() {
    readsValues();
    when(devices.snapshot()).thenReturn(snapshot(false));
    when(devices.details(anyString())).thenThrow(new IllegalStateException("not connected"));

    DeviceAssets device = vdmsDevices.device(BOILER);

    assertThat(device.nodeId()).isEqualTo(BOILER);
    assertThat(device.parts()).extracting(p -> p.asset().nodeId()).containsExactly(BOILER, FC, LI);
    assertThat(device.parts()).extracting(Part::parentNodeId).containsExactly(null, BOILER, BOILER);
    assertThat(device.parts()).extracting(p -> p.asset().kind()).containsOnly("device");
    assertThat(device.parts().get(0).asset().points()).as("a part without variables is kept").isEmpty();
    assertThat(device.parts().get(1).asset().points()).extracting(VdmsOnboarding.Point::name)
        .containsExactly("ControlOut", "Measurement", "SetPoint");
    assertThat(device.parts().get(2).asset().points()).extracting(VdmsOnboarding.Point::browsePath)
        .as("each variable once, with its path below its part")
        .containsExactly("Objects/Boilers/Boiler1/LI/Output", "Objects/Shared");
    assertThat(device.values()).containsOnlyKeys(FC + "/Measurement", FC + "/SetPoint", FC + "/ControlOut",
        LI + "/Output", "Shared");
    assertThat(device.typesPending()).isFalse();
  }

  /**
   * On a slow server the types arrive minutes after the connection, and the drum and pipes of a boiler,
   * devices until then, are folders from then on. When that happened during a save, looking the parts up
   * again failed with "No device with NodeId".
   */
  @Test
  void theDevicesAreLookedUpOncePerRequestAndProvisionalUntilTheTypesAreRead() {
    readsValues();
    when(devices.snapshot()).thenReturn(snapshot(true)).thenThrow(new IllegalStateException("looked up again"));

    DeviceAssets device = vdmsDevices.device(BOILER);

    assertThat(device.typesPending()).isTrue();
    assertThat(device.parts()).hasSize(3);
    assertThat(device.values()).as("the values are right all the same").hasSize(5);
    verify(devices).snapshot();
  }

  @Test
  void theListSaysWhetherTheTypesAreStillBeingRead() {
    readsValues();
    when(devices.snapshot()).thenReturn(snapshot(true), snapshot(false));

    assertThat(vdmsDevices.devices().typesPending()).isTrue();
    assertThat(vdmsDevices.devices()).satisfies(d -> {
      assertThat(d.typesPending()).isFalse();
      assertThat(d.devices()).extracting(DeviceOption::nodeId).containsExactly(BOILER, "Tags");
    });
  }

  @Test
  void aPartIsReadAsADeviceOfItsOwn() {
    readsValues();
    when(devices.snapshot()).thenReturn(snapshot(false));

    DeviceAssets li = vdmsDevices.device(LI);

    assertThat(li.parts()).singleElement().satisfies(p -> {
      assertThat(p.parentNodeId()).as("the device asked for has no parent here").isNull();
      assertThat(p.asset().points()).hasSize(2);
    });
  }

  /**
   * VDMS pushed its points before discovery had browsed them (right after the client started), so the
   * claim names SetPoint by its NodeId with no path. The folder VDMS stores must not take that name.
   */
  @Test
  void aFolderThatIsNoDeviceIsOnePartAndTakesNamesFromTheInventoryNotFromAnEarlyClaim() {
    String setPoint = FC + "/SetPoint";
    sensors.acquire("vdms:cfg", List.of(onDemand.definition(setPoint, null, "onboarded in VDMS")));
    readsValues();
    when(devices.snapshot()).thenThrow(new IllegalStateException("no devices"));

    DeviceAssets device = vdmsDevices.device(FC);

    assertThat(device.parts()).singleElement().extracting(Part::parentNodeId).isNull();
    VdmsOnboarding.Asset folder = device.parts().get(0).asset();
    assertThat(folder.points()).filteredOn(p -> p.nodeId().equals(setPoint)).singleElement().satisfies(p -> {
      assertThat(p.name()).isEqualTo("SetPoint");
      assertThat(p.displayName()).isEqualTo("SetPoint");
      assertThat(p.browsePath()).isEqualTo("Objects/Boilers/Boiler1/FC/SetPoint");
    });
    assertThat(folder.points()).extracting(VdmsOnboarding.Point::name)
        .as("the Variables directly under it").containsExactly("ControlOut", "Measurement", "SetPoint", "Shared");
    assertThat(folder.kind()).isEqualTo("object");
    assertThat(folder.nodeInfo()).as("the devices were not known: VDMS asks again").doesNotContainKey("device");
  }

  @Test
  void aNodeWithoutVariablesOrNotAnObjectIsRefused() {
    readsValues();
    when(devices.snapshot()).thenThrow(new IllegalStateException("no devices"));

    assertThatThrownBy(() -> vdmsDevices.device("Boilers/Boiler1/Pipe")).isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Pipe has no variables");
    assertThatThrownBy(() -> vdmsDevices.device("Tags/Flow")).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("is a Variable");
  }

  // endregion

  // region the device a part describes

  private final Map<String, DeviceSummary> deviceMap =
      Map.of("Boiler", device("Boiler", null), "FC", device("FC", "Boiler"), "LI", device("LI", "Boiler"));

  @Test
  void aFolderThatIsADeviceIsItsOwnDevice() {
    assertThat(VdmsDevices.deviceOf("FC", List.of("v1"), deviceMap, Map.of("v1", ref("FC")), Category.DEVICE))
        .isEqualTo(new FolderDevice(true, true, "FC", "Boiler display"));
    assertThat(VdmsDevices.deviceOf("Boiler", List.of("v1"), deviceMap, Map.of(), Category.UNKNOWN))
        .as("part of nothing").isEqualTo(new FolderDevice(true, true, "Boiler", null));
  }

  @Test
  void aSubfolderHasTheDeviceItsVariablesBelongTo() {
    assertThat(VdmsDevices.deviceOf("FC/ParameterSet", List.of("v1", "v2"), deviceMap,
        Map.of("v1", ref("FC"), "v2", ref("FC")), Category.DEVICE))
        .as("but is not a device itself").isEqualTo(new FolderDevice(true, false, "FC", "Boiler display"));
  }

  @Test
  void aFolderOfSeveralDevicesOrOfNoneHasNoDevice() {
    FolderDevice none = new FolderDevice(true, false, null, null);
    assertThat(VdmsDevices.deviceOf("Favorites", List.of("v1", "v2"), deviceMap,
        Map.of("v1", ref("FC"), "v2", ref("LI")), Category.UNKNOWN)).isEqualTo(none);
    assertThat(VdmsDevices.deviceOf("Favorites", List.of("v1", "v2"), deviceMap,
        Map.of("v1", ref("FC")), Category.UNKNOWN)).as("v2 belongs to no device").isEqualTo(none);
    assertThat(VdmsDevices.deviceOf("Plant", List.of("v1"), deviceMap, Map.of(), Category.UNKNOWN)).isEqualTo(none);
  }

  @Test
  void testDataAndMemoryHaveNoDeviceEvenWithAVendorType() {
    assertThat(VdmsDevices.deviceOf("FC", List.of("v1"), deviceMap, Map.of("v1", ref("FC")), Category.SYSTEM))
        .as("the kind VDMS stores stays as it was").isEqualTo(new FolderDevice(true, true, null, null));
  }

  // endregion
}
