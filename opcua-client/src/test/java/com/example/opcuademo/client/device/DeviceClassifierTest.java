package com.example.opcuademo.client.device;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.config.DeviceRule;
import com.example.opcuademo.client.device.DeviceIndex.Device;
import com.example.opcuademo.client.device.DeviceIndex.Kind;
import com.example.opcuademo.client.device.DeviceIndex.Member;
import com.example.opcuademo.client.discovery.BrowsePathPattern;
import com.example.opcuademo.client.model.NodeSummary;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** The standard rules (opcua.devices.detection: standard) on synthetic address spaces. */
class DeviceClassifierTest {

  private static final String DI = "http://opcfoundation.org/UA/DI/";
  private static final String MACHINERY = "http://opcfoundation.org/UA/Machinery/";
  private static final String VENDOR = "urn:vendor:pumps";
  private static final String OBJECTS = "i=85";

  /** A fake type hierarchy: subtype -> supertype, by expanded NodeId. */
  private final Map<String, String> supertypes = new java.util.HashMap<>();
  private final Set<String> configuredTypes = new HashSet<>();

  private final DeviceIndex.ObjectKinds kinds = new DeviceIndex.ObjectKinds() {
    @Override
    public boolean isFolder(NodeSummary object) {
      return "FolderType".equals(object.typeDefinition()) || "FunctionalGroupType".equals(object.typeDefinition());
    }

    @Override
    public boolean isExcluded(NodeSummary object) {
      return String.valueOf(object.typeDefinition()).endsWith("AlarmType");
    }

    @Override
    public boolean isSubtypeOf(String type, String superType) {
      for (String t = type; t != null; t = supertypes.get(t)) {
        if (t.equals(superType)) {
          return true;
        }
      }
      return false;
    }

    @Override
    public boolean isConfiguredType(NodeSummary object) {
      return configuredTypes.contains(object.typeDefinition());
    }
  };

  private final List<NodeSummary> nodes = new ArrayList<>();

  private static String di(int id) {
    return "nsu=" + DI + ";i=" + id;
  }

  private static String machinery(int id) {
    return "nsu=" + MACHINERY + ";i=" + id;
  }

  private NodeSummary add(String id, String nodeClass, String type, String typeId, String reference,
      List<String> interfaces, String... parents) {
    String first = parents[0];
    String parentPath = nodes.stream().filter(n -> n.nodeId().equals(first)).map(NodeSummary::path)
        .findFirst().orElse("Objects");
    String name = id.substring(Math.max(id.lastIndexOf('/'), id.lastIndexOf('=')) + 1); // the last segment
    NodeSummary node = new NodeSummary(id, "2:" + name, name, nodeClass, parentPath + "/" + name, first,
        List.of(parents), reference, type, typeId, interfaces);
    nodes.add(node);
    return node;
  }

  private void folder(String id, String... parents) {
    add(id, "Object", "FolderType", "i=61", "Organizes", List.of(), parents);
  }

  private void object(String id, String... parents) {
    add(id, "Object", "BaseObjectType", "i=58", "HasComponent", List.of(), parents);
  }

  private void typed(String id, String type, String typeId, String... parents) {
    add(id, "Object", type, typeId, "HasComponent", List.of(), parents);
  }

  private void variable(String id, String... parents) {
    add(id, "Variable", "BaseDataVariableType", "i=63", "HasComponent", List.of(), parents);
  }

  private void property(String id, String... parents) {
    add(id, "Variable", "PropertyType", "i=68", "HasProperty", List.of(), parents);
  }

  private void method(String id, String... parents) {
    add(id, "Method", null, null, "HasComponent", List.of(), parents);
  }

  private DeviceIndex build() {
    return build(EnumSet.allOf(DeviceRule.class), List.of());
  }

  private DeviceIndex build(Set<DeviceRule> rules, List<String> paths) {
    return DeviceIndex.build(nodes, kinds, new DeviceClassifier(rules, BrowsePathPattern.compileAll(paths)));
  }

  private static Map<String, String> rules(DeviceIndex index) {
    return index.devices().stream().collect(Collectors.toMap(d -> d.node().nodeId(), d -> d.detection().rule().name()));
  }

  private static Map<String, Kind> members(Device device) {
    return device.members().stream().collect(Collectors.toMap(Member::name, Member::kind));
  }

  @Test
  void prosysLikeServerUsesItsDeviceSetByNameVendorTypesAndTheStructureRule() {
    object("DeviceSet", OBJECTS); // a BaseObjectType in the server's own namespace, not DI's
    object("Chiller-1", "DeviceSet");
    object("ParameterSet", "Chiller-1");
    variable("CHWFlowRate", "ParameterSet");
    folder("Identification", "Chiller-1");
    property("Manufacturer", "Chiller-1", "Identification");
    object("Water Pump", "DeviceSet");
    property("AssetId", "Water Pump");
    object("Parameter", "Water Pump"); // not a standard container: a part of the pump
    variable("Power", "Parameter");
    folder("MyObjects", OBJECTS);
    typed("MyDevice", "MyDeviceType", "nsu=http://www.prosysopc.com/OPCUA/SampleAddressSpace;i=1001", "MyObjects");
    variable("MySwitch", "MyDevice");
    folder("TestFolder", OBJECTS);
    object("Pump1", "TestFolder");
    variable("Pressure", "Pump1");
    folder("Motor", "Pump1");
    variable("RPM", "Motor");
    folder("Simulation", OBJECTS);
    variable("Counter", "Simulation");

    DeviceIndex index = build();

    assertThat(rules(index)).containsExactlyInAnyOrderEntriesOf(Map.of(
        "Chiller-1", "ENTRY_POINT", "Water Pump", "ENTRY_POINT", "MyDevice", "VENDOR_TYPE", "Pump1", "STRUCTURE"));
    assertThat(index.get("Chiller-1").orElseThrow().detection().reason()).contains("matched by name");
    assertThat(members(index.get("Chiller-1").orElseThrow()))
        .containsExactlyInAnyOrderEntriesOf(Map.of("ParameterSet/CHWFlowRate", Kind.VALUE, "Manufacturer", Kind.PROPERTY));
    assertThat(members(index.get("Water Pump").orElseThrow()))
        .containsExactlyInAnyOrderEntriesOf(Map.of("AssetId", Kind.PROPERTY, "Parameter/Power", Kind.VALUE));
    assertThat(members(index.get("Pump1").orElseThrow()))
        .containsExactlyInAnyOrderEntriesOf(Map.of("Pressure", Kind.VALUE, "Motor/RPM", Kind.VALUE));
    assertThat(index.get("DeviceSet")).isEmpty();
    assertThat(index.variablesOutsideDevices()).isEqualTo(1); // Simulation/Counter
  }

  @Test
  void diTypesAndTheStandardDeviceSetAreFoundByNodeIdWhateverTheNamespaceIndex() {
    String deviceSet = di(5001);
    add(deviceSet, "Object", "BaseObjectType", "i=58", "Organizes", List.of(), OBJECTS);
    supertypes.put(di(1002), di(15063)); // DeviceType below ComponentType
    supertypes.put("nsu=" + VENDOR + ";i=1", di(1002)); // a vendor pump type below DeviceType
    typed("nsu=urn:plant;s=P-101", "PumpType", "nsu=" + VENDOR + ";i=1", deviceSet);
    variable("nsu=urn:plant;s=P-101.Flow", "nsu=urn:plant;s=P-101");
    object("nsu=urn:plant;s=Valve7", deviceSet);
    variable("nsu=urn:plant;s=Valve7.Position", "nsu=urn:plant;s=Valve7");
    folder("Plant", OBJECTS);
    typed("nsu=urn:plant;s=Analyzer", "AnalyzerDeviceType", di(1002), "Plant"); // DI type outside DeviceSet
    variable("nsu=urn:plant;s=Analyzer.Value", "nsu=urn:plant;s=Analyzer");

    DeviceIndex index = build();

    assertThat(rules(index)).containsExactlyInAnyOrderEntriesOf(Map.of(
        "nsu=urn:plant;s=P-101", "DI_TYPE",
        "nsu=urn:plant;s=Valve7", "ENTRY_POINT",
        "nsu=urn:plant;s=Analyzer", "DI_TYPE"));
    assertThat(index.get("nsu=urn:plant;s=Valve7").orElseThrow().detection().reason()).isEqualTo("child of DI DeviceSet");
  }

  @Test
  void theOtherStandardObjectsOfDiAreGroupsAndNeverDevices() {
    object(di(5001), OBJECTS); // DeviceSet
    object("nsu=urn:plant;s=Valve7", di(5001));
    variable("nsu=urn:plant;s=Valve7.Position", "nsu=urn:plant;s=Valve7");
    object(di(15034), di(5001)); // DeviceFeatures is a child of DeviceSet, but not a device
    property("nsu=urn:plant;s=Feature", di(15034));
    object(di(6094), OBJECTS); // DeviceTopology, with the Property the standard gives it
    property(di(6095), di(6094)); // OnlineAccess
    object(di(6078), OBJECTS); // NetworkSet
    property("nsu=urn:plant;s=NetworkCount", di(6078));

    DeviceIndex index = build();

    assertThat(rules(index)).containsExactlyInAnyOrderEntriesOf(Map.of("nsu=urn:plant;s=Valve7", "ENTRY_POINT"));
    assertThat(index.variablesOutsideDevices()).isEqualTo(3);
  }

  @Test
  void machineryMachinesAndNameplateInterfacesFindDevicesAndTheIdentificationAddInIsPartOfTheMachine() {
    String machines = machinery(1001);
    add(machines, "Object", "FolderType", "i=61", "Organizes", List.of(), OBJECTS);
    object("Press1", machines);
    // Machinery's Identification AddIn implements the nameplate interfaces itself: it is a group, no device.
    add("Press1/Identification", "Object", "MachineIdentificationType", machinery(1012), "HasAddIn",
        List.of(machinery(1010)), "Press1");
    property("Press1/SerialNumber", "Press1/Identification");
    variable("Press1/Force", "Press1");
    folder("Utilities", OBJECTS);
    add("Meter7", "Object", "BaseObjectType", "i=58", "Organizes", List.of(di(15035)), "Utilities");
    variable("Energy", "Meter7");

    DeviceIndex index = build();

    assertThat(rules(index)).containsExactlyInAnyOrderEntriesOf(Map.of("Press1", "ENTRY_POINT", "Meter7", "NAMEPLATE_INTERFACE"));
    assertThat(index.get("Meter7").orElseThrow().detection().reason()).isEqualTo("implements IVendorNameplateType (HasInterface)");
    Device press = index.get("Press1").orElseThrow();
    assertThat(members(press)).containsOnlyKeys("Identification/SerialNumber", "Force");
    assertThat(press.members()).filteredOn(m -> m.kind() == Kind.PROPERTY).allMatch(Member::identification);
  }

  @Test
  void identificationGroupsNameplatePropertiesAndConfiguredPathsAndTypesAreDevices() {
    folder("Area", OBJECTS);
    object("Boiler", "Area");
    folder("Boiler/Identification", "Boiler");
    property("Boiler/Model", "Boiler/Identification");
    variable("Boiler/Temp", "Boiler");
    object("Fan", "Area");
    property("Fan/SerialNumber", "Fan");
    property("Fan/Note", "Fan");
    variable("Fan/Speed", "Fan");
    folder("Channel1", OBJECTS);
    folder("Channel1/Device1", "Channel1"); // a gateway's device: a folder of tags
    folder("Channel1/Device1/Status", "Channel1/Device1");
    variable("Channel1/Device1/Status/Running", "Channel1/Device1/Status");
    typed("Chiller", "ChillerType", "i=58", "Area");
    variable("Chiller/Load", "Chiller");
    configuredTypes.add("ChillerType");

    DeviceIndex index = build(EnumSet.allOf(DeviceRule.class), List.of("Objects/Channel1/*"));

    assertThat(rules(index)).containsExactlyInAnyOrderEntriesOf(Map.of(
        "Boiler", "IDENTIFICATION", "Fan", "NAMEPLATE_PROPERTIES",
        "Channel1/Device1", "CONFIGURED", "Chiller", "CONFIGURED"));
    assertThat(index.get("Fan").orElseThrow().detection().reason()).isEqualTo("nameplate properties SerialNumber");
    assertThat(members(index.get("Channel1/Device1").orElseThrow())).containsOnlyKeys("Status/Running");
    Map<String, Boolean> identification = index.get("Fan").orElseThrow().members().stream()
        .filter(m -> m.kind() == Kind.PROPERTY).collect(Collectors.toMap(Member::name, Member::identification));
    assertThat(identification).containsExactlyInAnyOrderEntriesOf(Map.of("SerialNumber", true, "Note", false));
  }

  @Test
  void aDeviceInsideAnotherIsListedWithItsParentAndARootWithoutVariablesIsListedToo() {
    String deviceSet = di(5001);
    add(deviceSet, "Object", "BaseObjectType", "i=58", "Organizes", List.of(), OBJECTS);
    object("Rack", deviceSet); // modular device: only modules below it own variables
    typed("Rack/Module1", "IoModuleType", di(1002), "Rack");
    variable("Rack/Module1/In0", "Rack/Module1");
    object("Rack/MethodSet", "Rack");
    method("Rack/Reset", "Rack/MethodSet");

    DeviceIndex index = build();

    assertThat(rules(index)).containsExactlyInAnyOrderEntriesOf(Map.of("Rack", "ENTRY_POINT", "Rack/Module1", "DI_TYPE"));
    assertThat(index.get("Rack/Module1").orElseThrow().parentDeviceId()).isEqualTo("Rack");
    assertThat(index.get("Rack").orElseThrow().parentDeviceId()).isNull();
    assertThat(members(index.get("Rack").orElseThrow())).containsExactlyEntriesOf(Map.of("MethodSet/Reset", Kind.METHOD));
  }

  @Test
  void rulesCanBeSwitchedOffAndAlarmsAndMethodsAloneMakeNoDevice() {
    object("DeviceSet", OBJECTS);
    object("Chiller-1", "DeviceSet");
    folder("Identification", "Chiller-1");
    property("Manufacturer", "Chiller-1", "Identification");
    variable("Load", "Chiller-1");
    folder("TestFolder", OBJECTS);
    object("Pump1", "TestFolder");
    variable("Pressure", "Pump1");
    typed("LevelAlarm", "ExclusiveLevelAlarmType", "i=9482", "Pump1");
    variable("ActiveState", "LevelAlarm");
    object("Tool", "TestFolder");
    method("Calibrate", "Tool");

    Set<DeviceRule> noEntryPointNoStructure = EnumSet.allOf(DeviceRule.class);
    noEntryPointNoStructure.removeAll(Set.of(DeviceRule.ENTRY_POINT, DeviceRule.STRUCTURE));
    DeviceIndex index = build(noEntryPointNoStructure, List.of());

    assertThat(rules(index)).containsExactlyEntriesOf(Map.of("Chiller-1", "IDENTIFICATION"));
    assertThat(index.variablesOutsideDevices()).as("Pressure without the structure rule, ActiveState of an alarm")
        .isEqualTo(2);

    DeviceIndex all = build();
    assertThat(rules(all)).containsExactlyInAnyOrderEntriesOf(Map.of("Chiller-1", "ENTRY_POINT", "Pump1", "STRUCTURE"));
    assertThat(members(all.get("Pump1").orElseThrow())).containsOnlyKeys("Pressure");
    assertThat(all.get("Tool")).isEmpty();
  }

  private void meter(String id, String parent, String... tags) {
    folder(id, parent);
    for (String tag : tags) {
      String[] path = tag.split("/");
      String at = id;
      for (int i = 0; i < path.length - 1; i++) {
        String sub = at + "/" + path[i];
        if (nodes.stream().noneMatch(n -> n.nodeId().equals(sub))) {
          folder(sub, at);
        }
        at = sub;
      }
      variable(at + "/" + path[path.length - 1], at);
    }
  }

  /** A gateway that shows every device as a folder of tags: nothing in the model, only the repeated layout. */
  @Test
  void foldersWithTheSameVariablesAsASiblingAreDevicesWhereNoOtherRuleFoundOne() {
    folder("Channel1", OBJECTS);
    meter("Channel1/Meter1", "Channel1", "Voltage", "Current", "Status/Alarm");
    meter("Channel1/Meter2", "Channel1", "Current", "Voltage", "Status/Alarm"); // the order does not matter
    meter("Channel1/Meter3", "Channel1", "Voltage", "Current"); // a layout of its own
    meter("Channel1/Lamp1", "Channel1", "On"); // one variable alike says nothing
    meter("Channel1/Lamp2", "Channel1", "On");
    meter("Channel2", OBJECTS, "Voltage", "Current", "Status/Alarm"); // same layout, but not a sibling of the meters

    DeviceIndex index = build();

    assertThat(rules(index)).containsOnlyKeys("Channel1/Meter1", "Channel1/Meter2")
        .containsValue("REPEATED_LAYOUT");
    assertThat(index.get("Channel1/Meter1").orElseThrow().detection().reason())
        .isEqualTo("the same 3 variables at the same paths as Meter2");
    assertThat(members(index.get("Channel1/Meter2").orElseThrow())).containsOnlyKeys("Voltage", "Current", "Status/Alarm");
    assertThat(index.get("Channel1/Meter2").orElseThrow().parentDeviceId()).isNull();

    assertThat(build(EnumSet.complementOf(EnumSet.of(DeviceRule.REPEATED_LAYOUT)), List.of()).devices())
        .as("switched off").isEmpty();
  }

  @Test
  void aRepeatedLayoutNeverOverridesAnotherRuleAboveOrBelowIt() {
    object("DeviceSet", OBJECTS);
    object("Chiller", "DeviceSet");
    meter("Chiller/PumpA", "Chiller", "Speed", "Pressure"); // parts of the chiller, which claims them
    meter("Chiller/PumpB", "Chiller", "Speed", "Pressure");
    String vendor = "nsu=urn:vendor;i=";
    for (String kind : List.of("Static", "Dynamic")) { // test data: typed sets inside alike folders
      folder("Data/" + kind, OBJECTS);
      typed("Data/" + kind + "/Scalar", "ScalarValueObjectType", vendor + 1, "Data/" + kind);
      variable("Data/" + kind + "/Scalar/Int32Value", "Data/" + kind + "/Scalar");
      variable("Data/" + kind + "/Scalar/DoubleValue", "Data/" + kind + "/Scalar");
    }

    assertThat(rules(build())).doesNotContainValue("REPEATED_LAYOUT")
        .containsEntry("Chiller", "ENTRY_POINT").containsEntry("Data/Static/Scalar", "VENDOR_TYPE");
  }

  @Test
  void theDemoServerLayoutGivesTheSameDevicesAsTheStructureRule() {
    folder("BACnet", OBJECTS);
    object("Device_1001", "BACnet");
    object("AHU1", "Device_1001");
    variable("SupplyTemp", "AHU1");
    folder("Favorites", OBJECTS, "Device_1001");
    variable("Loose", "Favorites");
    folder("Plant", OBJECTS);
    object("TT-101", "Plant");
    variable("Value", "TT-101");
    property("EngineeringUnits", "Value");

    DeviceIndex standard = build();
    DeviceIndex structure = DeviceIndex.build(nodes, kinds);

    assertThat(rules(standard)).isEqualTo(rules(structure))
        .containsExactlyInAnyOrderEntriesOf(Map.of("AHU1", "STRUCTURE", "Device_1001", "STRUCTURE", "TT-101", "STRUCTURE"));
    for (Device d : structure.devices()) {
      assertThat(members(standard.get(d.node().nodeId()).orElseThrow())).isEqualTo(members(d));
    }
  }

  /**
   * The OPC Foundation sample server's boilers: the boiler owns no variable itself, only parts of
   * vendor types; some parts own variables (controllers, transmitters), others only parts (pipes).
   */
  @Test
  void aVendorTypedAssemblyOfDevicesIsTheirParentDeviceAtEveryLevel() {
    String boiler = "urn:boiler";
    folder("Boilers", OBJECTS);
    typed("Boiler1", "BoilerType", "nsu=" + boiler + ";i=1132", "Boilers");
    typed("FC1001", "FlowControllerType", "nsu=" + boiler + ";i=1001", "Boiler1");
    property("SetPoint", "FC1001");
    typed("Pipe1001", "BoilerInputPipeType", "nsu=" + boiler + ";i=1002", "Boiler1");
    typed("FT1001", "FlowTransmitterType", "nsu=" + boiler + ";i=1003", "Pipe1001");
    variable("Output", "FT1001");
    typed("Shelf", "ShelfType", "nsu=" + boiler + ";i=1004", OBJECTS); // only organizes a device
    add("Shelf/FC9", "Object", "FlowControllerType", "nsu=" + boiler + ";i=1001", "Organizes", List.of(), "Shelf");
    property("SetPoint9", "Shelf/FC9");
    object("Plain", OBJECTS); // not a vendor type
    typed("Plain/FC8", "FlowControllerType", "nsu=" + boiler + ";i=1001", "Plain");
    property("SetPoint8", "Plain/FC8");

    DeviceIndex index = build();

    assertThat(rules(index)).containsOnlyKeys("Boiler1", "FC1001", "Pipe1001", "FT1001", "Shelf/FC9", "Plain/FC8")
        .containsEntry("Boiler1", "VENDOR_TYPE").containsEntry("Pipe1001", "VENDOR_TYPE");
    assertThat(index.get("Boiler1").orElseThrow().detection().reason())
        .isEqualTo("type BoilerType from namespace urn:boiler, with the devices FC1001, Pipe1001 as its parts");
    assertThat(index.get("Boiler1").orElseThrow().parentDeviceId()).isNull();
    assertThat(index.get("Boiler1").orElseThrow().members()).isEmpty();
    assertThat(index.get("FC1001").orElseThrow().parentDeviceId()).isEqualTo("Boiler1");
    assertThat(index.get("Pipe1001").orElseThrow().parentDeviceId()).isEqualTo("Boiler1");
    assertThat(index.get("FT1001").orElseThrow().parentDeviceId()).isEqualTo("Pipe1001");
    assertThat(index.get("Shelf/FC9").orElseThrow().parentDeviceId()).isNull();

    // Part of rule VENDOR_TYPE: off with it.
    DeviceIndex without = build(EnumSet.complementOf(EnumSet.of(DeviceRule.VENDOR_TYPE)), List.of());
    assertThat(without.get("Boiler1")).isEmpty();
    assertThat(without.get("Pipe1001")).isEmpty();
  }

  @Test
  void namespaceUrisAreReadFromExpandedNodeIds() {
    assertThat(DeviceClassifier.namespaceUri("nsu=urn:a;b;s=x;y")).isEqualTo("urn:a;b");
    assertThat(DeviceClassifier.namespaceUri("nsu=http://opcfoundation.org/UA/DI/;i=1002")).isEqualTo(DI);
    assertThat(DeviceClassifier.namespaceUri("i=58")).isNull();
    assertThat(DeviceClassifier.isVendorType("nsu=urn:vendor;i=1")).isTrue();
    assertThat(DeviceClassifier.isVendorType(di(1005))).isFalse();
    assertThat(DeviceClassifier.isVendorType("i=58")).isFalse();
  }
}
