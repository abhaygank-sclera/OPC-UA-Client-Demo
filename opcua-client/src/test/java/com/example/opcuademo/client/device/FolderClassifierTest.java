package com.example.opcuademo.client.device;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.config.DeviceRule;
import com.example.opcuademo.client.device.FolderClassifier.Category;
import com.example.opcuademo.client.device.FolderClassifier.Result;
import com.example.opcuademo.client.device.FolderClassifier.Rule;
import com.example.opcuademo.client.discovery.BrowsePathPattern;
import com.example.opcuademo.client.model.NodeSummary;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** Which folders hold the values of a device: each rule on its own, then the OPC Foundation sample server. */
class FolderClassifierTest {

  private static final String OBJECTS = "i=85";
  private static final String VENDOR = "nsu=urn:vendor;i=";

  /** FolderType and the subtypes of it these tests use: the sample server's pipes and drums are folders. */
  private static final Set<String> FOLDER_TYPES =
      Set.of("FolderType", "BoilerInputPipeType", "BoilerOutputPipeType", "BoilerDrumType");

  private final DeviceIndex.ObjectKinds kinds = new DeviceIndex.ObjectKinds() {
    @Override
    public boolean isFolder(NodeSummary object) {
      return FOLDER_TYPES.contains(object.typeDefinition());
    }

    @Override
    public boolean isExcluded(NodeSummary object) {
      return DeviceService.isExcludedTypeName(object.typeDefinition()) || "ServerControl".equals(object.displayName());
    }
  };

  private final List<NodeSummary> nodes = new ArrayList<>();

  private void add(String id, String nodeClass, String type, String typeId, String reference, String parent) {
    String parentPath = nodes.stream().filter(n -> n.nodeId().equals(parent)).map(NodeSummary::path)
        .findFirst().orElse("Objects");
    String name = id.substring(id.lastIndexOf('/') + 1);
    nodes.add(new NodeSummary(id, "2:" + name, name, nodeClass, parentPath + "/" + name, parent, List.of(parent),
        reference, type, typeId, List.of()));
  }

  private void folder(String id, String parent) {
    add(id, "Object", "FolderType", "i=61", "Organizes", parent);
  }

  private void object(String id, String parent) {
    add(id, "Object", "BaseObjectType", "i=58", "HasComponent", parent);
  }

  private void typed(String id, String type, String parent) {
    add(id, "Object", type, VENDOR + Math.abs(type.hashCode()), "HasComponent", parent);
  }

  private void variables(String parent, String... names) {
    for (String name : names) {
      add(parent + "/" + name, "Variable", "BaseDataVariableType", "i=63", "HasComponent", parent);
    }
  }

  private void properties(String parent, String... names) {
    for (String name : names) {
      add(parent + "/" + name, "Variable", "PropertyType", "i=68", "HasProperty", parent);
    }
  }

  private Map<String, Result> classify(String... devicePaths) {
    DeviceClassifier classifier = new DeviceClassifier(
        EnumSet.allOf(DeviceRule.class), BrowsePathPattern.compileAll(List.of(devicePaths)));
    return FolderClassifier.classify(nodes, DeviceIndex.build(nodes, kinds, classifier), kinds);
  }

  private static void assertResult(Result result, Category category, Rule rule) {
    assertThat(result).isNotNull();
    assertThat(result.rule()).as(result.toString()).isEqualTo(rule);
    assertThat(result.category()).isEqualTo(category);
    assertThat(result.reason()).isNotBlank();
  }

  @Test
  void partsOfATypedDeviceAreDeviceFoldersAlsoBelowFolderTypedPartsAndWithPropertiesAsValues() {
    folder("Boilers", OBJECTS);
    typed("Boiler1", "BoilerType", "Boilers");
    typed("FC", "FlowControllerType", "Boiler1");
    properties("FC", "Measurement", "SetPoint", "ControlOut");
    typed("Pipe", "BoilerInputPipeType", "Boiler1"); // a folder type, so no device itself
    typed("FT", "FlowTransmitterType", "Pipe");
    variables("FT", "Output");

    Map<String, Result> results = classify();

    assertThat(results).containsOnlyKeys("FC", "FT");
    assertResult(results.get("FC"), Category.DEVICE, Rule.TYPED_ASSEMBLY);
    assertResult(results.get("FT"), Category.DEVICE, Rule.TYPED_ASSEMBLY);
    assertThat(results.get("FT").reason()).isEqualTo("Part of Boiler1 (BoilerType)");
  }

  @Test
  void theLargerDeviceItselfIsADeviceFolderWhenItHoldsValues() {
    typed("Press", "PressType", OBJECTS);
    variables("Press", "Force");
    typed("Pump", "PumpType", "Press");
    variables("Pump", "Speed");

    assertResult(classify().get("Press"), Category.DEVICE, Rule.TYPED_ASSEMBLY);
    assertThat(classify().get("Press").reason()).isEqualTo("Press (PressType) is built from parts with types of their own");
  }

  @Test
  void aVendorTypeAloneOrAnOrganizedOneDoesNotProveADevice() {
    typed("MyDevice", "MyDeviceType", OBJECTS);
    variables("MyDevice", "MyLevel", "MySwitch", "MyMode");
    typed("Line", "LineType", OBJECTS);
    variables("Line", "Rate");
    add("Cell", "Object", "CellType", VENDOR + 9, "Organizes", "Line"); // grouped by the line, no part of it
    variables("Cell", "Load");

    assertResult(classify().get("MyDevice"), Category.UNKNOWN, Rule.NONE);
    assertThat(classify().get("MyDevice").reason())
        .isEqualTo("Has a type of its own (MyDeviceType), but nothing marks it as a device");
    assertThat(classify().get("MyDevice").evidence()).anyMatch(e -> e.contains("MyDeviceType"));
    assertResult(classify().get("Cell"), Category.UNKNOWN, Rule.NONE);
  }

  @Test
  void plainObjectsAndFoldersOfTagsAreUnknown() {
    object("AHU1", OBJECTS);
    variables("AHU1", "SupplyTemp", "ReturnTemp", "FanStatus");
    folder("Channel1", OBJECTS);
    variables("Channel1", "Tag1", "Tag2", "Tag3");

    assertResult(classify().get("AHU1"), Category.UNKNOWN, Rule.NONE);
    assertResult(classify().get("Channel1"), Category.UNKNOWN, Rule.NONE);
    assertThat(classify().get("AHU1").reason()).isEqualTo("No device marker and no type of its own");
    assertThat(classify().get("Channel1").reason()).isEqualTo("Not inside an Object that could be a device");
  }

  @Test
  void dataNamedAfterDataTypesIsSystemWhateverItsPropertiesUnitsAndRanges() {
    typed("Scalar", "ScalarValueObjectType", OBJECTS);
    properties("Scalar", "SimulationActive");
    variables("Scalar", "BooleanValue", "Int32Value", "DoubleValue");
    properties("Scalar/DoubleValue", "EURange", "EngineeringUnits");
    folder("Plain", OBJECTS);
    variables("Plain", "Boolean", "Int32", "Double");

    Result scalar = classify().get("Scalar");
    assertResult(scalar, Category.SYSTEM, Rule.DATA_TYPE_NAMES);
    assertThat(scalar.reason()).isEqualTo("All 3 variables are named after data types, e.g. BooleanValue");
    assertThat(scalar.evidence()).contains("Properties: 1 of 4 variables", "With a unit or range: 1 of 4 variables");
    assertResult(classify().get("Plain"), Category.SYSTEM, Rule.DATA_TYPE_NAMES);
  }

  @Test
  void dataNamedByAddressIsSystem() {
    typed("UInt32", "MemoryBufferType", OBJECTS);
    properties("UInt32", "StartAddress", "SizeInBytes");
    variables("UInt32", "00000000", "00000004", "0000000C");

    assertResult(classify().get("UInt32"), Category.SYSTEM, Rule.ADDRESS_NAMES);
  }

  @Test
  void namesDecideOnlyForTheWholeFolderAndFromThreeVariablesOn() {
    folder("Two", OBJECTS);
    variables("Two", "Int32Value", "DoubleValue");
    folder("Mixed", OBJECTS);
    variables("Mixed", "Int32Value", "DoubleValue", "BooleanValue", "Pressure");
    folder("BothKinds", OBJECTS);
    variables("BothKinds", "Int32Value", "DoubleValue", "00000004");
    folder("Words", OBJECTS);
    variables("Words", "facade", "decade", "accede"); // hexadecimal letters only: words, not addresses

    for (String id : List.of("Two", "Mixed", "BothKinds", "Words")) {
      assertResult(classify().get(id), Category.UNKNOWN, Rule.NONE);
    }
  }

  @Test
  void aDeviceMarkerBeatsTheNames() {
    object("DeviceSet", OBJECTS);
    object("Plc", "DeviceSet");
    object("ParameterSet", "Plc");
    variables("ParameterSet", "400001", "400002", "400003");
    folder("Gateway", OBJECTS);
    folder("Meter", "Gateway");
    variables("Meter", "400001", "400002", "400003");

    assertResult(classify().get("ParameterSet"), Category.DEVICE, Rule.DEVICE_MARKER);
    assertThat(classify().get("ParameterSet").reason()).startsWith("Belongs to Plc: child of Objects/DeviceSet");
    assertResult(classify().get("Meter"), Category.SYSTEM, Rule.ADDRESS_NAMES);
    assertResult(classify("Objects/Gateway/*").get("Meter"), Category.DEVICE, Rule.DEVICE_MARKER); // opcua.devices.paths
  }

  @Test
  void aPartBelowAMarkedDeviceFollowsIt() {
    object("DeviceSet", OBJECTS);
    object("Chiller", "DeviceSet");
    typed("Compressor", "CompressorType", "Chiller");
    variables("Compressor", "Speed");

    Result compressor = classify().get("Compressor");
    assertResult(compressor, Category.DEVICE, Rule.DEVICE_MARKER);
    assertThat(compressor.reason()).startsWith("Belongs to Chiller");
  }

  @Test
  void aFolderOfNameplatePropertiesIsMetadata() {
    object("DeviceSet", OBJECTS);
    object("Chiller", "DeviceSet");
    folder("Identification", "Chiller");
    properties("Identification", "Manufacturer", "SerialNumber", "YearOfConstruction");

    assertResult(classify().get("Identification"), Category.METADATA, Rule.NAMEPLATE_ONLY);
  }

  @Test
  void alarmsStateMachinesAndExcludedPathsAreSystem() {
    typed("Boiler1", "BoilerType", OBJECTS);
    typed("FC", "FlowControllerType", "Boiler1");
    properties("FC", "SetPoint");
    add("Simulation", "Object", "BoilerStateMachineType", VENDOR + 7, "HasComponent", "Boiler1");
    variables("Simulation", "CurrentState");
    object("ServerControl", OBJECTS);
    folder("Timers", "ServerControl");
    variables("Timers", "Interval");

    assertResult(classify().get("Simulation"), Category.SYSTEM, Rule.EXCLUDED);
    assertResult(classify().get("Timers"), Category.SYSTEM, Rule.EXCLUDED);
    assertResult(classify().get("FC"), Category.DEVICE, Rule.TYPED_ASSEMBLY);
  }

  /** The node inventory of opc.tcp://opcua.demo-this.com:51210/UA/SampleServer, taken on 2026-12-17. */
  @Test
  void onTheSampleServerTheBoilersAreDevicesAndTheTestDataAndMemoryAreNot() throws Exception {
    try (InputStream in = getClass().getResourceAsStream("/sample-server-nodes.json")) {
      nodes.addAll(new ObjectMapper().readValue(in, new TypeReference<List<NodeSummary>>() {}));
    }
    Map<String, String> byPath = new TreeMap<>();
    Map<String, Result> results = classify();
    nodes.stream().filter(n -> results.containsKey(n.nodeId()))
        .forEach(n -> byPath.put(n.path().substring("Objects/".length()), results.get(n.nodeId()).rule().name()));

    Map<String, String> expected = new TreeMap<>();
    for (String boiler : List.of("Boiler #1", "Boiler #2")) {
      for (String part : List.of("CCX001", "FCX001", "LCX001", "DrumX001/LIX001", "PipeX001/FTX001", "PipeX001/ValveX001",
          "PipeX002/FTX002")) {
        expected.put("Boilers/" + boiler + "/" + part, "TYPED_ASSEMBLY");
      }
    }
    for (String kind : List.of("Static", "Dynamic")) {
      for (String set : List.of("Scalar", "Array", "UserScalar", "UserArray", "AnalogScalar", "AnalogArray")) {
        expected.put("Data/" + kind + "/" + set, "DATA_TYPE_NAMES");
      }
    }
    expected.put("MemoryBuffers/UInt32", "ADDRESS_NAMES");
    expected.put("MemoryBuffers/Double", "ADDRESS_NAMES");
    assertThat(byPath).isEqualTo(expected);
  }
}
