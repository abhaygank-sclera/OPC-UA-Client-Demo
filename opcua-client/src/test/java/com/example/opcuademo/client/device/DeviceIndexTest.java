package com.example.opcuademo.client.device;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.device.DeviceIndex.Device;
import com.example.opcuademo.client.device.DeviceIndex.Kind;
import com.example.opcuademo.client.device.DeviceIndex.Member;
import com.example.opcuademo.client.model.NodeSummary;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class DeviceIndexTest {

  /** Folders by type name; alarms, state machines and Objects/ServerControl are excluded. */
  private static final DeviceIndex.ObjectKinds KINDS = new DeviceIndex.ObjectKinds() {
    @Override
    public boolean isFolder(NodeSummary object) {
      return "FolderType".equals(object.typeDefinition());
    }

    @Override
    public boolean isExcluded(NodeSummary object) {
      return "Objects/ServerControl".equals(object.path())
          || String.valueOf(object.typeDefinition()).endsWith("AlarmType")
          || String.valueOf(object.typeDefinition()).endsWith("StateMachineType");
    }
  };

  private final List<NodeSummary> nodes = new ArrayList<>();

  /** A node below its first parent; further parents are other references to it. */
  private NodeSummary add(String id, String nodeClass, String type, String reference, String... parents) {
    String first = parents[0];
    String parentPath = nodes.stream().filter(n -> n.nodeId().equals(first)).map(NodeSummary::path)
        .findFirst().orElse("Objects");
    NodeSummary node = new NodeSummary(id, "2:" + id, id, nodeClass, parentPath + "/" + id, first,
        List.of(parents), reference, type, null, null);
    nodes.add(node);
    return node;
  }

  private NodeSummary folder(String id, String... parents) {
    return add(id, "Object", "FolderType", "Organizes", parents);
  }

  private NodeSummary object(String id, String type, String... parents) {
    return add(id, "Object", type, "HasComponent", parents);
  }

  private NodeSummary variable(String id, String... parents) {
    return add(id, "Variable", "BaseDataVariableType", "HasComponent", parents);
  }

  private NodeSummary property(String id, String... parents) {
    return add(id, "Variable", "PropertyType", "HasProperty", parents);
  }

  private static Map<String, Kind> members(Device device) {
    return device.members().stream().collect(Collectors.toMap(Member::name, Member::kind));
  }

  private DeviceIndex build() {
    return DeviceIndex.build(nodes, KINDS);
  }

  @Test
  void aVariableBelongsToTheNearestNonFolderObjectEvenWhenAFolderReachedItFirst() {
    folder("Favorites", "i=85");
    folder("BACnet", "i=85");
    object("Device_1001", "BaseObjectType", "BACnet");
    object("AHU1", "BaseObjectType", "Device_1001");
    // Discovery met SupplyTemp below Favorites first: its shortest path is Objects/Favorites/SupplyTemp.
    variable("SupplyTemp", "Favorites", "AHU1");
    variable("ReturnTemp", "AHU1");
    property("EngineeringUnits", "SupplyTemp"); // metadata of a variable: belongs to no device

    DeviceIndex index = build();

    assertThat(index.devices()).extracting(d -> d.node().nodeId()).containsExactly("AHU1");
    assertThat(members(index.get("AHU1").orElseThrow()))
        .containsExactlyInAnyOrderEntriesOf(Map.of("SupplyTemp", Kind.VALUE, "ReturnTemp", Kind.VALUE));
    assertThat(index.variablesOutsideDevices()).isZero();
  }

  @Test
  void parameterSetAndFoldersBelowADeviceArePassedThroughAndPropertiesAreTold() {
    folder("DeviceSet", "i=85");
    object("Chiller-1", "BaseObjectType", "DeviceSet");
    object("ParameterSet", "BaseObjectType", "Chiller-1");
    folder("Identification", "Chiller-1");
    variable("CHWFlowRate", "ParameterSet");
    property("Manufacturer", "Chiller-1", "Identification");
    folder("TestFolder", "i=85");
    object("Pump1", "BaseObjectType", "TestFolder");
    variable("Pressure", "Pump1");
    folder("Motor", "Pump1");
    variable("RPM", "Motor");

    DeviceIndex index = build();

    assertThat(index.devices()).extracting(d -> d.node().nodeId()).containsExactly("Chiller-1", "Pump1");
    assertThat(members(index.get("Chiller-1").orElseThrow()))
        .containsExactlyInAnyOrderEntriesOf(Map.of("ParameterSet/CHWFlowRate", Kind.VALUE, "Manufacturer", Kind.PROPERTY));
    assertThat(members(index.get("Pump1").orElseThrow()))
        .containsExactlyInAnyOrderEntriesOf(Map.of("Pressure", Kind.VALUE, "Motor/RPM", Kind.VALUE));
  }

  @Test
  void variablesBelowFoldersOnlyAlarmsAndExcludedPathsBelongToNoDevice() {
    folder("Config", "i=85");
    variable("PollRate", "Config");
    folder("MyObjects", "i=85");
    object("MyDevice", "BaseObjectType", "MyObjects");
    variable("MySwitch", "MyDevice");
    object("MyLevelAlarm", "ExclusiveLevelAlarmType", "MyDevice");
    variable("AckedState", "MyLevelAlarm");
    object("LimitState", "ExclusiveLimitStateMachineType", "MyLevelAlarm");
    variable("CurrentState", "LimitState");
    object("Inner", "BaseObjectType", "MyLevelAlarm"); // a plain Object inside an alarm is no device either
    variable("InnerValue", "Inner");
    object("ServerControl", "SimulationControlType", "i=85");
    variable("PlaybackActive", "ServerControl");

    DeviceIndex index = build();

    assertThat(index.devices()).extracting(d -> d.node().nodeId()).containsExactly("MyDevice");
    assertThat(members(index.get("MyDevice").orElseThrow())).containsOnlyKeys("MySwitch");
    assertThat(index.variablesOutsideDevices()).isEqualTo(5);
  }

  @Test
  void aCycleOfReferencesEnds() {
    folder("Favorites", "i=85", "Device_1001");
    folder("BACnet", "i=85", "Favorites");
    object("Device_1001", "BaseObjectType", "BACnet");
    variable("Loose", "Favorites");
    variable("Status", "Device_1001");

    DeviceIndex index = build();

    // Favorites is organized by Device_1001, so the variable it organizes ends up in that device.
    assertThat(members(index.get("Device_1001").orElseThrow())).containsOnlyKeys("Status", "Favorites/Loose");
  }

  @Test
  void aNodeIsLookedUpByItsNodeIdAndNamesLoseTheirNamespaceIndex() {
    folder("Plant", "i=85");
    object("TT-101", "BaseObjectType", "Plant");
    variable("Value", "TT-101");

    DeviceIndex index = build();

    assertThat(index.get("TT-101")).isPresent();
    assertThat(index.get("Plant")).isEmpty();
    assertThat(DeviceIndex.name(index.get("TT-101").orElseThrow().node())).isEqualTo("TT-101");
  }
}
