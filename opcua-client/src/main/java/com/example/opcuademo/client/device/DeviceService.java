package com.example.opcuademo.client.device;

import com.example.opcuademo.client.config.DeviceDetection;
import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.NodeIdMapper;
import com.example.opcuademo.client.connection.NotConnectedException;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.connection.OpcUaServiceException;
import com.example.opcuademo.client.device.DeviceIndex.Device;
import com.example.opcuademo.client.device.DeviceIndex.Kind;
import com.example.opcuademo.client.device.DeviceIndex.Member;
import com.example.opcuademo.client.discovery.BrowsePathPattern;
import com.example.opcuademo.client.discovery.NodeAttributeReader;
import com.example.opcuademo.client.discovery.NodeNotFoundException;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.discovery.TypeRefs;
import com.example.opcuademo.client.discovery.TypeTrees;
import com.example.opcuademo.client.model.AttributeInfo;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.EuRange;
import com.example.opcuademo.client.model.MethodArgument;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Devices of the discovered address space (see {@link DeviceIndex} for the rules), with their
 * properties, variables and methods, and fresh values of them for the Devices page.
 */
@Service
public class DeviceService {

  private static final Logger log = LoggerFactory.getLogger(DeviceService.class);

  /**
   * A device in the list.
   *
   * @param name the BrowseName without namespace index
   * @param detectedBy the rule that found the device (CONFIGURED, DI_TYPE, ENTRY_POINT,
   *     NAMEPLATE_INTERFACE, IDENTIFICATION, NAMEPLATE_PROPERTIES, VENDOR_TYPE or STRUCTURE)
   * @param detectedReason what the rule found, e.g. {@code child of DI DeviceSet}
   * @param parentDevice the NodeId of the device this one is part of (a modular device), or null
   * @param properties variables that describe the device (PropertyType or HasProperty), e.g. nameplate
   * @param values data variables of the device
   * @param monitored data variables the subscription monitors: their values stream live
   * @param methods methods of the device (standard rules only)
   */
  public record DeviceSummary(
      String nodeId, String name, String displayName, String path, String typeDefinition,
      String detectedBy, String detectedReason, String parentDevice,
      int properties, int values, int monitored, int methods) {}

  /**
   * @param detection how devices are found: {@code standard} or {@code structure} (opcua.devices.detection)
   * @param variablesOutsideDevices variables found by discovery that belong to no device (below
   *     folders only, or below alarms, state machines and excluded paths); not listed here
   * @param typeTreeLoaded false while the server's ObjectTypeTree is still being read (or could not
   *     be): folders, events and state machines are then told apart by type name only, and subtypes
   *     of DI's device types are not recognised yet
   */
  public record DeviceList(
      int total, String detection, int variablesOutsideDevices, Instant discoveredAt, boolean typeTreeLoaded,
      List<DeviceSummary> devices) {}

  /**
   * A property or data variable of a device.
   *
   * @param name the browse path below the device, e.g. {@code ParameterSet/CHWFlowRate}
   * @param identification a nameplate property, or one in the device's Identification group
   * @param monitoring MONITORED, FAILED, LIMIT_REACHED or NOT_MONITORED
   * @param value the latest value: read fresh from the server, or the last monitored value when the
   *     read failed (null when there is none)
   */
  public record DeviceVariable(
      String nodeId, String name, String displayName, String path, String typeDefinition, String referenceType,
      boolean identification, String dataType, String unit, EuRange euRange, List<String> accessLevel,
      String description, boolean monitored, String monitoring, DataValueDto value) {}

  /**
   * A method of a device; listed, not called.
   *
   * @param inputArguments its arguments, as discovery read them (empty when it has none, or they
   *     were not read)
   * @param outputArguments its results, likewise
   */
  public record DeviceMethod(
      String nodeId, String name, String displayName, String path, String description,
      List<MethodArgument> inputArguments, List<MethodArgument> outputArguments) {}

  /**
   * One device: its attributes, read from the server, its properties, data variables and methods.
   *
   * @param attributes the device Object's attributes (empty when they could not be read)
   * @param readError why attributes or values could not be read fresh, e.g. not connected (else null)
   */
  public record DeviceDetails(
      DeviceSummary device, List<AttributeInfo> attributes, List<DeviceVariable> properties,
      List<DeviceVariable> values, List<DeviceMethod> methods, Instant readAt, String readError) {}

  /** Fresh values of a device's properties and data variables, by NodeId. */
  public record DeviceValues(String nodeId, Instant readAt, Map<String, DataValueDto> values) {}

  /** The device a variable belongs to; a part's variables belong to the part, not to its parent. */
  public record DeviceRef(String nodeId, String displayName, String path) {}

  /**
   * Everything about the devices from one device index. Separate calls may see different ones, because
   * the index is rebuilt when the server's ObjectTypeTree arrives: a pipe of a folder type is a device
   * before and none after.
   *
   * @param typesPending the server's ObjectTypeTree is still being read, so the devices are provisional
   *     (see {@link DeviceList#typeTreeLoaded}); false once it is in, and when reading it has failed:
   *     then these are the best there is
   * @param variablesOfDevice the properties and data variables of each device, without those of its parts
   * @param folders whether each Object with Variables directly under it holds the values of a device,
   *     by its NodeId (see {@link FolderClassifier})
   */
  public record Snapshot(
      boolean typesPending, List<DeviceSummary> devices, Map<String, DeviceRef> deviceOfVariable,
      Map<String, List<NodeSummary>> variablesOfDevice, Map<String, FolderClassifier.Result> folders) {}

  private record Cached(
      Instant discoveredAt, ObjectTypeTree tree, DeviceIndex index, Map<String, FolderClassifier.Result> folders) {}

  private final NodeRegistry nodes;
  private final SensorRegistry sensors;
  private final SensorSubscriptionService subscription;
  private final ReadingStore store;
  private final OpcUaConnectionManager connection;
  private final NodeAttributeReader reader;
  private final TypeTrees typeTrees;
  private final DeviceDetection detection;
  private final List<BrowsePathPattern> excludePaths;
  private final List<String> deviceTypes;
  private final DeviceClassifier classifier;
  private volatile Cached cached;

  public DeviceService(
      NodeRegistry nodes,
      SensorRegistry sensors,
      SensorSubscriptionService subscription,
      ReadingStore store,
      OpcUaConnectionManager connection,
      NodeAttributeReader reader,
      TypeTrees typeTrees,
      OpcUaClientProperties props) {
    this.nodes = nodes;
    this.sensors = sensors;
    this.subscription = subscription;
    this.store = store;
    this.connection = connection;
    this.reader = reader;
    this.typeTrees = typeTrees;
    OpcUaClientProperties.Devices config = props.devices();
    this.detection = config.detection();
    this.excludePaths = BrowsePathPattern.compileAll(config.excludePaths());
    this.deviceTypes = config.types();
    this.classifier = new DeviceClassifier(config.rules(), BrowsePathPattern.compileAll(config.paths()));
    log.info("Devices: {} detection{}", detection.name().toLowerCase(Locale.ROOT),
        detection == DeviceDetection.STANDARD
            ? " (rules " + config.rules() + ", paths " + config.paths() + ", types " + config.types() + ")"
            : " (the nearest Object above each variable that is not a folder)");
  }

  public DeviceList list() {
    Cached indexed = indexed();
    DeviceIndex index = indexed.index();
    List<DeviceSummary> devices = index.devices().stream().map(this::summary).toList();
    return new DeviceList(devices.size(), detection.name().toLowerCase(Locale.ROOT), index.variablesOutsideDevices(),
        nodes.updatedAt(), indexed.tree() != null, devices);
  }

  /** The devices, their variables and the folder categories, all from the same device index. */
  public Snapshot snapshot() {
    Cached indexed = indexed();
    // Not "is it still being read": that may have ended since the index was made without it.
    boolean typesPending = indexed.tree() == null
        && connection.getClient().map(client -> !typeTrees.objectTypesFailed(client)).orElse(false);
    List<Device> devices = indexed.index().devices();
    Map<String, List<NodeSummary>> variables = new HashMap<>();
    devices.forEach(d -> variables.put(d.node().nodeId(), variables(d)));
    return new Snapshot(typesPending, devices.stream().map(this::summary).toList(), byVariable(devices), variables,
        indexed.folders());
  }

  /**
   * The data variables of a device (not its properties or methods), as discovery recorded them.
   *
   * @throws DeviceNotFoundException if no device has this NodeId
   */
  public List<NodeSummary> dataVariables(String nodeId) {
    return find(nodeId).members().stream().filter(m -> m.kind() == Kind.VALUE).map(Member::node).toList();
  }

  /** Its properties and data variables, not its methods or the variables of its parts. */
  private static List<NodeSummary> variables(Device device) {
    return device.members().stream().filter(m -> m.kind() != Kind.METHOD).map(Member::node).toList();
  }

  /** @throws DeviceNotFoundException if no device has this NodeId */
  public DeviceDetails details(String nodeId) {
    Device device = find(nodeId);
    List<AttributeInfo> attributes = List.of();
    Map<String, DataValueDto> values = Map.of();
    String readError = null;
    try {
      attributes = reader.read(device.node().nodeId()).attributes().stream()
          .filter(a -> !"Value".equals(a.name()))
          .toList();
      values = reader.readValues(variableIds(device));
    } catch (NotConnectedException | OpcUaServiceException | NodeNotFoundException e) {
      readError = e.getMessage();
    }
    Map<String, DataValueDto> read = values;
    List<DeviceVariable> properties = device.members().stream()
        .filter(m -> m.kind() == Kind.PROPERTY).map(m -> variable(m, read)).toList();
    List<DeviceVariable> data = device.members().stream()
        .filter(m -> m.kind() == Kind.VALUE).map(m -> variable(m, read)).toList();
    List<DeviceMethod> methods = device.members().stream()
        .filter(m -> m.kind() == Kind.METHOD)
        .map(m -> new DeviceMethod(m.node().nodeId(), m.name(), m.node().displayName(), m.node().path(),
            m.node().description(), m.node().inputArguments(), m.node().outputArguments()))
        .toList();
    return new DeviceDetails(summary(device), attributes, properties, data, methods, Instant.now(), readError);
  }

  /**
   * Fresh values of all of a device's variables in one batched Read.
   *
   * @throws DeviceNotFoundException if no device has this NodeId
   * @throws NotConnectedException if there is no session
   */
  public DeviceValues values(String nodeId) {
    Device device = find(nodeId);
    return new DeviceValues(device.node().nodeId(), Instant.now(), reader.readValues(variableIds(device)));
  }

  private static List<String> variableIds(Device device) {
    return variables(device).stream().map(NodeSummary::nodeId).toList();
  }

  /**
   * The device of every property and data variable that belongs to one, by the variable's NodeId.
   * Uses the cached device index; the first call after a discovery run builds it, which waits at
   * most {@link TypeTrees#WAIT} for the server's ObjectTypeTree.
   */
  public Map<String, DeviceRef> devicesByVariable() {
    return byVariable(index().devices());
  }

  private static Map<String, DeviceRef> byVariable(List<Device> devices) {
    Map<String, DeviceRef> map = new HashMap<>();
    for (Device device : devices) {
      DeviceRef ref = new DeviceRef(device.node().nodeId(), device.node().displayName(), device.node().path());
      for (Member member : device.members()) {
        if (member.kind() != Kind.METHOD) {
          map.putIfAbsent(member.node().nodeId(), ref);
        }
      }
    }
    return map;
  }

  // region index

  /** The device index of the current inventory, rebuilt after each discovery run or type tree change. */
  DeviceIndex index() {
    return indexed().index();
  }

  private Cached indexed() {
    ObjectTypeTree tree = objectTypeTree();
    Instant discoveredAt = nodes.updatedAt();
    Cached current = cached;
    if (current != null && Objects.equals(current.discoveredAt(), discoveredAt) && current.tree() == tree) {
      return current;
    }
    DeviceIndex.ObjectKinds kinds = kinds(tree);
    Collection<NodeSummary> inventory = nodes.all();
    DeviceIndex index = detection == DeviceDetection.STRUCTURE
        ? DeviceIndex.build(inventory, kinds)
        : DeviceIndex.build(inventory, kinds, classifier);
    current = new Cached(discoveredAt, tree, index, classifyFolders(inventory, index, kinds));
    cached = current;
    return current;
  }

  /** Sorts the list VDMS onboards from; a failure there must not take the devices with it. */
  private static Map<String, FolderClassifier.Result> classifyFolders(
      Collection<NodeSummary> inventory, DeviceIndex index, DeviceIndex.ObjectKinds kinds) {
    try {
      return FolderClassifier.classify(inventory, index, kinds);
    } catch (RuntimeException e) {
      log.warn("Folders not classified, all of them count as UNKNOWN: {}", e.toString(), e);
      return Map.of();
    }
  }

  /**
   * The server's ObjectTypeTree, or null while it is still being read: a slow server must not hold
   * up the Devices page, which then groups by type names and gets the tree on a later call.
   */
  private ObjectTypeTree objectTypeTree() {
    Optional<OpcUaClient> client = connection.getClient();
    if (client.isEmpty()) {
      Cached current = cached;
      return current == null ? null : current.tree(); // keep the last one while disconnected
    }
    ObjectTypeTree tree = typeTrees.objectTypesForRequest(client.get()).orElse(null);
    if (tree == null) {
      log.debug("ObjectTypeTree not read yet, devices are told apart by type names");
    }
    return tree;
  }

  /**
   * Folders, non-device Objects and device types by their type: with the server's ObjectTypeTree
   * subtypes count too (DI's FunctionalGroupType is a folder, every alarm a BaseEventType, a vendor
   * pump type a DI ComponentType); without it, by name or by the exact NodeId.
   */
  private DeviceIndex.ObjectKinds kinds(ObjectTypeTree tree) {
    Map<String, Optional<NodeId>> typeIds = new ConcurrentHashMap<>();
    Map<String, Boolean> answers = new ConcurrentHashMap<>();
    TypeRefs configuredTypes = deviceTypes.isEmpty()
        ? TypeRefs.none()
        : connection.getClient()
            .map(c -> TypeRefs.resolve(deviceTypes, c.getNamespaceTable(), tree))
            .orElseGet(() -> TypeRefs.resolve(deviceTypes.stream().filter(t -> t.indexOf('=') < 0).toList(), null, null));
    return new DeviceIndex.ObjectKinds() {
      @Override
      public boolean isFolder(NodeSummary object) {
        String type = object.typeDefinition();
        if ("FolderType".equals(type)) {
          return true;
        }
        if (tree == null) {
          return isFolderTypeName(type);
        }
        return isSubtypeOf(object.typeDefinitionId(), NodeIds.FolderType);
      }

      @Override
      public boolean isExcluded(NodeSummary object) {
        if (excludePaths.stream().anyMatch(p -> p.matches(object.path()))) {
          return true;
        }
        if (tree == null) {
          return isExcludedTypeName(object.typeDefinition());
        }
        return isSubtypeOf(object.typeDefinitionId(), NodeIds.BaseEventType)
            || isSubtypeOf(object.typeDefinitionId(), NodeIds.StateMachineType);
      }

      @Override
      public boolean isSubtypeOf(String type, String superType) {
        if (type == null || superType == null) {
          return false;
        }
        if (type.equals(superType)) {
          return true;
        }
        Optional<NodeId> superId = nodeId(superType);
        return superId.isPresent() && isSubtypeOf(type, superId.get());
      }

      @Override
      public boolean isConfiguredType(NodeSummary object) {
        return configuredTypes.matchesName(object.typeDefinition())
            || nodeId(object.typeDefinitionId()).map(configuredTypes::matches).orElse(false);
      }

      private boolean isSubtypeOf(String typeId, NodeId superType) {
        if (tree == null || typeId == null) {
          return false;
        }
        return answers.computeIfAbsent(typeId + "|" + superType.toParseableString(), k -> {
          Optional<NodeId> type = nodeId(typeId);
          return type.isPresent() && (type.get().equals(superType) || tree.isSubtypeOf(type.get(), superType));
        });
      }

      private Optional<NodeId> nodeId(String expanded) {
        return expanded == null ? Optional.empty() : typeIds.computeIfAbsent(expanded, DeviceService.this::toNodeId);
      }
    };
  }

  /** Without the ObjectTypeTree: FolderType's subtypes by name, e.g. DI's FunctionalGroupType. */
  static boolean isFolderTypeName(String type) {
    return type != null && (type.endsWith("FolderType") || "FunctionalGroupType".equals(type));
  }

  /** Without the ObjectTypeTree: events, conditions, alarms and state machines by name. */
  public static boolean isExcludedTypeName(String type) {
    return type != null && (type.endsWith("EventType") || type.endsWith("ConditionType")
        || type.endsWith("AlarmType") || type.endsWith("StateMachineType"));
  }

  /** A NodeId of the current session; empty without a session or when its namespace is unknown. */
  private Optional<NodeId> toNodeId(String expanded) {
    return connection.getClient().flatMap(client -> {
      try {
        return Optional.of(NodeIdMapper.toNodeId(expanded, client.getNamespaceTable()));
      } catch (IllegalArgumentException e) {
        return Optional.empty();
      }
    });
  }

  // endregion

  /** By the key as given, else by its expanded form (needs the namespace table of a session). */
  private Device find(String nodeId) {
    DeviceIndex index = index();
    return index.get(nodeId)
        .or(() -> connection.getClient().flatMap(client -> {
          try {
            return index.get(NodeIdMapper.normalize(nodeId, client.getNamespaceTable()));
          } catch (IllegalArgumentException e) {
            return Optional.empty();
          }
        }))
        .orElseThrow(() -> new DeviceNotFoundException(nodeId));
  }

  private DeviceSummary summary(Device device) {
    NodeSummary node = device.node();
    int monitored = (int) device.members().stream()
        .filter(m -> m.kind() == Kind.VALUE && sensors.contains(m.node().nodeId()))
        .count();
    return new DeviceSummary(node.nodeId(), DeviceIndex.name(node), node.displayName(), node.path(),
        node.typeDefinition(),
        device.detection() == null ? null : device.detection().rule().name(),
        device.detection() == null ? null : device.detection().reason(),
        device.parentDeviceId(),
        (int) device.count(Kind.PROPERTY), (int) device.count(Kind.VALUE), monitored, (int) device.count(Kind.METHOD));
  }

  private DeviceVariable variable(Member member, Map<String, DataValueDto> read) {
    NodeSummary node = member.node();
    Optional<SensorDefinition> sensor = sensors.get(node.nodeId());
    DataValueDto value = read.get(node.nodeId());
    if (value == null) {
      value = store.latest(node.nodeId()).map(DeviceService::toDto).orElse(null);
    }
    String dataType = value != null && value.dataType() != null
        ? value.dataType()
        : sensor.map(SensorDefinition::dataType).orElse(null);
    return new DeviceVariable(
        node.nodeId(),
        member.name(),
        node.displayName(),
        node.path(),
        node.typeDefinition(),
        node.referenceType(),
        member.identification(),
        dataType,
        sensor.map(SensorDefinition::unit).orElse(null),
        sensor.map(SensorDefinition::euRange).orElse(null),
        sensor.map(SensorDefinition::accessLevel).orElse(List.of()),
        sensor.map(SensorDefinition::description).orElse(null),
        sensor.isPresent(),
        subscription.monitoringInfo(node.nodeId()).status(),
        value);
  }

  private static DataValueDto toDto(SensorReading r) {
    return new DataValueDto(r.nodeId(), r.value(), r.dataType(), r.statusCode(), r.quality(),
        r.sourceTimestamp(), r.serverTimestamp());
  }
}
