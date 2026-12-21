package com.example.opcuademo.client.device;

import com.example.opcuademo.client.config.DeviceRule;
import com.example.opcuademo.client.device.DeviceIndex.Device;
import com.example.opcuademo.client.device.DeviceIndex.Kind;
import com.example.opcuademo.client.device.DeviceIndex.ObjectKinds;
import com.example.opcuademo.client.model.NodeSummary;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Whether a folder (an Object with Variables directly under it) holds the values of a device, for
 * the list VDMS onboards from (docs/DEVICE-DETECTION.md, section 8). Device detection answers "which
 * Object is a device"; it accepts any vendor type that owns variables, so a server's test data and
 * memory buffers are devices to it. This asks for more: fixed rules, the first match wins, and
 * {@link Category#UNKNOWN} when nothing decides. No folder name decides anything.
 *
 * <p>The result sorts a list, nothing else: what is monitored, forwarded or written never depends on
 * it.
 */
public final class FolderClassifier {

  public enum Category {
    /** Holds the values of a device or of a part of one. */
    DEVICE,
    /** Server infrastructure, test data or raw memory. */
    SYSTEM,
    /** Only describes a device: its nameplate. */
    METADATA,
    /** The server's model does not say. */
    UNKNOWN
  }

  /** The rules, in the order they are tried. */
  public enum Rule {
    /** An event, condition, state machine or excluded path, or inside one: SYSTEM. */
    EXCLUDED,
    /** Every variable is a nameplate Property: METADATA. */
    NAMEPLATE_ONLY,
    /** Its device, or one above it, carries a device marker (any rule but VENDOR_TYPE, REPEATED_LAYOUT, STRUCTURE): DEVICE. */
    DEVICE_MARKER,
    /** Every data variable is named as an OPC UA data type: SYSTEM. */
    DATA_TYPE_NAMES,
    /** Every data variable is named as a memory address: SYSTEM. */
    ADDRESS_NAMES,
    /** Its device is a part of a larger vendor-typed device, or has such parts: DEVICE. */
    TYPED_ASSEMBLY,
    /** None of the above: UNKNOWN. */
    NONE
  }

  /**
   * @param reason what the rule found, in words
   * @param evidence what else is known about the folder; it did not decide
   */
  public record Result(Category category, Rule rule, String reason, List<String> evidence) {}

  /** The device rules that stand for a marker in the server's model or for the operator's own configuration. */
  private static final Set<DeviceRule> MARKERS =
      EnumSet.complementOf(EnumSet.of(DeviceRule.VENDOR_TYPE, DeviceRule.REPEATED_LAYOUT, DeviceRule.STRUCTURE));

  /** Fewer data variables than this say nothing about how a folder names them. */
  static final int MIN_NAMED_ALIKE = 3;

  /** {@code Int32}, {@code Int32Value}: the built-in and abstract data types of OPC UA Part 6 and Part 3. */
  private static final Pattern DATA_TYPE_NAME = Pattern.compile(
      "(Boolean|SByte|Byte|U?Int16|U?Int32|U?Int64|U?Integer|Number|Float|Double|String|DateTime|Guid|ByteString"
          + "|XmlElement|NodeId|ExpandedNodeId|StatusCode|QualifiedName|LocalizedText|Variant|Enumeration|Structure)"
          + "(Value)?");

  /** {@code 0000001F}: at least 6 hexadecimal digits, one of them 0 to 9. */
  private static final Pattern ADDRESS_NAME = Pattern.compile("(?=.*\\d)[0-9A-Fa-f]{6,}");

  private static final Set<String> MEASUREMENT_PROPERTIES = Set.of("EngineeringUnits", "EURange", "InstrumentRange");

  private final Map<String, NodeSummary> byId = new LinkedHashMap<>();
  private final Map<String, List<NodeSummary>> variablesOf = new HashMap<>();
  private final Map<String, Device> deviceOfVariable = new HashMap<>();
  /** Devices that are part of a larger vendor-typed device, with that device; and the larger ones themselves. */
  private final Map<String, NodeSummary> assemblyOf = new HashMap<>();
  private final DeviceIndex index;
  private final ObjectKinds kinds;

  private FolderClassifier(Collection<NodeSummary> nodes, DeviceIndex index, ObjectKinds kinds) {
    this.index = index;
    this.kinds = kinds;
    nodes.forEach(n -> byId.putIfAbsent(n.nodeId(), n));
    for (NodeSummary n : byId.values()) {
      if ("Variable".equals(n.nodeClass())) {
        for (String parent : new LinkedHashSet<>(n.parentNodeIds())) {
          variablesOf.computeIfAbsent(parent, k -> new ArrayList<>()).add(n);
        }
      }
    }
    for (Device device : index.devices()) {
      device.members().stream().filter(m -> m.kind() != Kind.METHOD)
          .forEach(m -> deviceOfVariable.putIfAbsent(m.node().nodeId(), device));
    }
    for (Device device : index.devices()) {
      if (isVendorTyped(device)) {
        NodeSummary larger = largerDevice(device.node());
        if (larger != null) {
          assemblyOf.put(device.node().nodeId(), larger);
          assemblyOf.putIfAbsent(larger.nodeId(), larger);
        }
      }
    }
  }

  /**
   * The category of every Object with Variables directly under it, by its NodeId.
   *
   * @param nodes the node inventory
   * @param index the devices found in the same inventory
   */
  public static Map<String, Result> classify(Collection<NodeSummary> nodes, DeviceIndex index, ObjectKinds kinds) {
    FolderClassifier classifier = new FolderClassifier(nodes, index, kinds);
    Map<String, Result> results = new LinkedHashMap<>();
    for (NodeSummary node : classifier.byId.values()) {
      if ("Object".equals(node.nodeClass()) && classifier.variablesOf.containsKey(node.nodeId())) {
        results.put(node.nodeId(), classifier.classify(node));
      }
    }
    return results;
  }

  private Result classify(NodeSummary folder) {
    List<NodeSummary> variables = variablesOf.get(folder.nodeId());
    List<NodeSummary> data = variables.stream().filter(v -> DeviceIndex.kind(v) == Kind.VALUE).toList();
    List<Device> devices = devicesOf(folder, variables);
    List<String> evidence = evidence(devices, variables);

    if (DeviceIndex.excludedOrInsideExcluded(folder, byId, kinds)) {
      return new Result(Category.SYSTEM, Rule.EXCLUDED,
          "It is, or is inside, an event, condition, state machine or excluded path", evidence);
    }
    if (variables.stream().allMatch(v -> DeviceIndex.isIdentification(v, byId))) {
      return new Result(Category.METADATA, Rule.NAMEPLATE_ONLY, "It only holds nameplate properties", evidence);
    }
    if (!devices.isEmpty()) {
      List<Device> marked = devices.stream().map(this::markedDevice).toList();
      if (!marked.contains(null)) {
        Device first = marked.get(0);
        return new Result(Category.DEVICE, Rule.DEVICE_MARKER,
            "Belongs to " + DeviceIndex.name(first.node()) + ": " + first.detection().reason(), evidence);
      }
    }
    if (namedAlike(data, DATA_TYPE_NAME)) {
      return new Result(Category.SYSTEM, Rule.DATA_TYPE_NAMES,
          "All " + data.size() + " variables are named after data types, e.g. " + DeviceIndex.name(data.get(0)), evidence);
    }
    if (namedAlike(data, ADDRESS_NAME)) {
      return new Result(Category.SYSTEM, Rule.ADDRESS_NAMES,
          "All " + data.size() + " variables are named as memory addresses, e.g. " + DeviceIndex.name(data.get(0)), evidence);
    }
    if (!devices.isEmpty() && devices.stream().allMatch(d -> assemblyOf.containsKey(d.node().nodeId()))) {
      Device first = devices.get(0);
      NodeSummary larger = assemblyOf.get(first.node().nodeId());
      return new Result(Category.DEVICE, Rule.TYPED_ASSEMBLY, larger.nodeId().equals(first.node().nodeId())
          ? DeviceIndex.name(larger) + " (" + larger.typeDefinition() + ") is built from parts with types of their own"
          : "Part of " + DeviceIndex.name(larger) + " (" + larger.typeDefinition() + ")", evidence);
    }
    return new Result(Category.UNKNOWN, Rule.NONE, undecided(devices), evidence);
  }

  /** Why no rule decided: what there is, and what is missing. */
  private static String undecided(List<Device> devices) {
    if (devices.isEmpty()) {
      return "Not inside an Object that could be a device";
    }
    return devices.stream().filter(FolderClassifier::isVendorTyped).findFirst()
        .map(d -> "Has a type of its own (" + d.node().typeDefinition() + "), but nothing marks it as a device")
        .orElse("No device marker and no type of its own");
  }

  /**
   * The devices the folder stands for: itself, when it is one; else the devices its variables belong
   * to (a folder inside a device, or one that organizes variables of several). Empty when one of its
   * variables belongs to no device.
   */
  private List<Device> devicesOf(NodeSummary folder, List<NodeSummary> variables) {
    Device own = index.get(folder.nodeId()).orElse(null);
    if (own != null) {
      return List.of(own);
    }
    Set<Device> devices = new LinkedHashSet<>();
    for (NodeSummary v : variables) {
      Device device = deviceOfVariable.get(v.nodeId());
      if (device == null) {
        return List.of();
      }
      devices.add(device);
    }
    return List.copyOf(devices);
  }

  /** The device itself or the nearest one above it that a marker found; null when there is none. */
  private Device markedDevice(Device device) {
    Set<String> seen = new HashSet<>();
    for (Device d = device; d != null && seen.add(d.node().nodeId()); d = index.get(d.parentDeviceId()).orElse(null)) {
      if (d.detection() != null && MARKERS.contains(d.detection().rule())) {
        return d;
      }
    }
    return null;
  }

  private static boolean isVendorTyped(Device device) {
    return device.detection() != null && device.detection().rule() == DeviceRule.VENDOR_TYPE;
  }

  /**
   * The vendor-typed device this Object is a part of: up its HasComponent references, through folders
   * and plain Objects (the sample server's pipes and drums are folder types), to the nearest one. Null
   * as soon as a reference only organizes.
   */
  private NodeSummary largerDevice(NodeSummary object) {
    Set<String> seen = new HashSet<>();
    NodeSummary node = object;
    while (node != null && seen.add(node.nodeId()) && DeviceClassifier.PART_REFERENCES.contains(node.referenceType())) {
      node = byId.get(node.parentNodeId());
      if (node != null && index.get(node.nodeId()).filter(FolderClassifier::isVendorTyped).isPresent()) {
        return node;
      }
    }
    return null;
  }

  private static boolean namedAlike(List<NodeSummary> data, Pattern pattern) {
    return data.size() >= MIN_NAMED_ALIKE
        && data.stream().allMatch(v -> pattern.matcher(String.valueOf(DeviceIndex.name(v))).matches());
  }

  private List<String> evidence(List<Device> devices, List<NodeSummary> variables) {
    List<String> evidence = new ArrayList<>();
    devices.stream().limit(3).filter(d -> d.detection() != null).forEach(d -> evidence.add(
        "Device rule " + d.detection().rule() + ": " + d.detection().reason()));
    if (devices.isEmpty()) {
      evidence.add("At least one of its variables belongs to no device");
    }
    count(evidence, variables, v -> DeviceIndex.kind(v) == Kind.PROPERTY, "Properties");
    count(evidence, variables, v -> variablesOf.getOrDefault(v.nodeId(), List.of()).stream()
        .anyMatch(p -> MEASUREMENT_PROPERTIES.contains(DeviceIndex.name(p))), "With a unit or range");
    return List.copyOf(evidence);
  }

  private static void count(List<String> evidence, List<NodeSummary> variables, Predicate<NodeSummary> test, String what) {
    long count = variables.stream().filter(test).count();
    if (count > 0) {
      evidence.add(what + ": " + count + " of " + variables.size() + (variables.size() == 1 ? " variable" : " variables"));
    }
  }
}
