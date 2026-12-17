package com.example.opcuademo.client.vdms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.FolderClassifier;
import com.example.opcuademo.client.discovery.NodeAttributeReader;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.OnDemandSensors;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.vdms.VdmsFolders.FolderSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Which nodes VDMS can onboard as a folder: Objects with Variables directly under them. */
class VdmsFoldersTest {

  private static NodeSummary node(String id, String nodeClass, String reference, String type, String... parents) {
    String name = id.substring(id.lastIndexOf('/') + 1);
    return new NodeSummary(id, "2:" + name, name, nodeClass, "Objects/" + id, parents.length == 0 ? null : parents[0],
        List.of(parents), reference, type, null, List.of());
  }

  // A boiler folder holding a controller whose values are properties (as on the OPC Foundation
  // sample server), a level indicator whose output has EURange metadata, and an empty pipe.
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
      node("Shared", "Variable", "Organizes", "BaseDataVariableType", "Boilers/Boiler1/LI", "Boilers/Boiler1/FC"));

  @Test
  void onlyObjectsWithVariablesDirectlyUnderThemAreFolders() {
    List<FolderSummary> folders = VdmsFolders.folders(nodes, Set.of("Boilers/Boiler1/LI"), Map.of(
        "Boilers/Boiler1/LI", new FolderClassifier.Result(FolderClassifier.Category.DEVICE,
            FolderClassifier.Rule.TYPED_ASSEMBLY, "Part of Boiler1", List.of("seen"))));

    assertThat(folders).extracting(FolderSummary::nodeId)
        .as("by path; Boilers, Boiler1 and the pipe hold no values directly; a Variable is never a folder")
        .containsExactly("Boilers/Boiler1/FC", "Boilers/Boiler1/LI");
    FolderSummary fc = folders.get(0);
    assertThat(fc.variables()).as("properties count, and a variable shared by two folders is in both").isEqualTo(4);
    assertThat(fc.names()).hasSize(4).contains("Measurement", "Shared");
    assertThat(fc.device()).isFalse();
    assertThat(fc.category()).as("a folder without a category is still listed").isEqualTo(FolderClassifier.Category.UNKNOWN);
    FolderSummary li = folders.get(1);
    assertThat(li.variables()).as("EURange is metadata of Output, not a value of LI").isEqualTo(2);
    assertThat(li.device()).isTrue();
    assertThat(li.path()).isEqualTo("Objects/Boilers/Boiler1/LI");
    assertThat(li.category()).isEqualTo(FolderClassifier.Category.DEVICE);
    assertThat(li.reason()).isEqualTo("Part of Boiler1");
  }

  @Test
  void anEmptyInventoryHasNoFolders() {
    assertThat(VdmsFolders.folders(List.of(), Set.of(), Map.of())).isEmpty();
  }

  /**
   * VDMS pushed its points before discovery had browsed them (right after the client started), so the
   * claim names SetPoint by its NodeId with no path. The folder VDMS stores must not take that name.
   */
  @Test
  void aFolderTakesNamesFromTheInventoryNotFromAnEarlyClaim() {
    OpcUaMetrics metrics = new OpcUaMetrics(new SimpleMeterRegistry());
    SensorRegistry sensors = new SensorRegistry(event -> { }, metrics);
    NodeRegistry inventory = new NodeRegistry(metrics);
    NodeAttributeReader reader = mock(NodeAttributeReader.class);
    OnDemandSensors onDemand = new OnDemandSensors(sensors, inventory, reader);
    String setPoint = "Boilers/Boiler1/FC/SetPoint";
    sensors.acquire("vdms:cfg", List.of(onDemand.definition(setPoint, null, "onboarded in VDMS")));
    inventory.replaceAll(nodes);

    when(reader.readValues(anyList())).thenAnswer(call -> {
      Map<String, DataValueDto> values = new HashMap<>();
      for (Object id : (List<?>) call.getArgument(0)) {
        values.put((String) id, new DataValueDto((String) id, 1.5, "Double", null, null, null, null));
      }
      return values;
    });
    DeviceService devices = mock(DeviceService.class);
    when(devices.list()).thenThrow(new IllegalStateException("no devices"));
    OpcUaConnectionManager connection = mock(OpcUaConnectionManager.class);
    VdmsFolders folders = new VdmsFolders(inventory, sensors, onDemand, reader,
        new VdmsOnboarding(sensors, inventory, devices, connection), devices, connection);

    VdmsOnboarding.Asset folder = folders.folder("Boilers/Boiler1/FC").folder();

    assertThat(folder.points()).filteredOn(p -> p.nodeId().equals(setPoint)).singleElement().satisfies(p -> {
      assertThat(p.name()).isEqualTo("SetPoint");
      assertThat(p.displayName()).isEqualTo("SetPoint");
      assertThat(p.browsePath()).isEqualTo("Objects/Boilers/Boiler1/FC/SetPoint");
    });
    assertThat(folder.points()).extracting(VdmsOnboarding.Point::name)
        .containsExactly("ControlOut", "Measurement", "SetPoint", "Shared");
  }
}
