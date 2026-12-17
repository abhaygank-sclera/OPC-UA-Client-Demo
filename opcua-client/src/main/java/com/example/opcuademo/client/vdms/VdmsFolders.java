package com.example.opcuademo.client.vdms;

import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.FolderClassifier;
import com.example.opcuademo.client.discovery.NodeAttributeReader;
import com.example.opcuademo.client.discovery.NodeNotFoundException;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.OnDemandSensors;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The folders VDMS onboards: a VDMS configuration is one folder of the server, and its variables are
 * the Variables directly under it, properties included. A "folder" is any Object with at least one
 * such Variable, however deep it is in the tree: a FolderType, a device or any other Object.
 * Variables below a Variable (EngineeringUnits, EURange) are its metadata, not values of the folder.
 *
 * <p>Both answers come from the node inventory of the last discovery run, so they are empty while
 * the first run is still going.
 */
@Service
public class VdmsFolders {

  private static final Logger log = LoggerFactory.getLogger(VdmsFolders.class);
  private static final String REASON = "A variable of a folder onboarded in VDMS";
  /** How many variable names a folder lists as a hint. */
  private static final int NAME_HINTS = 4;
  private static final FolderClassifier.Result NOT_CLASSIFIED = new FolderClassifier.Result(
      FolderClassifier.Category.UNKNOWN, FolderClassifier.Rule.NONE, "Not classified", List.of());

  /**
   * One folder with values.
   *
   * @param path the browse path, e.g. {@code Objects/Boilers/Boiler #1/FCX001}
   * @param device whether device detection found the Object
   * @param variables how many Variables are directly under it
   * @param names the first few of their display names
   * @param category whether the folder holds the values of a device (see {@link FolderClassifier}); it only
   *     helps to choose, every folder can be onboarded
   * @param rule the rule that gave the category
   * @param reason what that rule found, in words
   * @param evidence what else is known about the folder
   */
  public record FolderSummary(
      String nodeId, String path, String displayName, String typeDefinition, boolean device, int variables,
      List<String> names, FolderClassifier.Category category, FolderClassifier.Rule rule, String reason,
      List<String> evidence) {}

  /**
   * Body of {@code GET /api/vdms/folders}.
   *
   * @param discoveredAt when the node inventory was taken; null while the first discovery runs
   */
  public record Folders(String endpointUrl, Instant discoveredAt, List<FolderSummary> folders) {}

  /**
   * Body of {@code GET /api/vdms/folder}: the folder as one {@code opcua_asset} with its variables
   * as points, and their current values.
   *
   * @param values the current values by NodeId, read with maxAge 0
   */
  public record Folder(String endpointUrl, VdmsOnboarding.Asset folder, Map<String, DataValueDto> values) {}

  private final NodeRegistry nodes;
  private final SensorRegistry sensors;
  private final OnDemandSensors onDemand;
  private final NodeAttributeReader reader;
  private final VdmsOnboarding onboarding;
  private final DeviceService devices;
  private final OpcUaConnectionManager connection;

  public VdmsFolders(
      NodeRegistry nodes, SensorRegistry sensors, OnDemandSensors onDemand, NodeAttributeReader reader,
      VdmsOnboarding onboarding, DeviceService devices, OpcUaConnectionManager connection) {
    this.nodes = nodes;
    this.sensors = sensors;
    this.onDemand = onDemand;
    this.reader = reader;
    this.onboarding = onboarding;
    this.devices = devices;
    this.connection = connection;
  }

  /** Every folder with values, by browse path. */
  public Folders folders() {
    return new Folders(endpointUrl(), nodes.updatedAt(), folders(nodes.all(), deviceIds(), categories()));
  }

  /**
   * The folders of a node inventory: every Object with Variables directly under it.
   *
   * @param deviceIds the Objects device detection found
   * @param categories the category of each folder; one without is UNKNOWN
   */
  static List<FolderSummary> folders(
      Collection<NodeSummary> all, Set<String> deviceIds, Map<String, FolderClassifier.Result> categories) {
    Map<String, List<NodeSummary>> variablesOf = variablesByParent(all);
    List<FolderSummary> list = new ArrayList<>();
    for (NodeSummary node : all) {
      List<NodeSummary> variables = variablesOf.get(node.nodeId());
      if (!"Object".equals(node.nodeClass()) || variables == null) {
        continue;
      }
      List<String> names = variables.stream().sorted(Comparator.comparing(NodeSummary::path))
          .limit(NAME_HINTS).map(VdmsFolders::label).toList();
      FolderClassifier.Result c = categories.getOrDefault(node.nodeId(), NOT_CLASSIFIED);
      list.add(new FolderSummary(node.nodeId(), node.path(), label(node), node.typeDefinition(),
          deviceIds.contains(node.nodeId()), variables.size(), names, c.category(), c.rule(), c.reason(), c.evidence()));
    }
    list.sort(Comparator.comparing(FolderSummary::path));
    return list;
  }

  /**
   * One folder: its variables with their definitions (discovery's when it has one) and current
   * values, in the form VDMS stores.
   *
   * @throws NodeNotFoundException if discovery did not find the node
   * @throws IllegalArgumentException if it is not an Object or has no Variables directly under it
   */
  public Folder folder(String nodeId) {
    NodeSummary folder = nodes.get(nodeId).orElseThrow(() -> new NodeNotFoundException(nodeId));
    if (!"Object".equals(folder.nodeClass())) {
      throw new IllegalArgumentException(label(folder) + " is a " + folder.nodeClass() + ", not a folder (an Object)");
    }
    List<NodeSummary> variables = variablesByParent(nodes.all()).getOrDefault(folder.nodeId(), List.of());
    if (variables.isEmpty()) {
      throw new IllegalArgumentException(label(folder) + " has no variables directly under it");
    }
    List<String> ids = variables.stream().map(NodeSummary::nodeId).toList();
    Map<String, DataValueDto> values = reader.readValues(ids);

    List<SensorDefinition> definitions = new ArrayList<>(ids.size());
    List<String> withoutAccess = new ArrayList<>();
    for (String id : ids) {
      // Names and paths always come from the inventory, never from a definition made on demand before
      // discovery had browsed the node: VDMS stores them.
      SensorDefinition d = onDemand.named(
          sensors.get(id).orElseGet(() -> onDemand.definition(id, values.get(id), REASON)));
      definitions.add(d);
      // An on-demand definition has no access levels (an empty list): read them, so VDMS knows
      // which variables are writable.
      if (d.accessLevel() == null || d.accessLevel().isEmpty() || d.userAccessLevel() == null) {
        withoutAccess.add(id);
      }
    }
    if (!withoutAccess.isEmpty()) {
      Map<String, NodeAttributeReader.AccessLevels> access = Map.of();
      try {
        access = reader.readAccessLevels(withoutAccess);
      } catch (RuntimeException e) {
        log.debug("Access levels of {} variables of {} not read: {}", withoutAccess.size(), nodeId, e.toString());
      }
      for (int i = 0; i < definitions.size(); i++) {
        NodeAttributeReader.AccessLevels a = access.get(definitions.get(i).nodeId());
        if (a != null) {
          definitions.set(i, definitions.get(i).withAccessLevels(a.accessLevel(), a.userAccessLevel()));
        }
      }
    }
    boolean device = deviceIds().contains(folder.nodeId());
    return new Folder(endpointUrl(), onboarding.assetFor(folder, device, definitions), values);
  }

  /** Variables by the Objects (and Variables) they are directly under, each once per parent. */
  private static Map<String, List<NodeSummary>> variablesByParent(Collection<NodeSummary> all) {
    Map<String, List<NodeSummary>> byParent = new HashMap<>();
    for (NodeSummary node : all) {
      if (!"Variable".equals(node.nodeClass())) {
        continue;
      }
      List<String> parents = node.parentNodeIds() == null || node.parentNodeIds().isEmpty()
          ? (node.parentNodeId() == null ? List.of() : List.of(node.parentNodeId()))
          : node.parentNodeIds();
      for (String parent : parents.stream().distinct().toList()) {
        byParent.computeIfAbsent(parent, p -> new ArrayList<>()).add(node);
      }
    }
    return byParent;
  }

  private Set<String> deviceIds() {
    try {
      return devices.list().devices().stream().map(d -> d.nodeId()).collect(Collectors.toSet());
    } catch (RuntimeException e) {
      log.debug("Devices not known: {}", e.toString());
      return Set.of();
    }
  }

  private Map<String, FolderClassifier.Result> categories() {
    try {
      return devices.folderCategories();
    } catch (RuntimeException e) {
      log.debug("Folders not classified: {}", e.toString());
      return Map.of();
    }
  }

  private String endpointUrl() {
    ConnectionTarget target = connection.getTarget();
    return target == null ? null : target.endpointUrl();
  }

  private static String label(NodeSummary node) {
    if (node.displayName() != null && !node.displayName().isBlank()) {
      return node.displayName();
    }
    String path = node.path() == null ? node.nodeId() : node.path();
    return path.substring(path.lastIndexOf('/') + 1);
  }
}
