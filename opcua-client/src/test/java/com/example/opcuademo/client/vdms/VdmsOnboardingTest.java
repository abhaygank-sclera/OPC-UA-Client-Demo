package com.example.opcuademo.client.vdms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.DeviceService.DeviceDetails;
import com.example.opcuademo.client.device.DeviceService.DeviceRef;
import com.example.opcuademo.client.device.DeviceService.DeviceSummary;
import com.example.opcuademo.client.device.DeviceService.DeviceVariable;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.EngineeringUnitsInfo;
import com.example.opcuademo.client.model.EuRange;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.ValueKind;
import com.example.opcuademo.client.vdms.VdmsOnboarding.Asset;
import com.example.opcuademo.client.vdms.VdmsOnboarding.Assets;
import com.example.opcuademo.client.vdms.VdmsOnboarding.FolderDevice;
import com.example.opcuademo.client.vdms.VdmsOnboarding.Point;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

/** The onboarding data VDMS stores: grouping into assets and the conversions to the schema's forms. */
class VdmsOnboardingTest {

  private static final String NS = "nsu=urn:vendor;s=";

  private static SensorDefinition sensor(String id, String path) {
    return new SensorDefinition(NS + id, id, id + " display", List.of(path), "Double", "i=11", ValueKind.NUMERIC,
        "AnalogItemType", "i=2368", new EngineeringUnitsInfo("°C", "degree Celsius", 4408, "http://www.opcfoundation.org/UA/units/un/cefact"),
        new EuRange(-50.0, 150.0), List.of("CurrentRead", "CurrentWrite"), "Supply temperature",
        DetectionRule.TYPE_DEFINITION, "AnalogItemType",
        -1, null, List.of("CurrentRead"), 100.0, true, new EuRange(-100.0, 200.0), Map.of("0", "Off", "1", "Auto"),
        "Average of three probes");
  }

  private static NodeSummary node(String id, String browseName, String nodeClass, String path, String parent,
      List<String> eventNotifier) {
    return new NodeSummary(NS + id, browseName, browseName.substring(browseName.indexOf(':') + 1), nodeClass, path,
        parent, null, "Organizes", "BaseObjectType", "i=58", List.of(), "about " + id, eventNotifier, null, null);
  }

  @Test
  void pointsGoToTheirDeviceOrElseToTheirParentNode() {
    SensorDefinition inDevice = sensor("Chiller/Temp", "Objects/DeviceSet/Chiller/Temp");
    SensorDefinition inFolder = sensor("Plant/Pressure", "Objects/Plant/Pressure");
    SensorRegistry sensors = mock(SensorRegistry.class);
    when(sensors.all()).thenReturn(List.of(inDevice, inFolder));
    NodeRegistry nodes = mock(NodeRegistry.class);
    when(nodes.get(NS + "Chiller")).thenReturn(Optional.of(
        node("Chiller", "3:Chiller", "Object", "Objects/DeviceSet/Chiller", NS + "DeviceSet", List.of("SubscribeToEvents"))));
    when(nodes.get(NS + "Plant")).thenReturn(Optional.of(node("Plant", "3:Plant", "Object", "Objects/Plant", "i=85", List.of())));
    when(nodes.get(NS + "Plant/Pressure")).thenReturn(Optional.of(
        node("Plant/Pressure", "3:Pressure", "Variable", "Objects/Plant/Pressure", NS + "Plant", null)));
    when(nodes.get(NS + "Chiller/Temp")).thenReturn(Optional.empty());
    when(nodes.updatedAt()).thenReturn(Instant.parse("2026-12-14T10:00:00Z"));
    DeviceService devices = mock(DeviceService.class);
    DeviceRef chiller = new DeviceRef(NS + "Chiller", "Chiller", "Objects/DeviceSet/Chiller");
    when(devices.devicesByVariable()).thenReturn(Map.of(inDevice.nodeId(), chiller));
    when(devices.details(NS + "Chiller")).thenReturn(new DeviceDetails(null, List.of(), List.of(
        property("Manufacturer", "AirWorks"), property("Identification/SerialNumber", "AW-1"), property("AssetId", "A-1")),
        List.of(), List.of(), Instant.now(), null));
    OpcUaConnectionManager connection = mock(OpcUaConnectionManager.class);
    ConnectionTarget target = mock(ConnectionTarget.class);
    when(target.endpointUrl()).thenReturn("opc.tcp://test:4840");
    when(connection.getTarget()).thenReturn(target);

    Assets result = new VdmsOnboarding(sensors, nodes, devices, connection).assets();

    assertThat(result.endpointUrl()).isEqualTo("opc.tcp://test:4840");
    assertThat(result.points()).isEqualTo(2);
    assertThat(result.assets()).extracting(Asset::browsePath).containsExactly("Objects/DeviceSet/Chiller", "Objects/Plant");

    Asset device = result.assets().get(0);
    assertThat(device.kind()).isEqualTo("device");
    assertThat(device.name()).as("no namespace index").isEqualTo("Chiller");
    assertThat(device.namespaceUri()).isEqualTo("urn:vendor");
    assertThat(device.nodeInfo()).containsEntry("browseName", "Chiller").containsEntry("eventNotifier", true)
        .containsEntry("description", "about Chiller").containsEntry("typeDefinition", "i=58")
        .containsEntry("identifierType", "String")
        .containsEntry("deviceInfo", Map.of("manufacturer", "AirWorks", "serialNumber", "AW-1"))
        .as("only a folder VDMS onboards has it").doesNotContainKey("device");
    assertThat(device.points()).extracting(Point::nodeId).containsExactly(inDevice.nodeId());

    Asset folder = result.assets().get(1);
    assertThat(folder.kind()).isEqualTo("parent");
    assertThat(folder.nodeId()).isEqualTo(NS + "Plant");
    assertThat(folder.nodeInfo()).containsEntry("eventNotifier", false).doesNotContainKey("deviceInfo");
    assertThat(folder.points()).extracting(Point::browsePath).containsExactly("Objects/Plant/Pressure");
  }

  private static Asset folder(FolderDevice device, DeviceDetails details) {
    NodeSummary parameterSet = node("Chiller/ParameterSet", "3:ParameterSet", "Object",
        "Objects/DeviceSet/Chiller/ParameterSet", NS + "Chiller", List.of());
    NodeRegistry nodes = mock(NodeRegistry.class);
    when(nodes.get(parameterSet.nodeId())).thenReturn(Optional.of(parameterSet));
    DeviceService devices = mock(DeviceService.class);
    when(devices.details(NS + "Chiller")).thenReturn(details);
    return new VdmsOnboarding(mock(SensorRegistry.class), nodes, devices, mock(OpcUaConnectionManager.class))
        .assetFor(parameterSet, device,
            List.of(sensor("Chiller/ParameterSet/Temp", "Objects/DeviceSet/Chiller/ParameterSet/Temp")));
  }

  private static DeviceDetails chiller(String readError, DeviceVariable... properties) {
    return new DeviceDetails(new DeviceSummary(NS + "Chiller", "Chiller", "Chiller-1", "Objects/DeviceSet/Chiller",
        "ChillerType", "ENTRY_POINT", "child of DI DeviceSet", NS + "Plant", 3, 1, 0, 0),
        List.of(), List.of(properties), List.of(), List.of(), Instant.now(), readError);
  }

  @Test
  void aSubfolderIsDescribedByTheDeviceAboveIt() {
    Asset asset = folder(new FolderDevice(true, false, NS + "Chiller", "Plant 1"),
        chiller(null, property("Identification/SerialNumber", "AW-1"), property("AssetId", "A-1")));

    assertThat(asset.kind()).as("the folder itself is no device").isEqualTo("object");
    assertThat(asset.browsePath()).isEqualTo("Objects/DeviceSet/Chiller/ParameterSet");
    assertThat(asset.nodeInfo()).containsEntry("deviceInfo", Map.of("serialNumber", "AW-1"));
    assertThat(asset.nodeInfo().get("device")).isEqualTo(Map.of("name", "Chiller-1", "type", "ChillerType",
        "path", "Objects/DeviceSet/Chiller", "partOf", "Plant 1", "assetId", "A-1"));
  }

  @Test
  void aPartWithoutANameplateOnlyNamesTheLargerDevice() {
    Asset asset = folder(new FolderDevice(true, false, NS + "Chiller", "Plant 1"), chiller(null));

    assertThat(asset.nodeInfo()).as("nothing is taken from Plant 1").doesNotContainKey("deviceInfo");
    assertThat(asset.nodeInfo().get("device")).asInstanceOf(InstanceOfAssertFactories.MAP)
        .containsEntry("partOf", "Plant 1").containsEntry("assetId", null);
  }

  @Test
  void aFolderWithoutADeviceSaysSoAndAnUnknownOneIsLeftOut() {
    assertThat(folder(new FolderDevice(true, false, null, null), null).nodeInfo())
        .containsEntry("device", null).doesNotContainKey("deviceInfo");
    assertThat(folder(FolderDevice.NOT_KNOWN, null).nodeInfo()).doesNotContainKey("device");
    assertThat(folder(new FolderDevice(true, false, NS + "Chiller", null), chiller("not connected")).nodeInfo())
        .as("its nameplate could not be read").doesNotContainKey("device");
  }

  @Test
  void aPointCarriesTheVariableNodeInfoOfTheSchema() {
    Point p = VdmsOnboarding.point(sensor("Temp", "Objects/A/Temp"), null);

    assertThat(p.namespaceUri()).isEqualTo("urn:vendor");
    assertThat(p.unit()).isEqualTo("°C");
    assertThat(p.dataType()).isEqualTo("Double");
    assertThat(p.nodeInfo())
        .containsEntry("nodeClass", "Variable")
        .containsEntry("dataTypeNodeId", "i=11")
        .containsEntry("valueRank", -1)
        .containsEntry("accessLevel", 3)
        .containsEntry("userAccessLevel", 1)
        .containsEntry("minimumSamplingInterval", 100.0)
        .containsEntry("historizing", true)
        .containsEntry("engineeringUnits", Map.of("unitId", 4408, "displayName", "°C"))
        .containsEntry("euRange", Map.of("low", -50.0, "high", 150.0))
        .containsEntry("instrumentRange", Map.of("low", -100.0, "high", 200.0))
        .containsEntry("stateLabels", Map.of("0", "Off", "1", "Auto"))
        .containsEntry("definition", "Average of three probes")
        .doesNotContainKey("nameplate");
  }

  @Test
  void onlyANameplatePropertyIsMarkedAsOne() {
    assertThat(VdmsOnboarding.point(typed("Manufacturer", "PropertyType"), null).nodeInfo()).containsEntry("nameplate", true);
    assertThat(VdmsOnboarding.point(typed("SetPoint", "PropertyType"), null).nodeInfo())
        .as("a Property that is a value").doesNotContainKey("nameplate");
    assertThat(VdmsOnboarding.point(typed("Manufacturer", "BaseDataVariableType"), null).nodeInfo())
        .as("a data variable with a nameplate name").doesNotContainKey("nameplate");
  }

  private static SensorDefinition typed(String name, String type) {
    return new SensorDefinition(NS + name, "2:" + name, name, List.of("Objects/Pump/" + name), "String", "i=12", null,
        type, null, null, null, List.of(), null, DetectionRule.ON_DEMAND, "asked for");
  }

  @Test
  void conversions() {
    assertThat(VdmsOnboarding.plainName("2:Temperature")).isEqualTo("Temperature");
    assertThat(VdmsOnboarding.plainName("Temperature")).isEqualTo("Temperature");
    assertThat(VdmsOnboarding.plainName("Pump:Speed")).as("not an index").isEqualTo("Pump:Speed");
    assertThat(VdmsOnboarding.accessLevel(List.of("CurrentRead", "HistoryRead"))).isEqualTo(5);
    assertThat(VdmsOnboarding.accessLevel(null)).isNull();
    assertThat(VdmsOnboarding.eventNotifier(List.of())).isFalse();
    assertThat(VdmsOnboarding.eventNotifier(null)).isNull();
    assertThat(VdmsOnboarding.namespaceUri("nsu=http://example.com/plant/;i=7")).isEqualTo("http://example.com/plant/");
    assertThat(VdmsOnboarding.namespaceUri("i=85")).isEqualTo(VdmsOnboarding.OPC_UA_NAMESPACE);
    assertThat(VdmsOnboarding.namespaceUri("not a node")).isNull();
  }

  private static DeviceVariable property(String name, String value) {
    return new DeviceVariable(NS + name, name, name, "Objects/DeviceSet/Chiller/" + name, "PropertyType", "HasProperty",
        true, "String", null, null, List.of("CurrentRead"), null, false, "NOT_MONITORED",
        new DataValueDto(NS + name, value, "String", null, null, null, null));
  }
}
