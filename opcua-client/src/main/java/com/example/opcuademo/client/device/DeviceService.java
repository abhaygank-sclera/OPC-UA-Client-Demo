package com.example.opcuademo.client.device;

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
import com.example.opcuademo.client.discovery.TypeTrees;
import com.example.opcuademo.client.model.AttributeInfo;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.EuRange;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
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
 * Devices of the discovered address space (see {@link DeviceIndex} for the rule), with their
 * properties and variables, and fresh values of them for the Devices page.
 */
@Service
public class DeviceService {

  private static final Logger log = LoggerFactory.getLogger(DeviceService.class);

  /**
   * A device in the list.
   *
   * @param name the BrowseName without namespace index
   * @param properties variables that describe the device (PropertyType or HasProperty), e.g. nameplate
   * @param values data variables of the device
   * @param monitored data variables the subscription monitors: their values stream live
   */
  public record DeviceSummary(
      String nodeId, String name, String displayName, String path, String typeDefinition,
      int properties, int values, int monitored) {}

  /**
   * @param variablesOutsideDevices variables found by discovery that belong to no device (below
   *     folders only, or below alarms, state machines and excluded paths); not listed here
   * @param typeTreeLoaded false while the server's ObjectTypeTree is still being read (or could not
   *     be): folders, events and state machines are then told apart by type name only, so subtypes
   *     with other names are not recognised yet
   */
  public record DeviceList(
      int total, int variablesOutsideDevices, Instant discoveredAt, boolean typeTreeLoaded,
      List<DeviceSummary> devices) {}

  /**
   * A property or data variable of a device.
   *
   * @param name the browse path below the device, e.g. {@code ParameterSet/CHWFlowRate}
   * @param monitoring MONITORED, FAILED, LIMIT_REACHED or NOT_MONITORED
   * @param value the latest value: read fresh from the server, or the last monitored value when the
   *     read failed (null when there is none)
   */
  public record DeviceVariable(
      String nodeId, String name, String displayName, String path, String typeDefinition, String referenceType,
      String dataType, String unit, EuRange euRange, List<String> accessLevel, String description,
      boolean monitored, String monitoring, DataValueDto value) {}

  /**
   * One device: its attributes, read from the server, its properties and its data variables.
   *
   * @param attributes the device Object's attributes (empty when they could not be read)
   * @param readError why attributes or values could not be read fresh, e.g. not connected (else null)
   */
  public record DeviceDetails(
      DeviceSummary device, List<AttributeInfo> attributes, List<DeviceVariable> properties,
      List<DeviceVariable> values, Instant readAt, String readError) {}

  /** Fresh values of a device's properties and data variables, by NodeId. */
  public record DeviceValues(String nodeId, Instant readAt, Map<String, DataValueDto> values) {}

  private record Cached(Instant discoveredAt, ObjectTypeTree tree, DeviceIndex index) {}

  private final NodeRegistry nodes;
  private final SensorRegistry sensors;
  private final SensorSubscriptionService subscription;
  private final ReadingStore store;
  private final OpcUaConnectionManager connection;
  private final NodeAttributeReader reader;
  private final TypeTrees typeTrees;
  private final List<BrowsePathPattern> excludePaths;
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
    this.excludePaths = BrowsePathPattern.compileAll(props.devices().excludePaths());
  }

  public DeviceList list() {
    Cached indexed = indexed();
    DeviceIndex index = indexed.index();
    List<DeviceSummary> devices = index.devices().stream().map(this::summary).toList();
    return new DeviceList(devices.size(), index.variablesOutsideDevices(), nodes.updatedAt(),
        indexed.tree() != null, devices);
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
      values = reader.readValues(device.members().stream().map(m -> m.node().nodeId()).toList());
    } catch (NotConnectedException | OpcUaServiceException | NodeNotFoundException e) {
      readError = e.getMessage();
    }
    Map<String, DataValueDto> read = values;
    List<DeviceVariable> properties = device.members().stream()
        .filter(m -> m.kind() == Kind.PROPERTY).map(m -> variable(m, read)).toList();
    List<DeviceVariable> data = device.members().stream()
        .filter(m -> m.kind() == Kind.VALUE).map(m -> variable(m, read)).toList();
    return new DeviceDetails(summary(device), attributes, properties, data, Instant.now(), readError);
  }

  /**
   * Fresh values of all of a device's variables in one batched Read.
   *
   * @throws DeviceNotFoundException if no device has this NodeId
   * @throws NotConnectedException if there is no session
   */
  public DeviceValues values(String nodeId) {
    Device device = find(nodeId);
    Map<String, DataValueDto> values =
        reader.readValues(device.members().stream().map(m -> m.node().nodeId()).toList());
    return new DeviceValues(device.node().nodeId(), Instant.now(), values);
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
    current = new Cached(discoveredAt, tree, DeviceIndex.build(nodes.all(), kinds(tree)));
    cached = current;
    return current;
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
    ObjectTypeTree tree = typeTrees.objectTypes(client.get(), TypeTrees.WAIT).orElse(null);
    if (tree == null) {
      log.debug("ObjectTypeTree not read yet, devices are told apart by type names");
    }
    return tree;
  }

  /**
   * Folders and non-device Objects by their type: with the server's ObjectTypeTree subtypes count
   * too (DI's FunctionalGroupType is a folder, every alarm a BaseEventType); without it, by name.
   */
  private DeviceIndex.ObjectKinds kinds(ObjectTypeTree tree) {
    Map<String, NodeId> typeIds = new HashMap<>();
    Map<String, Boolean> answers = new ConcurrentHashMap<>();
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
        return isSubtype(object, NodeIds.FolderType);
      }

      @Override
      public boolean isExcluded(NodeSummary object) {
        if (excludePaths.stream().anyMatch(p -> p.matches(object.path()))) {
          return true;
        }
        if (tree == null) {
          return isExcludedTypeName(object.typeDefinition());
        }
        return isSubtype(object, NodeIds.BaseEventType) || isSubtype(object, NodeIds.StateMachineType);
      }

      private boolean isSubtype(NodeSummary object, NodeId superType) {
        String typeId = object.typeDefinitionId();
        if (tree == null || typeId == null) {
          return false;
        }
        return answers.computeIfAbsent(typeId + "|" + superType.toParseableString(), k -> {
          NodeId type = typeIds.computeIfAbsent(typeId, DeviceService.this::toNodeId);
          return type != null && (type.equals(superType) || tree.isSubtypeOf(type, superType));
        });
      }
    };
  }

  /** Without the ObjectTypeTree: FolderType's subtypes by name, e.g. DI's FunctionalGroupType. */
  static boolean isFolderTypeName(String type) {
    return type != null && (type.endsWith("FolderType") || "FunctionalGroupType".equals(type));
  }

  /** Without the ObjectTypeTree: events, conditions, alarms and state machines by name. */
  static boolean isExcludedTypeName(String type) {
    return type != null && (type.endsWith("EventType") || type.endsWith("ConditionType")
        || type.endsWith("AlarmType") || type.endsWith("StateMachineType"));
  }

  private NodeId toNodeId(String expanded) {
    return connection.getClient().map(client -> {
      try {
        return NodeIdMapper.toNodeId(expanded, client.getNamespaceTable());
      } catch (IllegalArgumentException e) {
        return null;
      }
    }).orElse(null);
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
        node.typeDefinition(), (int) device.count(Kind.PROPERTY), (int) device.count(Kind.VALUE), monitored);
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
