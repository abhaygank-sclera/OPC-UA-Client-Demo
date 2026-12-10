package com.example.opcuademo.client.device;

import com.example.opcuademo.client.model.NodeSummary;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Groups the discovered variables under the device that owns them. OPC UA has no general "device"
 * flag (only the DI companion specification has a DeviceType), so the rule is structural:
 *
 * <ol>
 *   <li>Anything below a Variable is metadata of that variable (EngineeringUnits, EURange,
 *       TrueState, a server's simulation settings) and belongs to no device.</li>
 *   <li>For every other Variable, its parents are searched upwards, breadth-first over every
 *       parent (a variable can also be organized by a Favorites folder). Folders and the DI
 *       sub-groups {@code ParameterSet} and {@code MethodSet} are passed through; the nearest other
 *       Object is the variable's device.</li>
 *   <li>Objects that are not devices themselves, such as alarms, conditions and state machines, or
 *       paths excluded by configuration, are no owner: their variables, and those of any Object
 *       inside them, belong to no device.</li>
 * </ol>
 *
 * Variables below folders only (no Object above them) belong to no device either.
 */
public final class DeviceIndex {

  /** How the index tells folders and non-device objects apart; the service backs it with the server's type tree. */
  public interface ObjectKinds {
    /** FolderType or a subtype of it, e.g. DI's FunctionalGroupType: it only groups. */
    boolean isFolder(NodeSummary object);

    /** Never a device, and nothing below it belongs to one (events, conditions, state machines, excluded paths). */
    boolean isExcluded(NodeSummary object);
  }

  /** PROPERTY: describes the device (nameplate, configuration); VALUE: a data variable. */
  public enum Kind { PROPERTY, VALUE }

  /**
   * A variable of a device.
   *
   * @param name its browse path below the device, e.g. {@code ParameterSet/CHWFlowRate}
   */
  public record Member(NodeSummary node, String name, Kind kind) {}

  /** A device and its variables, in discovery order. */
  public record Device(NodeSummary node, List<Member> members) {
    public long count(Kind kind) {
      return members.stream().filter(m -> m.kind() == kind).count();
    }
  }

  /** DI names of standard sub-groups of a device: their variables belong to the device. */
  private static final Set<String> SUB_GROUPS = Set.of("ParameterSet", "MethodSet");

  private final List<Device> devices;
  private final Map<String, Device> byId;
  private final int variablesOutsideDevices;

  private DeviceIndex(List<Device> devices, int variablesOutsideDevices) {
    this.devices = List.copyOf(devices);
    this.byId = new HashMap<>();
    devices.forEach(d -> byId.put(d.node().nodeId(), d));
    this.variablesOutsideDevices = variablesOutsideDevices;
  }

  public static DeviceIndex build(Collection<NodeSummary> nodes, ObjectKinds kinds) {
    Map<String, NodeSummary> byId = new LinkedHashMap<>();
    nodes.forEach(n -> byId.putIfAbsent(n.nodeId(), n));
    Map<String, List<Member>> members = new LinkedHashMap<>();
    int outside = 0;
    for (NodeSummary v : byId.values()) {
      if (!"Variable".equals(v.nodeClass()) || insideVariable(v, byId)) {
        continue;
      }
      Optional<Owner> owner = owner(v, byId, kinds);
      if (owner.isEmpty()) {
        outside++;
        continue;
      }
      members.computeIfAbsent(owner.get().node().nodeId(), k -> new ArrayList<>())
          .add(new Member(v, owner.get().relativeName(), kind(v)));
    }
    List<Device> devices = new ArrayList<>();
    members.forEach((id, list) -> devices.add(new Device(byId.get(id), List.copyOf(list))));
    devices.sort(Comparator.comparing((Device d) -> d.node().path(), Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(d -> d.node().nodeId()));
    return new DeviceIndex(devices, outside);
  }

  public List<Device> devices() {
    return devices;
  }

  public Optional<Device> get(String nodeId) {
    return Optional.ofNullable(byId.get(nodeId));
  }

  /** Variables (not metadata of other variables) that belong to no device. */
  public int variablesOutsideDevices() {
    return variablesOutsideDevices;
  }

  public static Kind kind(NodeSummary variable) {
    return "PropertyType".equals(variable.typeDefinition()) || "HasProperty".equals(variable.referenceType())
        ? Kind.PROPERTY
        : Kind.VALUE;
  }

  /** True when a Variable lies above it on its first (shortest) path: it is metadata of that variable. */
  static boolean insideVariable(NodeSummary node, Map<String, NodeSummary> byId) {
    Set<String> seen = new HashSet<>();
    NodeSummary p = byId.get(node.parentNodeId());
    while (p != null && seen.add(p.nodeId())) {
      if ("Variable".equals(p.nodeClass())) {
        return true;
      }
      p = byId.get(p.parentNodeId());
    }
    return false;
  }

  private record Owner(NodeSummary node, String relativeName) {}

  /** The nearest device Object above the variable, over all its parents. */
  private static Optional<Owner> owner(NodeSummary variable, Map<String, NodeSummary> byId, ObjectKinds kinds) {
    Map<String, String> reachedFrom = new HashMap<>(); // node -> the child it was reached from
    Deque<String> queue = new ArrayDeque<>();
    Set<String> seen = new HashSet<>();
    seen.add(variable.nodeId());
    for (String parent : variable.parentNodeIds()) {
      if (seen.add(parent)) {
        reachedFrom.put(parent, variable.nodeId());
        queue.add(parent);
      }
    }
    while (!queue.isEmpty()) {
      NodeSummary p = byId.get(queue.poll());
      if (p == null || !"Object".equals(p.nodeClass())) {
        continue; // a browse root, or something that cannot own variables
      }
      if (!kinds.isFolder(p) && !SUB_GROUPS.contains(name(p))) {
        return excludedOrInsideExcluded(p, byId, kinds)
            ? Optional.empty()
            : Optional.of(new Owner(p, relativeName(p.nodeId(), variable.nodeId(), reachedFrom, byId)));
      }
      for (String parent : p.parentNodeIds()) {
        if (seen.add(parent)) {
          reachedFrom.put(parent, p.nodeId());
          queue.add(parent);
        }
      }
    }
    return Optional.empty();
  }

  /** The object, or an Object above it on its first path, is excluded: e.g. a sub-object of an alarm. */
  private static boolean excludedOrInsideExcluded(NodeSummary object, Map<String, NodeSummary> byId, ObjectKinds kinds) {
    Set<String> seen = new HashSet<>();
    NodeSummary p = object;
    while (p != null && seen.add(p.nodeId())) {
      if ("Object".equals(p.nodeClass()) && kinds.isExcluded(p)) {
        return true;
      }
      p = byId.get(p.parentNodeId());
    }
    return false;
  }

  /** The browse names from just below the owner down to the variable, e.g. {@code ParameterSet/CHWFlowRate}. */
  private static String relativeName(String ownerId, String variableId, Map<String, String> reachedFrom,
      Map<String, NodeSummary> byId) {
    List<String> names = new ArrayList<>();
    String current = reachedFrom.get(ownerId);
    while (current != null) {
      names.add(name(byId.get(current)));
      if (current.equals(variableId)) {
        break;
      }
      current = reachedFrom.get(current);
    }
    return String.join("/", names);
  }

  /** The BrowseName without its namespace index ({@code 1:Pressure} gives {@code Pressure}). */
  static String name(NodeSummary node) {
    if (node == null) {
      return "?";
    }
    String browseName = node.browseName();
    if (browseName == null || browseName.isEmpty()) {
      return node.displayName();
    }
    int colon = browseName.indexOf(':');
    return colon >= 0 && browseName.substring(0, colon).chars().allMatch(Character::isDigit)
        ? browseName.substring(colon + 1)
        : browseName;
  }
}
