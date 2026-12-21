package com.example.opcuademo.client.vdms;

import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.device.DeviceClassifier;
import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.DeviceService.DeviceDetails;
import com.example.opcuademo.client.device.DeviceService.DeviceRef;
import com.example.opcuademo.client.device.DeviceService.DeviceSummary;
import com.example.opcuademo.client.device.DeviceService.DeviceVariable;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.EngineeringUnitsInfo;
import com.example.opcuademo.client.model.EuRange;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The onboarding data for VDMS ({@code GET /api/vdms/assets}): the client's sensors grouped into
 * assets, each with the columns and the {@code node_info} JSON of the edge schema's {@code
 * opcua_asset} and {@code opcua_asset_attributes}.
 *
 * <p>A sensor's asset is its device. A sensor that belongs to no device (a variable below a plain
 * folder) goes to its parent node instead, so every point has an asset.
 *
 * <p>Values are converted to the schema's forms: AccessLevel flags to their number, EventNotifier to
 * a Boolean, BrowseNames without the namespace index (the index changes on restart), and the
 * namespace URI taken from the {@code nsu=} NodeId. The {@code node_key} is left to VDMS: SHA-256 of
 * {@code nodeId}.
 */
@Service
public class VdmsOnboarding {

  /** The namespace of NodeIds written without {@code nsu=} or {@code ns=}, e.g. {@code i=85}. */
  static final String OPC_UA_NAMESPACE = "http://opcfoundation.org/UA/";

  private static final Logger log = LoggerFactory.getLogger(VdmsOnboarding.class);

  /** AccessLevel bits (OPC UA Part 3, 8.57) by the flag names the client reports. */
  private static final Map<String, Integer> ACCESS_LEVEL_BITS = Map.of(
      "CurrentRead", 1, "CurrentWrite", 2, "HistoryRead", 4, "HistoryWrite", 8,
      "SemanticChange", 16, "StatusWrite", 32, "TimestampWrite", 64);

  /** Nameplate properties copied into {@code deviceInfo}, by property name. */
  private static final Map<String, String> DEVICE_INFO = Map.of(
      "Manufacturer", "manufacturer", "Model", "model", "SerialNumber", "serialNumber",
      "SoftwareRevision", "softwareRevision", "HardwareRevision", "hardwareRevision");

  /**
   * Body of {@code GET /api/vdms/assets}.
   *
   * @param points how many points the assets hold in total
   */
  public record Assets(String endpointUrl, Instant discoveredAt, int points, List<Asset> assets) {}

  /**
   * One {@code opcua_asset} row with its points.
   *
   * @param kind {@code device} when device detection found it, else {@code parent} (the parent node
   *     of points that belong to no device), or {@code object} for a folder VDMS onboards
   *     that is not a device; a natural default for {@code category}
   * @param nodeInfo the {@code node_info} JSON of an Object node
   */
  public record Asset(
      String nodeId, String namespaceUri, String browsePath, String name, String kind,
      Map<String, Object> nodeInfo, List<Point> points) {}

  /**
   * One {@code opcua_asset_attributes} row.
   *
   * @param nodeInfo the {@code node_info} JSON of a Variable node
   */
  public record Point(
      String nodeId, String namespaceUri, String browsePath, String name, String displayName,
      String dataType, String unit, Map<String, Object> nodeInfo) {}

  /**
   * What is known about the device of a folder VDMS onboards.
   *
   * @param known false when the devices could not be worked out; VDMS then asks again later
   * @param self whether the folder itself is a device
   * @param nodeId the device to describe: the folder, or the one above it; null when there is none
   * @param partOf the name of the larger device it is a part of, or null
   */
  record FolderDevice(boolean known, boolean self, String nodeId, String partOf) {
    static final FolderDevice NOT_KNOWN = new FolderDevice(false, false, null, null);
  }

  private static final class Group {
    final String nodeId;
    /** The device of the points, or the folder VDMS onboards: their browse paths are taken below it. */
    final DeviceRef device;
    /** device, parent (the parent node of points outside devices), or object (a folder VDMS onboards that is not a device) */
    final String kind;
    /** Only for a folder VDMS onboards: the device it holds the values of. */
    final FolderDevice folderDevice;
    final List<SensorDefinition> sensors = new ArrayList<>();

    Group(String nodeId, DeviceRef device, String kind, FolderDevice folderDevice) {
      this.nodeId = nodeId;
      this.device = device;
      this.kind = kind;
      this.folderDevice = folderDevice;
    }

    /** The device whose nameplate goes into the {@code node_info}, or null. */
    String describedDevice() {
      return folderDevice != null ? folderDevice.nodeId() : "device".equals(kind) ? device.nodeId() : null;
    }
  }

  private final SensorRegistry sensors;
  private final NodeRegistry nodes;
  private final DeviceService devices;
  private final OpcUaConnectionManager connection;

  public VdmsOnboarding(
      SensorRegistry sensors, NodeRegistry nodes, DeviceService devices, OpcUaConnectionManager connection) {
    this.sensors = sensors;
    this.nodes = nodes;
    this.devices = devices;
    this.connection = connection;
  }

  /** The assets and points of the current discovery; empty until the first discovery run ends. */
  public Assets assets() {
    Map<String, DeviceRef> deviceOf;
    try {
      deviceOf = devices.devicesByVariable();
    } catch (RuntimeException e) {
      log.debug("Devices not known, every point goes to its parent node: {}", e.toString());
      deviceOf = Map.of();
    }
    Map<String, Group> groups = new LinkedHashMap<>();
    for (SensorDefinition sensor : sensors.all()) {
      DeviceRef device = deviceOf.get(sensor.nodeId());
      String assetId = device != null ? device.nodeId() : parentOf(sensor);
      groups.computeIfAbsent(assetId, id -> new Group(id, device, device != null ? "device" : "parent", null))
          .sensors.add(sensor);
    }
    List<Asset> assets = new ArrayList<>(groups.size());
    int points = 0;
    for (Group group : groups.values()) {
      Asset asset = asset(group);
      points += asset.points().size();
      assets.add(asset);
    }
    assets.sort(Comparator.comparing(a -> a.browsePath() == null ? "" : a.browsePath()));
    ConnectionTarget target = connection.getTarget();
    return new Assets(target == null ? null : target.endpointUrl(), nodes.updatedAt(), points, List.copyOf(assets));
  }

  /**
   * One folder VDMS onboards: an Object with the given variables (those directly under it), each
   * with its full browse path (one that passes through the Object, when it has several).
   *
   * <p>The {@code node_info} describes the device the folder holds the values of, which may be the one
   * above it: its nameplate in {@code deviceInfo}, and in {@code device} its name, type, path, asset id
   * and the larger device it is part of. {@code device} is null when there is none, and missing when it
   * could not be worked out or read.
   *
   * @param device the folder's device; the kind is {@code device} only when it is the folder itself, else
   *     {@code object}
   */
  Asset assetFor(NodeSummary object, FolderDevice device, List<SensorDefinition> variables) {
    Group group = new Group(object.nodeId(), new DeviceRef(object.nodeId(), object.displayName(), object.path()),
        device.self() ? "device" : "object", device);
    group.sensors.addAll(variables);
    return asset(group);
  }

  private String parentOf(SensorDefinition sensor) {
    NodeSummary node = nodes.get(sensor.nodeId()).orElse(null);
    if (node != null && node.parentNodeId() != null) {
      return node.parentNodeId();
    }
    String path = firstPath(sensor, null);
    int slash = path.lastIndexOf('/');
    return "path:" + (slash < 0 ? "" : path.substring(0, slash));
  }

  private Asset asset(Group group) {
    NodeSummary node = group.nodeId.startsWith("path:") ? null : nodes.get(group.nodeId).orElse(null);
    String browsePath = group.device != null ? group.device.path()
        : node != null ? node.path()
        : group.nodeId.substring("path:".length());
    String name = node != null ? plainName(node.browseName())
        : browsePath.substring(browsePath.lastIndexOf('/') + 1);
    String nodeId = group.nodeId.startsWith("path:") ? null : group.nodeId;

    Map<String, Object> info = new LinkedHashMap<>();
    info.put("browseName", name);
    info.put("displayName", node != null ? node.displayName() : group.device != null ? group.device.displayName() : name);
    info.put("description", node == null ? null : node.description());
    info.put("nodeClass", node == null ? null : node.nodeClass());
    info.put("identifierType", node == null ? null : node.identifierType());
    info.put("typeDefinition", node == null ? null : node.typeDefinitionId());
    info.put("eventNotifier", node == null ? null : eventNotifier(node.eventNotifier()));
    String described = group.describedDevice();
    DeviceDetails details = described == null ? null : details(described);
    if (details != null) {
      Map<String, Object> deviceInfo = deviceInfo(details);
      if (!deviceInfo.isEmpty()) {
        info.put("deviceInfo", deviceInfo);
      }
    }
    if (group.folderDevice != null && group.folderDevice.known()) {
      if (described == null) {
        info.put("device", null);
      } else if (details != null && details.readError() == null) {
        info.put("device", device(details, group.folderDevice.partOf()));
      }
    }

    List<Point> points = group.sensors.stream()
        .map(s -> point(s, group.device))
        .sorted(Comparator.comparing(Point::browsePath))
        .toList();
    return new Asset(nodeId, nodeId == null ? null : namespaceUri(nodeId), browsePath, name,
        group.kind, info, points);
  }

  /** The device with its properties read fresh, or null when that failed. */
  private DeviceDetails details(String deviceNodeId) {
    try {
      return devices.details(deviceNodeId);
    } catch (RuntimeException e) {
      log.debug("Nameplate of {} not read: {}", deviceNodeId, e.toString());
      return null;
    }
  }

  private static Map<String, Object> deviceInfo(DeviceDetails details) {
    Map<String, Object> info = new LinkedHashMap<>();
    for (DeviceVariable property : details.properties()) {
      String key = DEVICE_INFO.get(propertyName(property));
      if (key != null && property.value() != null && property.value().value() != null) {
        info.putIfAbsent(key, property.value().value());
      }
    }
    return info;
  }

  /** What the page shows of a folder's device beside the edge schema's {@code deviceInfo}. */
  private static Map<String, Object> device(DeviceDetails details, String partOf) {
    DeviceSummary summary = details.device();
    Map<String, Object> device = new LinkedHashMap<>();
    device.put("name", nameOf(summary));
    device.put("type", summary.typeDefinition());
    device.put("path", summary.path());
    device.put("partOf", partOf);
    device.put("assetId", details.properties().stream()
        .filter(p -> "AssetId".equals(propertyName(p)) && p.value() != null && p.value().value() != null)
        .map(p -> p.value().value()).findFirst().orElse(null));
    return device;
  }

  static String nameOf(DeviceSummary device) {
    return device.displayName() == null || device.displayName().isBlank() ? device.name() : device.displayName();
  }

  /** {@code SerialNumber} for {@code Identification/SerialNumber}. */
  private static String propertyName(DeviceVariable property) {
    return property.name().substring(property.name().lastIndexOf('/') + 1);
  }

  static Point point(SensorDefinition s, DeviceRef device) {
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("browseName", plainName(s.browseName()));
    info.put("displayName", s.displayName());
    info.put("description", s.description());
    info.put("nodeClass", "Variable");
    info.put("identifierType", s.identifierType());
    info.put("typeDefinition", s.typeDefinitionId());
    info.put("dataTypeNodeId", s.dataTypeId());
    info.put("valueRank", s.valueRank());
    info.put("arrayDimensions", s.arrayDimensions());
    info.put("accessLevel", accessLevel(s.accessLevel()));
    info.put("userAccessLevel", accessLevel(s.userAccessLevel()));
    info.put("minimumSamplingInterval", s.minimumSamplingInterval());
    info.put("historizing", s.historizing());
    info.put("engineeringUnits", engineeringUnits(s.engineeringUnits()));
    info.put("euRange", range(s.euRange()));
    info.put("instrumentRange", range(s.instrumentRange()));
    info.put("stateLabels", s.stateLabels());
    info.put("definition", s.definition());
    if ("PropertyType".equals(s.typeDefinition()) && DeviceClassifier.isNameplateName(plainName(s.browseName()))) {
      info.put("nameplate", true); // describes the device, not a value of it
    }
    EngineeringUnitsInfo units = s.engineeringUnits();
    return new Point(s.nodeId(), namespaceUri(s.nodeId()), firstPath(s, device), plainName(s.browseName()),
        s.displayName(), s.dataType(), units == null ? null : units.displayName(), info);
  }

  /** The sensor's path below its device when it has one, else its shortest path. */
  static String firstPath(SensorDefinition s, DeviceRef device) {
    if (s.paths().isEmpty()) {
      return plainName(s.browseName());
    }
    if (device != null && device.path() != null) {
      String prefix = device.path() + "/";
      for (String path : s.paths()) {
        if (path.startsWith(prefix)) {
          return path;
        }
      }
    }
    return s.paths().get(0);
  }

  /** The namespace URI of an expanded NodeId ({@code nsu=...}); namespace 0 for {@code i=85}. */
  static String namespaceUri(String nodeId) {
    if (nodeId == null) {
      return null;
    }
    try {
      ExpandedNodeId id = ExpandedNodeId.parse(nodeId);
      if (id.getNamespaceUri() != null) {
        return id.getNamespaceUri();
      }
      return id.getNamespaceIndex().intValue() == 0 ? OPC_UA_NAMESPACE : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** {@code Temperature} for {@code 2:Temperature}: the namespace index is not stable. */
  static String plainName(String browseName) {
    if (browseName == null) {
      return null;
    }
    int colon = browseName.indexOf(':');
    if (colon > 0 && browseName.substring(0, colon).chars().allMatch(Character::isDigit)) {
      return browseName.substring(colon + 1);
    }
    return browseName;
  }

  /** The AccessLevel byte of the flags, e.g. 3 for {@code [CurrentRead, CurrentWrite]}; null if unknown. */
  static Integer accessLevel(List<String> flags) {
    if (flags == null) {
      return null;
    }
    int value = 0;
    for (String flag : flags) {
      value |= ACCESS_LEVEL_BITS.getOrDefault(flag, 0);
    }
    return value;
  }

  /** Whether the Object raises events: SubscribeToEvents is set. Null if it was not read. */
  static Boolean eventNotifier(List<String> flags) {
    return flags == null ? null : flags.contains("SubscribeToEvents");
  }

  private static Map<String, Object> engineeringUnits(EngineeringUnitsInfo units) {
    if (units == null) {
      return null;
    }
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("unitId", units.unitId());
    map.put("displayName", units.displayName());
    return map;
  }

  private static Map<String, Object> range(EuRange range) {
    if (range == null) {
      return null;
    }
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("low", range.low());
    map.put("high", range.high());
    return map;
  }
}
