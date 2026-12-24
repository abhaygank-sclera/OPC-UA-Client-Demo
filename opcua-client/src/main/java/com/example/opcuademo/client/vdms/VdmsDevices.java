package com.example.opcuademo.client.vdms;

import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.DeviceService.DeviceRef;
import com.example.opcuademo.client.device.DeviceService.DeviceSummary;
import com.example.opcuademo.client.device.FolderClassifier;
import com.example.opcuademo.client.device.FolderClassifier.Category;
import com.example.opcuademo.client.discovery.NodeAttributeReader;
import com.example.opcuademo.client.discovery.NodeNotFoundException;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.OnDemandSensors;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.vdms.VdmsOnboarding.FolderDevice;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The devices VDMS onboards: a VDMS configuration is one device of the server with all its parts (a
 * boiler with its pipes' transmitters, its drum's level indicator, its controllers), and its variables
 * are those of every part. Each part becomes an {@code opcua_asset} and keeps its own variables, so
 * VDMS can show a variable with the part it belongs to.
 *
 * <p>The devices are those device detection finds, outermost first: a device with no device above it
 * is listed, the devices below it are its parts. Folders with variables that belong to no device are
 * listed too, each on its own, so every variable can be onboarded. Any Object can still be asked for:
 * one that is no device is read as before, as one folder with the Variables directly under it (VDMS
 * configurations made before devices were listed).
 *
 * <p>Both answers come from the node inventory of the last discovery run, so they are empty while the
 * first run is still going.
 */
@Service
public class VdmsDevices {

  private static final Logger log = LoggerFactory.getLogger(VdmsDevices.class);
  private static final String REASON = "A variable of a device onboarded in VDMS";
  /** How many names (of parts, or of variables) an entry lists as a hint. */
  private static final int NAME_HINTS = 4;
  private static final FolderClassifier.Result NOT_CLASSIFIED = new FolderClassifier.Result(
      Category.UNKNOWN, FolderClassifier.Rule.NONE, "Not classified", List.of());

  /**
   * One device, or one folder of variables that belong to no device.
   *
   * @param path the browse path, e.g. {@code Objects/Boilers/Boiler #1}
   * @param device true for a device with its parts, false for a folder of variables outside devices
   * @param detectedBy the device rule that found it (null for a folder)
   * @param parts how many parts it has, itself included (1 for a folder)
   * @param variables how many variables its parts hold in total (for a folder: those directly under it)
   * @param names the first few names of its parts (as in their browse paths), or of its variables when it has no
   *     other part
   * @param category whether it holds the values of a device (see {@link FolderClassifier}), from its
   *     folders: DEVICE when one of them is, else UNKNOWN when one is, else SYSTEM or METADATA. It only
   *     helps to choose, everything can be onboarded
   * @param rule the folder rule that gave the category
   * @param reason what that rule found, in words
   * @param evidence what else is known
   */
  public record DeviceOption(
      String nodeId, String path, String displayName, String typeDefinition, boolean device, String detectedBy,
      int parts, int variables, List<String> names, Category category, FolderClassifier.Rule rule,
      String reason, List<String> evidence) {}

  /**
   * Body of {@code GET /api/vdms/devices}.
   *
   * @param discoveredAt when the node inventory was taken; null while the first discovery runs
   * @param typesPending the server's type hierarchy is still being read: some parts may turn out to be
   *     folders, so nothing should be onboarded from this list yet
   */
  public record Devices(
      String endpointUrl, Instant discoveredAt, boolean typesPending, List<DeviceOption> devices) {}

  /**
   * One part of a device as an {@code opcua_asset} with its own variables as points.
   *
   * @param parentNodeId the part it belongs to inside the device; null for the device itself
   */
  public record Part(String parentNodeId, VdmsOnboarding.Asset asset) {}

  /**
   * Body of {@code GET /api/vdms/device}: the device first, then its parts by browse path, and the
   * current values of all their variables.
   *
   * @param typesPending as in {@link Devices}: the values are right, but the parts are not final
   * @param values the current values by NodeId, read with maxAge 0
   */
  public record DeviceAssets(
      String endpointUrl, String nodeId, boolean typesPending, List<Part> parts, Map<String, DataValueDto> values) {}

  private final NodeRegistry nodes;
  private final SensorRegistry sensors;
  private final OnDemandSensors onDemand;
  private final NodeAttributeReader reader;
  private final VdmsOnboarding onboarding;
  private final DeviceService devices;
  private final OpcUaConnectionManager connection;

  public VdmsDevices(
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

  // region list

  /** Every device with its parts, and every folder of variables outside devices, by browse path. */
  public Devices devices() {
    Known known = known();
    return new Devices(endpointUrl(), nodes.updatedAt(), known.typesPending(),
        options(nodes.all(), known.devices(), known.deviceOfVariable(), known.categories()));
  }

  /**
   * The devices of a node inventory, outermost first, and the folders whose variables belong to no device.
   *
   * @param devices the devices device detection found
   * @param deviceOfVariable the device of each variable that belongs to one
   * @param categories the category of each folder (an Object with Variables directly under it); one
   *     without is UNKNOWN
   */
  static List<DeviceOption> options(
      Collection<NodeSummary> all, List<DeviceSummary> devices, Map<String, DeviceRef> deviceOfVariable,
      Map<String, FolderClassifier.Result> categories) {
    Map<String, DeviceSummary> byId = byId(devices);
    Map<String, NodeSummary> nodeById = new HashMap<>();
    all.forEach(n -> nodeById.putIfAbsent(n.nodeId(), n));
    Map<String, List<NodeSummary>> variablesOf = variablesByParent(all);

    // The device each device belongs to in the end, and the folders that decide its category.
    Map<String, String> topOf = new HashMap<>();
    byId.keySet().forEach(id -> topOf.put(id, top(id, byId)));
    Map<String, List<DeviceSummary>> partsOf = new LinkedHashMap<>();
    devices.stream().sorted(Comparator.comparing(VdmsDevices::pathOf))
        .forEach(d -> partsOf.computeIfAbsent(topOf.get(d.nodeId()), k -> new ArrayList<>()).add(d));
    Map<String, List<NodeSummary>> foldersOf = new HashMap<>();
    List<NodeSummary> loose = new ArrayList<>();
    for (NodeSummary node : all) {
      List<NodeSummary> variables = variablesOf.get(node.nodeId());
      if (!"Object".equals(node.nodeClass()) || variables == null) {
        continue;
      }
      if (byId.containsKey(node.nodeId())) {
        foldersOf.computeIfAbsent(topOf.get(node.nodeId()), k -> new ArrayList<>()).add(node);
        continue;
      }
      Set<String> tops = new HashSet<>();
      boolean outside = false;
      for (NodeSummary v : variables) {
        DeviceRef ref = deviceOfVariable.get(v.nodeId());
        if (ref == null || !topOf.containsKey(ref.nodeId())) {
          outside = true;
        } else {
          tops.add(topOf.get(ref.nodeId()));
        }
      }
      if (outside) {
        loose.add(node);
      } else if (tops.size() == 1) {
        foldersOf.computeIfAbsent(tops.iterator().next(), k -> new ArrayList<>()).add(node);
      }
    }

    Map<String, Integer> variablesOfDevice = new HashMap<>();
    Map<String, List<String>> variableNamesOfDevice = new HashMap<>();
    deviceOfVariable.forEach((variableId, ref) -> {
      variablesOfDevice.merge(ref.nodeId(), 1, Integer::sum);
      NodeSummary v = nodeById.get(variableId);
      variableNamesOfDevice.computeIfAbsent(ref.nodeId(), k -> new ArrayList<>())
          .add(v == null ? variableId : v.path() == null ? label(v) : v.path());
    });

    List<DeviceOption> list = new ArrayList<>();
    partsOf.forEach((topId, parts) -> {
      DeviceSummary top = byId.get(topId);
      int variables = parts.stream().mapToInt(p -> variablesOfDevice.getOrDefault(p.nodeId(), 0)).sum();
      List<String> names = parts.size() > 1
          ? parts.stream().filter(p -> p != top).limit(NAME_HINTS).map(VdmsDevices::pathName).toList()
          : variableNamesOfDevice.getOrDefault(topId, List.of()).stream().sorted().limit(NAME_HINTS)
              .map(p -> p.substring(p.lastIndexOf('/') + 1)).toList();
      FolderClassifier.Result c = category(top, foldersOf.getOrDefault(topId, List.of()), categories);
      list.add(new DeviceOption(topId, top.path(), VdmsOnboarding.nameOf(top), top.typeDefinition(), true,
          top.detectedBy(), parts.size(), variables, names, c.category(), c.rule(), c.reason(), c.evidence()));
    });
    for (NodeSummary folder : loose) {
      List<NodeSummary> variables = variablesOf.get(folder.nodeId());
      List<String> names = variables.stream().sorted(Comparator.comparing(VdmsDevices::pathOf))
          .limit(NAME_HINTS).map(VdmsDevices::label).toList();
      FolderClassifier.Result c = categories.getOrDefault(folder.nodeId(), NOT_CLASSIFIED);
      list.add(new DeviceOption(folder.nodeId(), folder.path(), label(folder), folder.typeDefinition(), false, null,
          1, variables.size(), names, c.category(), c.rule(), c.reason(), c.evidence()));
    }
    list.sort(Comparator.comparing(o -> o.path() == null ? o.nodeId() : o.path()));
    return list;
  }

  /**
   * The category of a device from those of its folders: DEVICE when one of them is a DEVICE, else
   * UNKNOWN when one is, else SYSTEM, else METADATA. The reason is that of the folder that decided.
   */
  private static FolderClassifier.Result category(
      DeviceSummary device, List<NodeSummary> folders, Map<String, FolderClassifier.Result> categories) {
    List<NodeSummary> sorted = folders.stream().sorted(Comparator.comparing(VdmsDevices::pathOf)).toList();
    for (Category wanted : List.of(Category.DEVICE, Category.UNKNOWN, Category.SYSTEM, Category.METADATA)) {
      for (NodeSummary folder : sorted) {
        FolderClassifier.Result r = categories.getOrDefault(folder.nodeId(), NOT_CLASSIFIED);
        if (r.category() == wanted) {
          List<String> evidence = new ArrayList<>();
          if (device.detectedBy() != null) {
            evidence.add("Device rule " + device.detectedBy() + ": " + device.detectedReason());
          }
          if (sorted.size() > 1) {
            evidence.add("Its folders: " + counts(sorted, categories));
          }
          evidence.addAll(r.evidence());
          String reason = folder.nodeId().equals(device.nodeId()) ? r.reason() : label(folder) + ": " + r.reason();
          return new FolderClassifier.Result(r.category(), r.rule(), reason, List.copyOf(evidence));
        }
      }
    }
    return NOT_CLASSIFIED;
  }

  /** {@code 7 DEVICE, 1 METADATA}. */
  private static String counts(List<NodeSummary> folders, Map<String, FolderClassifier.Result> categories) {
    Map<Category, Long> counts = folders.stream().collect(Collectors.groupingBy(
        f -> categories.getOrDefault(f.nodeId(), NOT_CLASSIFIED).category(), () -> new EnumMap<>(Category.class),
        Collectors.counting()));
    return counts.entrySet().stream().map(e -> e.getValue() + " " + e.getKey()).collect(Collectors.joining(", "));
  }

  /** The outermost device above a device, following parentDevice; the device itself when it has none. */
  static String top(String deviceId, Map<String, DeviceSummary> devices) {
    Set<String> seen = new HashSet<>();
    String id = deviceId;
    while (seen.add(id)) {
      DeviceSummary d = devices.get(id);
      if (d == null || d.parentDevice() == null || !devices.containsKey(d.parentDevice())) {
        return id;
      }
      id = d.parentDevice();
    }
    return id;
  }

  // endregion

  // region one device

  /**
   * One device with all its parts, each with its variables (definitions from discovery when it has one)
   * and their current values, in the form VDMS stores. An Object that is no device is one part, with
   * the Variables directly under it.
   *
   * @throws NodeNotFoundException if discovery did not find the node
   * @throws IllegalArgumentException if it is not an Object or it holds no variables
   */
  public DeviceAssets device(String nodeId) {
    NodeSummary node = nodes.get(nodeId).orElseThrow(() -> new NodeNotFoundException(nodeId));
    if (!"Object".equals(node.nodeClass())) {
      throw new IllegalArgumentException(label(node) + " is a " + node.nodeClass() + ", not a device or folder (an Object)");
    }
    Known known = known();
    Map<String, DeviceSummary> byId = byId(known.devices());

    // Each part with its variables: the device and the devices below it, or the folder alone.
    Map<String, List<NodeSummary>> variablesOfPart = new LinkedHashMap<>();
    Map<String, String> parentOf = new HashMap<>();
    if (byId.containsKey(node.nodeId())) {
      for (DeviceSummary part : partsOf(node.nodeId(), byId)) {
        variablesOfPart.put(part.nodeId(), known.variablesOfDevice().getOrDefault(part.nodeId(), List.of()));
        if (!part.nodeId().equals(node.nodeId())) {
          parentOf.put(part.nodeId(), part.parentDevice());
        }
      }
    } else {
      variablesOfPart.put(node.nodeId(), variablesByParent(nodes.all()).getOrDefault(node.nodeId(), List.of()));
    }
    List<String> ids = variablesOfPart.values().stream().flatMap(List::stream).map(NodeSummary::nodeId)
        .distinct().toList();
    if (ids.isEmpty()) {
      throw new IllegalArgumentException(label(node) + " has no variables");
    }
    Map<String, DataValueDto> values = reader.readValues(ids);
    Map<String, SensorDefinition> definitions = definitions(ids, values, nodeId);

    List<Part> parts = new ArrayList<>();
    variablesOfPart.forEach((partId, variables) -> {
      NodeSummary partNode = nodes.get(partId).orElse(null);
      if (partNode == null) {
        return; // the device index and the inventory are taken from the same run; guarded anyway
      }
      List<String> variableIds = variables.stream().map(NodeSummary::nodeId).toList();
      FolderClassifier.Result c = known.categories().get(partId);
      FolderDevice device = known.ok()
          ? deviceOf(partId, variableIds, byId, known.deviceOfVariable(), c == null ? Category.UNKNOWN : c.category())
          : FolderDevice.NOT_KNOWN;
      List<SensorDefinition> own = variableIds.stream().map(definitions::get).filter(Objects::nonNull).toList();
      parts.add(new Part(parentOf.get(partId), onboarding.assetFor(partNode, device, own)));
    });
    return new DeviceAssets(endpointUrl(), node.nodeId(), known.typesPending(), parts, values);
  }

  /** The device first, then every device below it, by browse path. */
  static List<DeviceSummary> partsOf(String deviceId, Map<String, DeviceSummary> devices) {
    List<DeviceSummary> parts = new ArrayList<>();
    parts.add(devices.get(deviceId));
    devices.values().stream()
        .filter(d -> !d.nodeId().equals(deviceId) && below(d, deviceId, devices))
        .sorted(Comparator.comparing(VdmsDevices::pathOf))
        .forEach(parts::add);
    return parts;
  }

  private static boolean below(DeviceSummary device, String ancestorId, Map<String, DeviceSummary> devices) {
    Set<String> seen = new HashSet<>();
    for (String id = device.parentDevice(); id != null && seen.add(id);
        id = devices.containsKey(id) ? devices.get(id).parentDevice() : null) {
      if (id.equals(ancestorId)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The definition of each variable: discovery's, else one made on demand; names and paths always from
   * the inventory (VDMS stores them), and access levels read where a definition lacks them, so VDMS
   * knows which variables are writable.
   */
  private Map<String, SensorDefinition> definitions(List<String> ids, Map<String, DataValueDto> values, String nodeId) {
    Map<String, SensorDefinition> definitions = new LinkedHashMap<>();
    List<String> withoutAccess = new ArrayList<>();
    for (String id : ids) {
      SensorDefinition d = onDemand.named(sensors.get(id).orElseGet(() -> onDemand.definition(id, values.get(id), REASON)));
      definitions.put(id, d);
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
      access.forEach((id, a) -> definitions.computeIfPresent(id,
          (k, d) -> d.withAccessLevels(a.accessLevel(), a.userAccessLevel())));
    }
    return definitions;
  }

  /**
   * The device a part or folder holds the values of: itself when it is a device, else the one device
   * all its variables belong to (a {@code ParameterSet} belongs to the device above it). Test data and
   * memory are no device, even where device detection takes them for one because of their vendor type.
   *
   * @param devices the devices by NodeId
   * @param deviceOfVariable the device of each variable that belongs to one
   */
  static FolderDevice deviceOf(
      String folderId, List<String> variableIds, Map<String, DeviceSummary> devices,
      Map<String, DeviceRef> deviceOfVariable, Category category) {
    boolean self = devices.containsKey(folderId);
    if (category == Category.SYSTEM) {
      return new FolderDevice(true, self, null, null);
    }
    DeviceSummary device = devices.get(folderId);
    if (device == null) {
      Set<String> owners = variableIds.stream()
          .map(id -> deviceOfVariable.containsKey(id) ? deviceOfVariable.get(id).nodeId() : "")
          .collect(Collectors.toSet());
      device = owners.size() == 1 ? devices.get(owners.iterator().next()) : null;
    }
    DeviceSummary parent = device == null || device.parentDevice() == null ? null : devices.get(device.parentDevice());
    return new FolderDevice(true, self, device == null ? null : device.nodeId(),
        parent == null ? null : VdmsOnboarding.nameOf(parent));
  }

  // endregion

  /**
   * @param ok false when the devices could not be worked out (then there are none here)
   */
  private record Known(
      boolean ok, boolean typesPending, List<DeviceSummary> devices, Map<String, DeviceRef> deviceOfVariable,
      Map<String, List<NodeSummary>> variablesOfDevice, Map<String, FolderClassifier.Result> categories) {}

  /**
   * The devices with their variables; none when they could not be worked out. Asked for once per request:
   * a second look could find other devices.
   */
  private Known known() {
    try {
      DeviceService.Snapshot s = devices.snapshot();
      return new Known(true, s.typesPending(), s.devices(), s.deviceOfVariable(), s.variablesOfDevice(), s.folders());
    } catch (RuntimeException e) {
      log.debug("Devices not known, every folder is listed on its own: {}", e.toString());
      return new Known(false, false, List.of(), Map.of(), Map.of(), Map.of());
    }
  }

  private static Map<String, DeviceSummary> byId(List<DeviceSummary> devices) {
    return devices.stream().collect(Collectors.toMap(DeviceSummary::nodeId, Function.identity(), (a, b) -> a,
        LinkedHashMap::new));
  }

  /** Variables by the Objects (and Variables) they are directly under, each once per parent. */
  static Map<String, List<NodeSummary>> variablesByParent(Collection<NodeSummary> all) {
    Map<String, List<NodeSummary>> byParent = new HashMap<>();
    for (NodeSummary node : all) {
      if (!"Variable".equals(node.nodeClass())) {
        continue;
      }
      List<String> parents = node.parentNodeIds() == null || node.parentNodeIds().isEmpty()
          ? (node.parentNodeId() == null ? List.of() : List.of(node.parentNodeId()))
          : node.parentNodeIds();
      for (String parent : new LinkedHashSet<>(parents)) {
        byParent.computeIfAbsent(parent, p -> new ArrayList<>()).add(node);
      }
    }
    return byParent;
  }

  private String endpointUrl() {
    ConnectionTarget target = connection.getTarget();
    return target == null ? null : target.endpointUrl();
  }

  /** The last name of its browse path, as the paths below it show it: {@code CCX001}, where the display name may be {@code CC1001}. */
  private static String pathName(DeviceSummary device) {
    String path = pathOf(device);
    return path.substring(path.lastIndexOf('/') + 1);
  }

  private static String pathOf(DeviceSummary device) {
    return device.path() == null ? device.nodeId() : device.path();
  }

  private static String pathOf(NodeSummary node) {
    return node.path() == null ? node.nodeId() : node.path();
  }

  static String label(NodeSummary node) {
    if (node.displayName() != null && !node.displayName().isBlank()) {
      return node.displayName();
    }
    String path = pathOf(node);
    return path.substring(path.lastIndexOf('/') + 1);
  }
}
