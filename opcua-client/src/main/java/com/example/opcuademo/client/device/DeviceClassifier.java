package com.example.opcuademo.client.device;

import com.example.opcuademo.client.config.DeviceRule;
import com.example.opcuademo.client.device.DeviceIndex.Detection;
import com.example.opcuademo.client.device.DeviceIndex.ObjectKinds;
import com.example.opcuademo.client.discovery.BrowsePathPattern;
import com.example.opcuademo.client.model.NodeSummary;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The device rules of docs/DEVICE-DETECTION.md (section 4, rules 0 to 6), tried strongest first on
 * every discovered Object. Rule 7 (structure) is applied by {@link DeviceIndex} to the variables
 * that no device found here claims.
 *
 * <p>Standard NodeIds are compared as expanded strings with their namespace URI, the form discovery
 * records ({@code nsu=http://opcfoundation.org/UA/DI/;i=5001}), so they match whatever namespace
 * index a server gives the DI or Machinery namespace.
 */
public final class DeviceClassifier {

  public static final String DI_NAMESPACE = "http://opcfoundation.org/UA/DI/";
  public static final String MACHINERY_NAMESPACE = "http://opcfoundation.org/UA/Machinery/";

  /** DI's DeviceSet and Machinery's Machines: every direct child is a device. */
  static final String DI_DEVICE_SET = di(5001);
  static final String MACHINERY_MACHINES = machinery(1001);

  /**
   * DI's other standard Objects: DeviceFeatures (a child of DeviceSet), NetworkSet and DeviceTopology.
   * They group nodes or describe the server; what they own themselves belongs to no device.
   */
  static final Set<String> DI_GROUPS = Set.of(di(15034), di(6078), di(6094));

  /** DI ComponentType: the supertype of DeviceType, SoftwareType and vendor device types. */
  static final String DI_COMPONENT_TYPE = di(15063);

  /** DI's device types by NodeId, for use while the type tree is not read: ComponentType, DeviceType, SoftwareType. */
  static final Set<String> DI_DEVICE_TYPES = Set.of(di(15063), di(1002), di(15106));

  static final String DI_VENDOR_NAMEPLATE = di(15035);
  static final String DI_TAG_NAMEPLATE = di(15048);

  /** Nameplate Interfaces: DI's two, and Machinery's subtypes of them (named for readable reasons). */
  static final Map<String, String> NAMEPLATE_INTERFACES = Map.of(
      DI_VENDOR_NAMEPLATE, "IVendorNameplateType",
      DI_TAG_NAMEPLATE, "ITagNameplateType",
      machinery(1003), "IMachineryItemVendorNameplateType",
      machinery(1010), "IMachineVendorNameplateType",
      machinery(1011), "IMachineTagNameplateType");

  /** Property names of DI's IVendorNameplateType and ITagNameplateType. */
  static final Set<String> NAMEPLATE_NAMES = Set.of(
      "Manufacturer", "ManufacturerUri", "Model", "ProductCode", "HardwareRevision", "SoftwareRevision",
      "DeviceRevision", "DeviceManual", "DeviceClass", "SerialNumber", "ProductInstanceUri",
      "RevisionCounter", "SoftwareReleaseDate", "PatchIdentifiers", "AssetId", "ComponentName");

  /**
   * Standard sub-groups of a device (DI ParameterSet, MethodSet, Identification; PA-DIM SignalSet):
   * never devices, their members belong to the device above them.
   */
  static final Set<String> CONTAINERS = Set.of("ParameterSet", "MethodSet", "SignalSet", "Identification");

  /** BrowseNames of an entry point copied without the DI or Machinery namespace (a "half-done" DI server). */
  static final Set<String> ENTRY_POINT_NAMES = Set.of("DeviceSet", "Machines");

  private static final String OBJECTS_FOLDER = "i=85";

  /** The namespace URI of an expanded NodeId: up to the first ";i=", ";s=", ";g=" or ";b=". */
  private static final Pattern NSU = Pattern.compile("nsu=(.+?);[isgb]=");

  private final Set<DeviceRule> rules;
  private final List<BrowsePathPattern> paths;

  /**
   * @param rules the rules that may fire (opcua.devices.rules)
   * @param paths rule CONFIGURED: browse-path patterns of devices (opcua.devices.paths)
   */
  public DeviceClassifier(Collection<DeviceRule> rules, List<BrowsePathPattern> paths) {
    this.rules = rules.isEmpty() ? EnumSet.noneOf(DeviceRule.class) : EnumSet.copyOf(rules);
    this.paths = List.copyOf(paths);
  }

  public boolean isEnabled(DeviceRule rule) {
    return rules.contains(rule);
  }

  /**
   * The devices among the Objects of the inventory, with the rule that found each.
   *
   * @param children every node by the NodeId of each of its parents
   */
  Map<String, Detection> classify(
      Map<String, NodeSummary> byId, Map<String, List<NodeSummary>> children, ObjectKinds kinds) {
    Map<String, Detection> devices = new LinkedHashMap<>();
    List<NodeSummary> assemblies = new ArrayList<>(); // vendor-typed Objects that are no device on their own
    for (NodeSummary o : byId.values()) {
      if (!"Object".equals(o.nodeClass()) || isEntryPoint(o, byId) || DeviceIndex.insideVariable(o, byId)
          || DeviceIndex.excludedOrInsideExcluded(o, byId, kinds)) {
        continue;
      }
      Optional<Detection> detection = detect(o, byId, children, kinds);
      if (detection.isPresent()) {
        devices.put(o.nodeId(), detection.get());
      } else if (isVendorType(o.typeDefinitionId()) && !kinds.isFolder(o) && !isContainer(o)) {
        assemblies.add(o);
      }
    }
    if (isEnabled(DeviceRule.VENDOR_TYPE)) {
      addAssemblies(assemblies, children, devices);
    }
    return devices;
  }

  /**
   * Rule 6, second part: an Object of a vendor type with devices among its parts (HasComponent) is
   * the device they belong to, even if it owns no variable itself; a boiler whose controllers and
   * transmitters are devices, for example. The parts stay devices and get it as their parent.
   * Repeated until nothing changes, so an assembly of assemblies is found too.
   */
  private static void addAssemblies(
      List<NodeSummary> candidates, Map<String, List<NodeSummary>> childrenById, Map<String, Detection> devices) {
    List<NodeSummary> assemblies = new ArrayList<>();
    boolean found = true;
    while (found) {
      found = false;
      for (Iterator<NodeSummary> it = candidates.iterator(); it.hasNext(); ) {
        NodeSummary o = it.next();
        if (!deviceParts(o, childrenById, devices).isEmpty()) {
          devices.put(o.nodeId(), null); // the reason follows once every assembly is known
          assemblies.add(o);
          it.remove();
          found = true;
        }
      }
    }
    for (NodeSummary o : assemblies) {
      devices.put(o.nodeId(), new Detection(DeviceRule.VENDOR_TYPE, "type " + o.typeDefinition()
          + " from namespace " + namespaceUri(o.typeDefinitionId()) + ", with the devices "
          + list(deviceParts(o, childrenById, devices)) + " as its parts"));
    }
  }

  private static Set<String> deviceParts(
      NodeSummary o, Map<String, List<NodeSummary>> childrenById, Map<String, Detection> devices) {
    Set<String> parts = new TreeSet<>();
    for (NodeSummary child : childrenById.getOrDefault(o.nodeId(), List.of())) {
      if (devices.containsKey(child.nodeId()) && isPartOf(child, o)) {
        parts.add(DeviceIndex.name(child));
      }
    }
    return parts;
  }

  /** HasComponent and its subtypes: the child is a part of the parent, not only grouped by it. */
  static final Set<String> PART_REFERENCES = Set.of("HasComponent", "HasOrderedComponent", "HasAddIn");

  /**
   * Whether the child is a part of this parent. The reference type is known for the reference
   * discovery reached the child by first; a child reached from this parent only by another path
   * does not count.
   */
  private static boolean isPartOf(NodeSummary child, NodeSummary parent) {
    return parent.nodeId().equals(child.parentNodeId()) && PART_REFERENCES.contains(child.referenceType());
  }

  private static String list(Set<String> names) {
    List<String> shown = names.stream().limit(3).toList();
    int more = names.size() - shown.size();
    return String.join(", ", shown) + (more > 0 ? " and " + more + " more" : "");
  }

  /** Rules 0 to 6, strongest first; empty when none matches. */
  Optional<Detection> detect(
      NodeSummary o, Map<String, NodeSummary> byId, Map<String, List<NodeSummary>> childrenById, ObjectKinds kinds) {
    List<NodeSummary> children = childrenById.getOrDefault(o.nodeId(), List.of());
    if (isEnabled(DeviceRule.CONFIGURED)) {
      Optional<BrowsePathPattern> path = paths.stream().filter(p -> p.matches(o.path())).findFirst();
      if (path.isPresent()) {
        return found(DeviceRule.CONFIGURED, "path matches opcua.devices.paths: " + path.get());
      }
      if (kinds.isConfiguredType(o)) {
        return found(DeviceRule.CONFIGURED, "type " + o.typeDefinition() + " is listed in opcua.devices.types");
      }
    }
    if (kinds.isFolder(o) || isContainer(o)) {
      return Optional.empty(); // folders and sub-groups only group: they are devices only when configured
    }
    String type = o.typeDefinitionId();
    if (isEnabled(DeviceRule.DI_TYPE) && type != null
        && (DI_DEVICE_TYPES.contains(type) || kinds.isSubtypeOf(type, DI_COMPONENT_TYPE))) {
      return found(DeviceRule.DI_TYPE, "type " + o.typeDefinition() + " is DI ComponentType or a subtype of it");
    }
    if (isEnabled(DeviceRule.ENTRY_POINT)) {
      for (String parent : o.parentNodeIds()) {
        if (DI_DEVICE_SET.equals(parent)) {
          return found(DeviceRule.ENTRY_POINT, "child of DI DeviceSet");
        }
        if (MACHINERY_MACHINES.equals(parent)) {
          return found(DeviceRule.ENTRY_POINT, "child of Machinery Machines");
        }
        NodeSummary p = byId.get(parent);
        if (p != null && isEntryPointByName(p)) {
          return found(DeviceRule.ENTRY_POINT, "child of " + p.path()
              + " (matched by name: it is not the DI or Machinery entry point)");
        }
      }
    }
    if (isEnabled(DeviceRule.NAMEPLATE_INTERFACE)) {
      for (String iface : o.interfaces()) {
        if (NAMEPLATE_INTERFACES.containsKey(iface)
            || kinds.isSubtypeOf(iface, DI_VENDOR_NAMEPLATE) || kinds.isSubtypeOf(iface, DI_TAG_NAMEPLATE)) {
          return found(DeviceRule.NAMEPLATE_INTERFACE,
              "implements " + NAMEPLATE_INTERFACES.getOrDefault(iface, iface) + " (HasInterface)");
        }
      }
    }
    if (isEnabled(DeviceRule.IDENTIFICATION)) {
      for (NodeSummary child : children) {
        if ("Object".equals(child.nodeClass()) && "Identification".equals(DeviceIndex.name(child))) {
          long properties = childrenById.getOrDefault(child.nodeId(), List.of()).stream()
              .filter(DeviceClassifier::isProperty)
              .count();
          if (properties > 0) {
            return found(DeviceRule.IDENTIFICATION,
                "Identification group with " + properties + (properties == 1 ? " property" : " properties"));
          }
        }
      }
    }
    if (isEnabled(DeviceRule.NAMEPLATE_PROPERTIES)) {
      Set<String> nameplate = new TreeSet<>();
      for (NodeSummary child : children) {
        if (isProperty(child) && NAMEPLATE_NAMES.contains(DeviceIndex.name(child))) {
          nameplate.add(DeviceIndex.name(child));
        }
      }
      if (!nameplate.isEmpty()) {
        return found(DeviceRule.NAMEPLATE_PROPERTIES, "nameplate properties " + String.join(", ", nameplate));
      }
    }
    if (isEnabled(DeviceRule.VENDOR_TYPE) && isVendorType(type)
        && children.stream().anyMatch(c -> "Variable".equals(c.nodeClass()))) {
      return found(DeviceRule.VENDOR_TYPE, "type " + o.typeDefinition() + " from namespace " + namespaceUri(type));
    }
    return Optional.empty();
  }

  /** A Property name of DI's nameplate interfaces, e.g. Manufacturer or SerialNumber. */
  public static boolean isNameplateName(String name) {
    return name != null && NAMEPLATE_NAMES.contains(name);
  }

  /** ParameterSet, MethodSet, SignalSet, Identification: groups of the device above them. */
  boolean isContainer(NodeSummary object) {
    return CONTAINERS.contains(DeviceIndex.name(object));
  }

  /**
   * DI DeviceSet, Machinery Machines, or an Object named so directly below Objects, and DI's other
   * standard Objects: groups, never devices.
   */
  boolean isEntryPoint(NodeSummary object, Map<String, NodeSummary> byId) {
    return DI_DEVICE_SET.equals(object.nodeId()) || MACHINERY_MACHINES.equals(object.nodeId())
        || DI_GROUPS.contains(object.nodeId()) || isEntryPointByName(object);
  }

  private static boolean isEntryPointByName(NodeSummary object) {
    return "Object".equals(object.nodeClass()) && ENTRY_POINT_NAMES.contains(DeviceIndex.name(object))
        && object.parentNodeIds().contains(OBJECTS_FOLDER);
  }

  private static boolean isProperty(NodeSummary node) {
    return "Variable".equals(node.nodeClass()) && DeviceIndex.kind(node) == DeviceIndex.Kind.PROPERTY;
  }

  /** A type outside namespace 0 and outside DI and Machinery, whose types are covered by the rules above. */
  static boolean isVendorType(String type) {
    String uri = namespaceUri(type);
    return uri != null && !uri.equals(DI_NAMESPACE) && !uri.equals(MACHINERY_NAMESPACE);
  }

  /** The namespace URI of an expanded NodeId ({@code nsu=<uri>;i=1}); null for namespace 0. */
  static String namespaceUri(String expandedNodeId) {
    if (expandedNodeId == null) {
      return null;
    }
    Matcher m = NSU.matcher(expandedNodeId);
    return m.lookingAt() ? m.group(1) : null;
  }

  private static Optional<Detection> found(DeviceRule rule, String reason) {
    return Optional.of(new Detection(rule, reason));
  }

  private static String di(int id) {
    return "nsu=" + DI_NAMESPACE + ";i=" + id;
  }

  private static String machinery(int id) {
    return "nsu=" + MACHINERY_NAMESPACE + ";i=" + id;
  }
}
