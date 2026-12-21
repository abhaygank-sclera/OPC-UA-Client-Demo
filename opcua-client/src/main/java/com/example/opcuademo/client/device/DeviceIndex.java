package com.example.opcuademo.client.device;

import com.example.opcuademo.client.config.DeviceRule;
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
 * Groups the discovered variables (and, with the standard rules, methods) under the device that
 * owns them. Two ways, chosen by {@code opcua.devices.detection}:
 *
 * <p><b>Structure</b> ({@link #build(Collection, ObjectKinds)}), the rule the client used first:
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
 * <p><b>Standard</b> ({@link #build(Collection, ObjectKinds, DeviceClassifier)}): the Objects that
 * the rules of {@link DeviceClassifier} recognise are devices (DI types, entry points, nameplate
 * data, vendor types, configured paths and types). A variable belongs to the nearest such device
 * above it; folders, sub-groups and plain Objects on the way are parts of that device. A variable
 * with no device above it falls back to the structure rule (rule STRUCTURE). A device inside
 * another one is listed as a device of its own, with the other as its parent.
 *
 * <p>Variables below folders only (no Object above them) belong to no device either way.
 */
public final class DeviceIndex {

  /** How the index tells folders and non-device objects apart; the service backs it with the server's type tree. */
  public interface ObjectKinds {
    /** FolderType or a subtype of it, e.g. DI's FunctionalGroupType: it only groups. */
    boolean isFolder(NodeSummary object);

    /** Never a device, and nothing below it belongs to one (events, conditions, state machines, excluded paths). */
    boolean isExcluded(NodeSummary object);

    /**
     * The type (an expanded NodeId) is {@code superType} or a subtype of it. Without the server's
     * type tree only equality is known.
     */
    default boolean isSubtypeOf(String type, String superType) {
      return type != null && type.equals(superType);
    }

    /** The Object's type is listed in {@code opcua.devices.types} (rule CONFIGURED). */
    default boolean isConfiguredType(NodeSummary object) {
      return false;
    }
  }

  /** PROPERTY: describes the device (nameplate, configuration); VALUE: a data variable; METHOD: a method. */
  public enum Kind { PROPERTY, VALUE, METHOD }

  /**
   * A variable or method of a device.
   *
   * @param name its browse path below the device, e.g. {@code ParameterSet/CHWFlowRate}
   * @param identification a nameplate property (Manufacturer, SerialNumber, AssetId, ...) or one in
   *     the device's Identification group
   */
  public record Member(NodeSummary node, String name, Kind kind, boolean identification) {}

  /**
   * Why an Object is a device.
   *
   * @param reason the rule's finding in words, e.g. {@code child of DI DeviceSet}
   */
  public record Detection(DeviceRule rule, String reason) {}

  /**
   * A device and its members, in discovery order.
   *
   * @param parentDeviceId the nearest device above this one (a modular device's root), or null
   */
  public record Device(NodeSummary node, Detection detection, String parentDeviceId, List<Member> members) {
    public long count(Kind kind) {
      return members.stream().filter(m -> m.kind() == kind).count();
    }
  }

  /** DI names of standard sub-groups of a device, as the structure rule knows them. */
  private static final Set<String> SUB_GROUPS = Set.of("ParameterSet", "MethodSet");

  private static final Detection STRUCTURE = new Detection(DeviceRule.STRUCTURE,
      "the nearest Object above its variables that is not a folder");

  private final List<Device> devices;
  private final Map<String, Device> byId;
  private final int variablesOutsideDevices;

  private DeviceIndex(List<Device> devices, int variablesOutsideDevices) {
    this.devices = List.copyOf(devices);
    this.byId = new HashMap<>();
    devices.forEach(d -> byId.put(d.node().nodeId(), d));
    this.variablesOutsideDevices = variablesOutsideDevices;
  }

  // region structure rule

  /** The structure rule only ({@code opcua.devices.detection: structure}). */
  public static DeviceIndex build(Collection<NodeSummary> nodes, ObjectKinds kinds) {
    Map<String, NodeSummary> byId = byId(nodes);
    Map<String, List<Member>> members = new LinkedHashMap<>();
    int outside = 0;
    for (NodeSummary v : byId.values()) {
      if (!"Variable".equals(v.nodeClass()) || insideVariable(v, byId)) {
        continue;
      }
      Optional<Owner> owner = structureOwner(v, byId, kinds);
      if (owner.isEmpty()) {
        outside++;
        continue;
      }
      members.computeIfAbsent(owner.get().node().nodeId(), k -> new ArrayList<>())
          .add(member(v, owner.get().relativeName(), byId));
    }
    List<Device> devices = new ArrayList<>();
    members.forEach((id, list) -> devices.add(new Device(byId.get(id), STRUCTURE, null, List.copyOf(list))));
    return new DeviceIndex(sorted(devices), outside);
  }

  /** The nearest device Object above the variable, over all its parents. */
  private static Optional<Owner> structureOwner(NodeSummary variable, Map<String, NodeSummary> byId, ObjectKinds kinds) {
    Walk walk = new Walk(variable);
    while (walk.hasNext()) {
      NodeSummary p = byId.get(walk.next());
      if (p == null || !"Object".equals(p.nodeClass())) {
        continue; // a browse root, or something that cannot own variables
      }
      if (!kinds.isFolder(p) && !SUB_GROUPS.contains(name(p))) {
        return excludedOrInsideExcluded(p, byId, kinds)
            ? Optional.empty()
            : Optional.of(new Owner(p, walk.relativeName(p.nodeId(), byId), false));
      }
      walk.enqueueParents(p);
    }
    return Optional.empty();
  }

  // endregion

  // region standard rules

  /** The rules of the classifier, then the structure rule for what is left ({@code opcua.devices.detection: standard}). */
  public static DeviceIndex build(Collection<NodeSummary> nodes, ObjectKinds kinds, DeviceClassifier classifier) {
    Map<String, NodeSummary> byId = byId(nodes);
    Map<String, List<NodeSummary>> children = new HashMap<>();
    for (NodeSummary n : byId.values()) {
      for (String parent : n.parentNodeIds()) {
        children.computeIfAbsent(parent, k -> new ArrayList<>()).add(n);
      }
    }
    // Only devices found by a rule claim variables of the parts below them. Structure devices are
    // kept apart, so the result does not depend on the order in which variables are visited.
    Map<String, Detection> detected = new LinkedHashMap<>(classifier.classify(byId, children, kinds));
    if (classifier.isEnabled(DeviceRule.REPEATED_LAYOUT)) {
      detected.putAll(repeatedLayouts(byId, kinds, classifier, detected));
    }
    Map<String, Detection> fallbacks = new HashMap<>();

    Map<String, List<Member>> members = new LinkedHashMap<>();
    int outside = 0;
    for (NodeSummary n : byId.values()) {
      boolean variable = "Variable".equals(n.nodeClass());
      if (!(variable || "Method".equals(n.nodeClass())) || insideVariable(n, byId)) {
        continue;
      }
      Optional<Owner> owner = standardOwner(n, byId, kinds, classifier, detected);
      if (owner.isEmpty()) {
        if (variable) {
          outside++;
        }
        continue;
      }
      if (owner.get().fallback()) {
        if (!variable) {
          continue; // a method alone does not make a device
        }
        fallbacks.putIfAbsent(owner.get().node().nodeId(), STRUCTURE);
      }
      members.computeIfAbsent(owner.get().node().nodeId(), k -> new ArrayList<>())
          .add(member(n, owner.get().relativeName(), byId));
    }

    // Listed: devices with members, and the rule-found devices above them (a modular device's root).
    Map<String, String> parents = new HashMap<>();
    Deque<String> work = new ArrayDeque<>(members.keySet());
    Set<String> listed = new HashSet<>(members.keySet());
    while (!work.isEmpty()) {
      String id = work.poll();
      String parent = deviceAbove(byId.get(id), byId, detected);
      if (parent != null) {
        parents.put(id, parent);
        if (listed.add(parent)) {
          work.add(parent);
        }
      }
    }
    List<Device> devices = new ArrayList<>();
    for (String id : listed) {
      devices.add(new Device(byId.get(id), detected.getOrDefault(id, fallbacks.get(id)), parents.get(id),
          List.copyOf(members.getOrDefault(id, List.of()))));
    }
    return new DeviceIndex(sorted(devices), outside);
  }

  /**
   * The nearest device above the variable or method, over all its parents. Folders, sub-groups,
   * entry points and plain Objects are passed on the way; with no device above, the nearest plain
   * Object (the structure rule), when that rule is on.
   */
  private static Optional<Owner> standardOwner(NodeSummary node, Map<String, NodeSummary> byId, ObjectKinds kinds,
      DeviceClassifier classifier, Map<String, Detection> detected) {
    Walk walk = new Walk(node);
    NodeSummary nearestPlain = null;
    while (walk.hasNext()) {
      NodeSummary p = byId.get(walk.next());
      if (p == null || !"Object".equals(p.nodeClass())) {
        continue;
      }
      if (detected.containsKey(p.nodeId())) {
        return Optional.of(new Owner(p, walk.relativeName(p.nodeId(), byId), false));
      }
      if (!kinds.isFolder(p) && !classifier.isContainer(p) && !classifier.isEntryPoint(p, byId)) {
        if (excludedOrInsideExcluded(p, byId, kinds)) {
          return Optional.empty();
        }
        if (nearestPlain == null) {
          nearestPlain = p; // a part of a device above, or the device itself if there is none
        }
      }
      walk.enqueueParents(p);
    }
    if (nearestPlain == null || !classifier.isEnabled(DeviceRule.STRUCTURE)) {
      return Optional.empty();
    }
    return Optional.of(new Owner(nearestPlain, walk.relativeName(nearestPlain.nodeId(), byId), true));
  }

  /**
   * Rule REPEATED_LAYOUT, for servers that are only folders: an Object (a folder too) is a device when a
   * sibling holds the same variables, at the same paths below it, at least {@link #MIN_REPEATED} of them;
   * e.g. a gateway's {@code Channel1/Meter1} and {@code Channel1/Meter2} with the same tags. Only where no
   * other rule found a device: at the Object, above it or below it. Groups (ParameterSet, DeviceSet),
   * excluded Objects and what lies below a Variable never qualify. Layouts are compared along the first
   * (shortest) path of each node, so an Organizes cycle does not repeat them.
   */
  static Map<String, Detection> repeatedLayouts(Map<String, NodeSummary> byId, ObjectKinds kinds,
      DeviceClassifier classifier, Map<String, Detection> detected) {
    Map<String, List<NodeSummary>> tree = new HashMap<>(); // children by their first parent
    for (NodeSummary n : byId.values()) {
      if (n.parentNodeId() != null) {
        tree.computeIfAbsent(n.parentNodeId(), k -> new ArrayList<>()).add(n);
      }
    }
    Layouts layouts = new Layouts(tree, kinds);
    Set<String> aboveDetected = new HashSet<>(); // Objects with a rule-found device below them
    for (String id : detected.keySet()) {
      NodeSummary device = byId.get(id);
      Set<String> seen = new HashSet<>();
      for (NodeSummary p = device == null ? null : byId.get(device.parentNodeId());
          p != null && seen.add(p.nodeId()); p = byId.get(p.parentNodeId())) {
        aboveDetected.add(p.nodeId());
      }
    }

    Map<String, Detection> found = new LinkedHashMap<>();
    for (List<NodeSummary> siblings : tree.values()) {
      Map<Integer, List<NodeSummary>> byLayout = new LinkedHashMap<>();
      for (NodeSummary o : siblings) {
        if (!"Object".equals(o.nodeClass()) || detected.containsKey(o.nodeId()) || aboveDetected.contains(o.nodeId())
            || classifier.isContainer(o) || classifier.isEntryPoint(o, byId)) {
          continue;
        }
        int layout = layouts.of(o);
        if (layouts.variables(layout) >= MIN_REPEATED && !insideVariable(o, byId)
            && !excludedOrInsideExcluded(o, byId, kinds) && deviceAbove(o, byId, detected) == null) {
          byLayout.computeIfAbsent(layout, k -> new ArrayList<>()).add(o);
        }
      }
      for (List<NodeSummary> same : byLayout.values()) {
        if (same.size() < 2) {
          continue;
        }
        for (NodeSummary o : same) {
          NodeSummary other = same.get(same.get(0) == o ? 1 : 0);
          found.put(o.nodeId(), new Detection(DeviceRule.REPEATED_LAYOUT, "the same "
              + layouts.variables(layouts.of(o)) + " variables at the same paths as " + name(other)));
        }
      }
    }
    return found;
  }

  /** A layout needs at least this many variables: one alike variable says nothing. */
  static final int MIN_REPEATED = 2;

  /**
   * The layout of an Object: the names of the Variables below it and of the Objects on the way, as a
   * number; two Objects have the same number when they hold the same variables at the same relative paths.
   * Excluded Objects, Methods and what lies below a Variable are left out.
   */
  private static final class Layouts {
    private final Map<String, List<NodeSummary>> tree;
    private final ObjectKinds kinds;
    private final Map<String, Integer> byNode = new HashMap<>();
    private final Map<String, Integer> ids = new HashMap<>();
    private final List<Integer> variableCounts = new ArrayList<>();
    private final Set<String> computing = new HashSet<>();

    Layouts(Map<String, List<NodeSummary>> tree, ObjectKinds kinds) {
      this.tree = tree;
      this.kinds = kinds;
      ids.put("", 0);
      variableCounts.add(0);
    }

    int variables(int layout) {
      return variableCounts.get(layout);
    }

    int of(NodeSummary object) {
      Integer known = byNode.get(object.nodeId());
      if (known != null) {
        return known;
      }
      if (!computing.add(object.nodeId())) {
        return 0; // a cycle along first parents; cannot happen with paths, guarded anyway
      }
      List<String> entries = new ArrayList<>();
      int count = 0;
      for (NodeSummary child : tree.getOrDefault(object.nodeId(), List.of())) {
        if ("Variable".equals(child.nodeClass())) {
          entries.add("v:" + name(child));
          count++;
        } else if ("Object".equals(child.nodeClass()) && !kinds.isExcluded(child)) {
          int layout = of(child);
          if (variables(layout) > 0) {
            entries.add("o:" + name(child) + "{" + layout + "}");
            count += variables(layout);
          }
        }
      }
      entries.sort(Comparator.naturalOrder());
      String key = String.join("|", entries);
      int counted = count;
      int layout = ids.computeIfAbsent(key, k -> {
        variableCounts.add(counted);
        return variableCounts.size() - 1;
      });
      computing.remove(object.nodeId());
      byNode.put(object.nodeId(), layout);
      return layout;
    }
  }

  /** The nearest device above a device, over all its parents; null when there is none. */
  private static String deviceAbove(NodeSummary device, Map<String, NodeSummary> byId, Map<String, Detection> detected) {
    Walk walk = new Walk(device);
    while (walk.hasNext()) {
      String id = walk.next();
      if (detected.containsKey(id)) {
        return id;
      }
      NodeSummary p = byId.get(id);
      if (p != null) {
        walk.enqueueParents(p);
      }
    }
    return null;
  }

  // endregion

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

  public static Kind kind(NodeSummary node) {
    if ("Method".equals(node.nodeClass())) {
      return Kind.METHOD;
    }
    return "PropertyType".equals(node.typeDefinition()) || "HasProperty".equals(node.referenceType())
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

  /** The object, or an Object above it on its first path, is excluded: e.g. a sub-object of an alarm. */
  static boolean excludedOrInsideExcluded(NodeSummary object, Map<String, NodeSummary> byId, ObjectKinds kinds) {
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

  private static Member member(NodeSummary node, String relativeName, Map<String, NodeSummary> byId) {
    return new Member(node, relativeName, kind(node), isIdentification(node, byId));
  }

  /** A Property with a nameplate name, or one in an Identification group: it describes the device. */
  static boolean isIdentification(NodeSummary node, Map<String, NodeSummary> byId) {
    return kind(node) == Kind.PROPERTY
        && (DeviceClassifier.isNameplateName(name(node))
            || node.parentNodeIds().stream().map(byId::get)
                .anyMatch(p -> p != null && "Object".equals(p.nodeClass()) && "Identification".equals(name(p))));
  }

  private static Map<String, NodeSummary> byId(Collection<NodeSummary> nodes) {
    Map<String, NodeSummary> byId = new LinkedHashMap<>();
    nodes.forEach(n -> byId.putIfAbsent(n.nodeId(), n));
    return byId;
  }

  private static List<Device> sorted(List<Device> devices) {
    devices.sort(Comparator.comparing((Device d) -> d.node().path(), Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(d -> d.node().nodeId()));
    return devices;
  }

  /**
   * @param fallback found by the structure rule because no device lies above it (standard rules only)
   */
  private record Owner(NodeSummary node, String relativeName, boolean fallback) {}

  /** Breadth-first walk upwards over all parents, remembering how each node was reached. */
  private static final class Walk {
    private final String start;
    private final Map<String, String> reachedFrom = new HashMap<>(); // node -> the child it was reached from
    private final Deque<String> queue = new ArrayDeque<>();
    private final Set<String> seen = new HashSet<>();

    Walk(NodeSummary start) {
      this.start = start.nodeId();
      seen.add(start.nodeId());
      enqueueParents(start);
    }

    boolean hasNext() {
      return !queue.isEmpty();
    }

    String next() {
      return queue.poll();
    }

    void enqueueParents(NodeSummary node) {
      for (String parent : node.parentNodeIds()) {
        if (seen.add(parent)) {
          reachedFrom.put(parent, node.nodeId());
          queue.add(parent);
        }
      }
    }

    /** The browse names from just below {@code ownerId} down to the start, e.g. {@code ParameterSet/CHWFlowRate}. */
    String relativeName(String ownerId, Map<String, NodeSummary> byId) {
      List<String> names = new ArrayList<>();
      String current = reachedFrom.get(ownerId);
      while (current != null) {
        names.add(name(byId.get(current)));
        if (current.equals(start)) {
          break;
        }
        current = reachedFrom.get(current);
      }
      return String.join("/", names);
    }
  }
}
