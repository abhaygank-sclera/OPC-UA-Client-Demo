package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.ConnectionFailureHints;
import com.example.opcuademo.client.connection.NodeIdMapper;
import com.example.opcuademo.client.model.EngineeringUnitsInfo;
import com.example.opcuademo.client.model.EuRange;
import com.example.opcuademo.client.model.MethodArgument;
import com.example.opcuademo.client.model.NodeSummary;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.ValueKind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectType;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.VariableType;
import org.eclipse.milo.opcua.sdk.core.typetree.VariableTypeTree;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.Argument;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumValueType;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.util.Tree;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One discovery run: a breadth-first crawl of the address space that records every node it reaches
 * (any NodeClass), followed by batched attribute and property reads of its Variables and the
 * detection rules that decide which Variables are monitored. A last read pass adds onboarding
 * attributes of Variables, Objects and Methods, which nothing in discovery depends on. Not
 * thread-safe; create one per run.
 *
 * <p>Breadth-first order makes the first recorded path of every node its shortest path. A visited
 * set of NodeIds guarantees each node is browsed once, so reference cycles terminate and duplicate
 * references (the same node reachable from several parents) only add a path.
 */
final class AddressSpaceCrawler {

  private static final Logger log = LoggerFactory.getLogger(AddressSpaceCrawler.class);

  private static final AttributeId[] VARIABLE_ATTRIBUTES = {
    AttributeId.DisplayName, AttributeId.Description, AttributeId.DataType,
    AttributeId.ValueRank, AttributeId.AccessLevel, AttributeId.UserAccessLevel
  };

  /** Counters of one run. */
  static final class Stats {
    int nodesBrowsed;
    int referencesSeen;
    int duplicateReferences;
    int skippedNodes;
    int excludedNodes;
    int truncatedAtMaxDepth;
    int maxDepthReached;
    final AddressSpaceBrowser.Counters calls = new AddressSpaceBrowser.Counters();
    final List<String> errors = new ArrayList<>();
  }

  /**
   * @param nodes every node reached below the browse roots, of any NodeClass, in breadth-first order
   */
  record Result(List<SensorDefinition> sensors, int variablesSeen, List<NodeSummary> nodes, Stats stats) {}

  private record QueueEntry(NodeId nodeId, String key, String path, int depth, Candidate candidate) {}

  /**
   * A node of any class seen during the crawl; names of its types are resolved after the crawl.
   * {@code parentKeys} collects every parent that references it (the first is {@code parentKey}).
   */
  private record NodeEntry(
      String key, String browseName, String displayName, NodeClass nodeClass, String path, String parentKey,
      Set<String> parentKeys, NodeId referenceType, NodeId typeDefinition) {}

  /** A Variable seen during the crawl. */
  private static final class Candidate {
    final NodeId nodeId;
    final String key;
    final String browseName;
    final NodeId typeDefinition;
    final Set<String> paths = new LinkedHashSet<>();
    final Map<String, NodeId> properties = new LinkedHashMap<>();
    String displayName;
    String description;
    NodeId dataType;
    Integer valueRank;
    UByte accessLevel;
    UByte userAccessLevel;
    EngineeringUnitsInfo engineeringUnits;
    EuRange euRange;
    // onboarding attributes, see readOnboardingAttributes
    List<Long> arrayDimensions;
    Double minimumSamplingInterval;
    Boolean historizing;
    EuRange instrumentRange;
    Map<String, String> stateLabels;
    String definition;

    Candidate(NodeId nodeId, String key, String browseName, NodeId typeDefinition) {
      this.nodeId = nodeId;
      this.key = key;
      this.browseName = browseName;
      this.typeDefinition = typeDefinition;
    }
  }

  /** Onboarding attributes of an Object or a Method, see readOnboardingAttributes. */
  private static final class NodeExtras {
    String description;
    List<String> eventNotifier;
    List<MethodArgument> inputArguments = List.of();
    List<MethodArgument> outputArguments = List.of();
  }

  private static final Set<String> ARGUMENT_PROPERTIES = Set.of("InputArguments", "OutputArguments");

  private final OpcUaClient client;
  private final OpcUaClientProperties.Discovery config;
  private final SensorDetector detector;
  private final NamespaceTable namespaceTable;
  private final List<BrowsePathPattern> excludePaths;
  private final TypeRefs excludeTypes;
  private final ObjectTypeTree objectTypes;
  private final VariableTypeTree variableTypes;
  private final DataTypeTree dataTypes;
  private final boolean collectInterfaces;
  private final Stats stats = new Stats();
  private final Map<String, Candidate> candidates = new LinkedHashMap<>();
  private final Map<String, NodeEntry> nodes = new LinkedHashMap<>();
  /** InputArguments and OutputArguments properties by the key of their parent (a Method). */
  private final Map<String, Map<String, NodeId>> argumentProperties = new HashMap<>();
  private final Map<String, NodeExtras> extras = new HashMap<>();
  private Map<String, List<String>> interfaces = Map.of();

  /**
   * The server's type trees for one run. Each is null while it is not read: Milo reads a tree with
   * one Browse per type and waits without a limit, which takes minutes on a slow server, so a run
   * does not wait for them (see {@link TypeTrees}) and the next run uses them.
   *
   * @param objects without it, exclude-types matches the listed types only, not their subtypes
   * @param variables without it, detection rules match the exact VariableType only, and vendor
   *     type names are not shown
   * @param data without it, value kinds come from the built-in DataTypes and a few standard
   *     subtypes only, and vendor DataType names are not shown
   */
  record Types(ObjectTypeTree objects, VariableTypeTree variables, DataTypeTree data) {

    /** The names of the trees that are missing, for the log. */
    List<String> missing() {
      List<String> missing = new ArrayList<>();
      if (objects == null) {
        missing.add("ObjectTypeTree");
      }
      if (variables == null) {
        missing.add("VariableTypeTree");
      }
      if (data == null) {
        missing.add("DataTypeTree");
      }
      return missing;
    }
  }

  /**
   * @param types the server's type trees that are read; any of them may be missing
   * @param collectInterfaces read the Interfaces (HasInterface) of Objects that own variables, for
   *     the device rule NAMEPLATE_INTERFACE
   */
  AddressSpaceCrawler(OpcUaClient client, OpcUaClientProperties.Discovery config, SensorDetector detector,
      Types types, boolean collectInterfaces) {
    this.client = client;
    this.config = config;
    this.detector = detector;
    this.namespaceTable = client.getNamespaceTable();
    this.excludePaths = BrowsePathPattern.compileAll(config.excludePaths());
    this.objectTypes = types.objects();
    this.variableTypes = types.variables();
    this.dataTypes = types.data();
    this.excludeTypes = TypeRefs.resolve(config.excludeTypes(), namespaceTable, objectTypes);
    this.collectInterfaces = collectInterfaces;
  }

  Result run() throws UaException {
    crawl();
    if (collectInterfaces) {
      interfaces = readInterfaces();
    }
    readVariableAttributes();
    readEngineeringProperties();
    readOnboardingAttributes();
    List<SensorDefinition> sensors = classify();
    return new Result(sensors, candidates.size(), nodeSummaries(), stats);
  }

  // region crawl

  private void crawl() throws UaException {
    Set<String> visited = new HashSet<>();
    Deque<QueueEntry> queue = new ArrayDeque<>();

    for (String root : config.browseRoots()) {
      try {
        NodeId rootId = NodeIdMapper.toNodeId(root, namespaceTable);
        String rootKey = NodeIdMapper.toExpandedString(rootId, namespaceTable);
        if (visited.add(rootKey)) {
          queue.add(new QueueEntry(rootId, rootKey, rootLabel(rootId), 0, null));
        }
      } catch (IllegalArgumentException e) {
        stats.errors.add("Browse root '" + root + "' ignored: " + e.getMessage());
        log.warn("Browse root '{}' ignored: {}", root, e.getMessage());
      }
    }

    while (!queue.isEmpty()) {
      List<QueueEntry> batch = new ArrayList<>();
      while (!queue.isEmpty() && batch.size() < config.browseBatchSize()) {
        batch.add(queue.poll());
      }
      List<BrowseDescription> requests =
          batch.stream().map(e -> AddressSpaceBrowser.hierarchicalChildren(e.nodeId())).toList();
      List<AddressSpaceBrowser.Outcome> outcomes =
          AddressSpaceBrowser.browseAll(client, requests, config.maxReferencesPerNode(), stats.calls);
      stats.nodesBrowsed += batch.size();

      for (int i = 0; i < batch.size(); i++) {
        QueueEntry parent = batch.get(i);
        AddressSpaceBrowser.Outcome outcome = outcomes.get(i);
        if (outcome.status().isBad()) {
          String message = "Browse of " + parent.path() + " failed: " + ConnectionFailureHints.statusName(outcome.status());
          stats.errors.add(message);
          log.warn(message);
        }
        for (ReferenceDescription reference : outcome.references()) {
          follow(parent, reference, visited, queue);
        }
      }
    }
  }

  private void follow(QueueEntry parent, ReferenceDescription reference, Set<String> visited, Deque<QueueEntry> queue) {
    stats.referencesSeen++;
    ExpandedNodeId target = reference.getNodeId();
    Optional<NodeId> resolved = target.isLocal() ? target.toNodeId(namespaceTable) : Optional.empty();
    if (resolved.isEmpty()) {
      stats.skippedNodes++; // reference to another server or unknown namespace
      return;
    }
    NodeId child = resolved.get();
    String name = reference.getBrowseName() == null ? child.toParseableString() : reference.getBrowseName().name();
    String key = NodeIdMapper.toExpandedString(child, namespaceTable);

    // HasProperty children are metadata of their parent (EngineeringUnits, EURange, InputArguments,
    // ...): listed in the inventory, but neither browsed further nor monitored.
    if (NodeIds.HasProperty.equals(reference.getReferenceTypeId())) {
      if (parent.candidate() != null) {
        parent.candidate().properties.put(name, child);
      } else if (ARGUMENT_PROPERTIES.contains(name)) {
        argumentProperties.computeIfAbsent(parent.key(), k -> new HashMap<>()).put(name, child);
      }
      record(key, reference, parent, parent.path() + "/" + name);
      return;
    }
    if (isExcluded(child)) {
      stats.skippedNodes++;
      return;
    }
    int depth = parent.depth() + 1;
    if (depth > config.maxDepth()) {
      stats.truncatedAtMaxDepth++;
      return;
    }

    String path = parent.path() + "/" + name;
    if (isExcludedPath(path)) {
      stats.excludedNodes++; // the node and, unless reachable on another path, its subtree
      log.debug("Excluded by opcua.discovery.exclude-paths: {}", path);
      return;
    }
    NodeId typeDefinition = reference.getTypeDefinition() == null
        ? null
        : reference.getTypeDefinition().toNodeId(namespaceTable).orElse(null);
    // Server infrastructure (Server, Aliases, events and alarms, state machines) by its type.
    if (reference.getNodeClass() == NodeClass.Object && excludeTypes.matches(typeDefinition)) {
      stats.excludedNodes++;
      log.debug("Excluded by opcua.discovery.exclude-types: {} ({})", path, typeDefinition.toParseableString());
      return;
    }
    record(key, reference, parent, path);
    // A property can also be reached by another reference: DI's Identification folder Organizes the
    // nameplate properties (Manufacturer, SerialNumber, ...) of its device. It is still metadata:
    // listed in the inventory, but neither browsed further nor monitored.
    if (isPropertyVariable(reference.getNodeClass(), typeDefinition)) {
      return;
    }
    Candidate candidate = null;
    if (reference.getNodeClass() == NodeClass.Variable) {
      candidate = candidates.computeIfAbsent(key, k -> new Candidate(child, k, name, typeDefinition));
      candidate.paths.add(path);
    }

    if (visited.add(key)) {
      stats.maxDepthReached = Math.max(stats.maxDepthReached, depth);
      queue.add(new QueueEntry(child, key, path, depth, candidate));
    } else {
      stats.duplicateReferences++; // a second parent, or a cycle
      log.debug("Already visited {} (also reachable as {})", key, path);
    }
  }

  /** A Variable of PropertyType: metadata of its parent, whichever reference led to it. */
  static boolean isPropertyVariable(NodeClass nodeClass, NodeId typeDefinition) {
    return nodeClass == NodeClass.Variable && NodeIds.PropertyType.equals(typeDefinition);
  }

  /**
   * Adds a node to the inventory the first time it is reached. The crawl is breadth-first, so the
   * recorded path is the node's shortest one.
   */
  private void record(String key, ReferenceDescription reference, QueueEntry parent, String path) {
    NodeEntry known = nodes.get(key);
    if (known != null) {
      known.parentKeys().add(parent.key()); // another parent: the node is reachable on several paths
      return;
    }
    Set<String> parentKeys = new LinkedHashSet<>();
    parentKeys.add(parent.key());
    NodeId typeDefinition = reference.getTypeDefinition() == null || reference.getTypeDefinition().isNull()
        ? null
        : reference.getTypeDefinition().toNodeId(namespaceTable).orElse(null);
    nodes.put(key, new NodeEntry(
        key,
        reference.getBrowseName() == null ? null : reference.getBrowseName().toParseableString(),
        reference.getDisplayName() == null ? null : reference.getDisplayName().text(),
        reference.getNodeClass(),
        path,
        parent.key(),
        parentKeys,
        reference.getReferenceTypeId(),
        typeDefinition));
  }

  /** The inventory, with readable names of the reference types and type definitions. */
  private List<NodeSummary> nodeSummaries() {
    Set<NodeId> unnamed = new LinkedHashSet<>();
    for (NodeEntry e : nodes.values()) {
      for (NodeId id : new NodeId[] {e.referenceType(), e.typeDefinition()}) {
        if (id != null && id.isNotNull() && !WellKnownNodes.isKnown(id)) {
          unnamed.add(id);
        }
      }
    }
    Map<NodeId, String> names = readBrowseNames(unnamed);
    Function<NodeId, String> name =
        id -> id == null || id.isNull() ? null : names.getOrDefault(id, WellKnownNodes.name(id));
    List<NodeSummary> list = new ArrayList<>(nodes.size());
    for (NodeEntry e : nodes.values()) {
      NodeExtras extra = extras.get(e.key());
      Candidate candidate = candidates.get(e.key());
      list.add(new NodeSummary(
          e.key(),
          e.browseName(),
          e.displayName() == null || e.displayName().isEmpty() ? e.browseName() : e.displayName(),
          e.nodeClass() == null ? null : e.nodeClass().name(),
          e.path(),
          e.parentKey(),
          List.copyOf(e.parentKeys()),
          name.apply(e.referenceType()),
          name.apply(e.typeDefinition()),
          e.typeDefinition() == null || e.typeDefinition().isNull()
              ? null
              : NodeIdMapper.toExpandedString(e.typeDefinition(), namespaceTable),
          interfaces.getOrDefault(e.key(), List.of()),
          extra != null ? extra.description : candidate != null ? candidate.description : null,
          extra == null ? null : extra.eventNotifier,
          extra == null ? List.of() : extra.inputArguments,
          extra == null ? List.of() : extra.outputArguments));
    }
    return list;
  }

  /**
   * The Interfaces of every Object that owns a variable: its own HasInterface references and those
   * of its type and supertypes (an Interface on a type applies to all its instances). Types are
   * browsed once each; standard (namespace 0) types are skipped, as no nameplate Interface is
   * defined on them.
   */
  private Map<String, List<String>> readInterfaces() {
    Set<String> owners = new HashSet<>();
    for (NodeEntry e : nodes.values()) {
      if (e.nodeClass() == NodeClass.Variable) {
        owners.addAll(e.parentKeys());
      }
    }
    Map<String, NodeId> objects = new LinkedHashMap<>();
    Map<String, List<NodeId>> typeChains = new HashMap<>();
    Set<NodeId> types = new LinkedHashSet<>();
    for (NodeEntry e : nodes.values()) {
      if (e.nodeClass() != NodeClass.Object || !owners.contains(e.key()) || NodeIds.FolderType.equals(e.typeDefinition())) {
        continue;
      }
      try {
        objects.put(e.key(), NodeIdMapper.toNodeId(e.key(), namespaceTable));
      } catch (IllegalArgumentException ex) {
        continue;
      }
      List<NodeId> chain = typeChain(e.typeDefinition());
      typeChains.put(e.key(), chain);
      types.addAll(chain);
    }
    if (objects.isEmpty()) {
      return Map.of();
    }
    List<NodeId> sources = new ArrayList<>(objects.values());
    sources.addAll(types);
    Map<NodeId, List<String>> found = new HashMap<>();
    try {
      for (int from = 0; from < sources.size(); from += config.browseBatchSize()) {
        List<NodeId> batch = sources.subList(from, Math.min(sources.size(), from + config.browseBatchSize()));
        List<AddressSpaceBrowser.Outcome> outcomes = AddressSpaceBrowser.browseAll(
            client, batch.stream().map(AddressSpaceBrowser::interfacesOf).toList(),
            config.maxReferencesPerNode(), stats.calls);
        for (int i = 0; i < batch.size(); i++) {
          List<String> targets = outcomes.get(i).references().stream()
              .map(r -> NodeIdMapper.toExpandedString(r.getNodeId(), namespaceTable))
              .toList();
          if (!targets.isEmpty()) {
            found.put(batch.get(i), targets);
          }
        }
      }
    } catch (UaException e) {
      String message = "Interfaces (HasInterface) could not be read, the device rule NAMEPLATE_INTERFACE "
          + "finds nothing this run: " + e.getMessage();
      stats.errors.add(message);
      log.warn(message);
      return Map.of();
    }
    Map<String, List<String>> result = new HashMap<>();
    objects.forEach((key, id) -> {
      Set<String> all = new LinkedHashSet<>(found.getOrDefault(id, List.of()));
      typeChains.getOrDefault(key, List.of()).forEach(t -> all.addAll(found.getOrDefault(t, List.of())));
      if (!all.isEmpty()) {
        result.put(key, List.copyOf(all));
      }
    });
    log.debug("Interfaces read for {} objects and {} types: {} objects implement one", objects.size(), types.size(),
        result.size());
    return result;
  }

  /** The type and its supertypes outside namespace 0 (supertypes only with the ObjectTypeTree). */
  private List<NodeId> typeChain(NodeId type) {
    List<NodeId> chain = new ArrayList<>();
    Set<NodeId> seen = new HashSet<>();
    NodeId current = type;
    while (current != null && current.isNotNull() && current.getNamespaceIndex().intValue() != 0 && seen.add(current)) {
      chain.add(current);
      if (objectTypes == null) {
        break;
      }
      Tree<ObjectType> node = objectTypes.getTreeNode(current);
      current = node == null || node.getParent() == null ? null : node.getParent().getValue().getNodeId();
    }
    return chain;
  }

  /** BrowseNames of type and reference type nodes, in one batched Read; unreadable ones are left out. */
  private Map<NodeId, String> readBrowseNames(Set<NodeId> ids) {
    Map<NodeId, String> names = new HashMap<>();
    if (ids.isEmpty()) {
      return names;
    }
    List<NodeId> list = new ArrayList<>(ids);
    try {
      List<DataValue> values = readAll(list.stream()
          .map(id -> new ReadValueId(id, AttributeId.BrowseName.uid(), null, QualifiedName.NULL_VALUE))
          .toList());
      for (int i = 0; i < list.size(); i++) {
        QualifiedName qn = valueAs(values.get(i), QualifiedName.class);
        if (qn != null && qn.name() != null) {
          names.put(list.get(i), qn.name());
        }
      }
    } catch (UaException e) {
      String message = "Names of " + ids.size() + " types could not be read, NodeIds are shown instead: " + e.getMessage();
      stats.errors.add(message);
      log.warn(message);
    }
    return names;
  }

  private boolean isExcludedPath(String path) {
    for (BrowsePathPattern pattern : excludePaths) {
      if (pattern.matches(path)) {
        return true;
      }
    }
    return false;
  }

  /** Server object, Types and Views are never followed; namespace 0 optionally. */
  private boolean isExcluded(NodeId nodeId) {
    if (nodeId.equals(NodeIds.Server) || nodeId.equals(NodeIds.TypesFolder) || nodeId.equals(NodeIds.ViewsFolder)) {
      return true;
    }
    return config.skipNamespaceZero()
        && nodeId.getNamespaceIndex().intValue() == 0
        && !nodeId.equals(NodeIds.ObjectsFolder);
  }

  private String rootLabel(NodeId rootId) {
    if (rootId.equals(NodeIds.ObjectsFolder)) {
      return "Objects";
    }
    if (rootId.equals(NodeIds.RootFolder)) {
      return "Root";
    }
    try {
      DataValue value =
          client.read(0.0, TimestampsToReturn.Neither,
              List.of(new ReadValueId(rootId, AttributeId.BrowseName.uid(), null, QualifiedName.NULL_VALUE)))
              .getResults()[0];
      if (value.value().value() instanceof QualifiedName qn && qn.name() != null) {
        return qn.name();
      }
    } catch (UaException e) {
      log.debug("Could not read BrowseName of {}: {}", rootId, e.getMessage());
    }
    return NodeIdMapper.toExpandedString(rootId, namespaceTable);
  }

  // endregion

  // region attribute reads

  private void readVariableAttributes() throws UaException {
    List<Candidate> list = new ArrayList<>(candidates.values());
    List<ReadValueId> ids = new ArrayList<>(list.size() * VARIABLE_ATTRIBUTES.length);
    for (Candidate c : list) {
      for (AttributeId attribute : VARIABLE_ATTRIBUTES) {
        ids.add(new ReadValueId(c.nodeId, attribute.uid(), null, QualifiedName.NULL_VALUE));
      }
    }
    List<DataValue> values = readAll(ids);
    for (int i = 0; i < list.size(); i++) {
      Candidate c = list.get(i);
      int base = i * VARIABLE_ATTRIBUTES.length;
      c.displayName = text(values.get(base), c.browseName);
      c.description = text(values.get(base + 1), null);
      c.dataType = valueAs(values.get(base + 2), NodeId.class);
      c.valueRank = valueAs(values.get(base + 3), Integer.class);
      c.accessLevel = valueAs(values.get(base + 4), UByte.class);
      c.userAccessLevel = valueAs(values.get(base + 5), UByte.class);
    }
  }

  private void readEngineeringProperties() throws UaException {
    List<Candidate> owners = new ArrayList<>();
    List<String> names = new ArrayList<>();
    List<ReadValueId> ids = new ArrayList<>();
    for (Candidate c : candidates.values()) {
      for (String property : List.of("EngineeringUnits", "EURange")) {
        NodeId propertyNode = c.properties.get(property);
        if (propertyNode != null) {
          owners.add(c);
          names.add(property);
          ids.add(new ReadValueId(propertyNode, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE));
        }
      }
    }
    List<DataValue> values = readAll(ids);
    for (int i = 0; i < ids.size(); i++) {
      Object value = decode(values.get(i));
      if (value instanceof EUInformation eu) {
        owners.get(i).engineeringUnits =
            new EngineeringUnitsInfo(
                eu.getDisplayName() == null ? null : eu.getDisplayName().text(),
                eu.getDescription() == null ? null : eu.getDescription().text(),
                eu.getUnitId(),
                eu.getNamespaceUri());
      } else if (value instanceof Range range) {
        owners.get(i).euRange = new EuRange(range.getLow(), range.getHigh());
      } else if (value != null) {
        log.debug("Unexpected {} value on {}: {}", names.get(i), owners.get(i).key, value);
      }
    }
  }

  /**
   * Attributes and properties that describe nodes to an application that stores them (onboarding)
   * and that discovery itself does not use: ArrayDimensions, MinimumSamplingInterval, Historizing
   * and the properties InstrumentRange, Definition and the state labels of Variables; Description and EventNotifier of Objects;
   * Description and the InputArguments and OutputArguments properties of Methods. Read after
   * everything discovery needs, in a pass of their own: if it fails, they stay empty for this run
   * and nothing else changes.
   */
  private void readOnboardingAttributes() {
    List<ReadValueId> ids = new ArrayList<>();
    List<Consumer<DataValue>> results = new ArrayList<>();
    for (Candidate c : candidates.values()) {
      read(ids, results, c.nodeId, AttributeId.ArrayDimensions,
          v -> c.arrayDimensions = dimensions(valueAs(v, UInteger[].class)));
      read(ids, results, c.nodeId, AttributeId.MinimumSamplingInterval,
          v -> c.minimumSamplingInterval = valueAs(v, Double.class));
      read(ids, results, c.nodeId, AttributeId.Historizing, v -> c.historizing = valueAs(v, Boolean.class));
      NodeId instrumentRange = c.properties.get("InstrumentRange");
      if (instrumentRange != null) {
        read(ids, results, instrumentRange, AttributeId.Value,
            v -> c.instrumentRange = decode(v) instanceof Range r ? new EuRange(r.getLow(), r.getHigh()) : null);
      }
      readText(ids, results, c, "Definition", text -> c.definition = text);
      readText(ids, results, c, "TrueState", text -> addStateLabels(c, Map.of("true", text)));
      readText(ids, results, c, "FalseState", text -> addStateLabels(c, Map.of("false", text)));
      // EnumValues after EnumStrings: it names the numbers itself, so it wins.
      for (String property : List.of("EnumStrings", "EnumValues")) {
        NodeId states = c.properties.get(property);
        if (states != null) {
          read(ids, results, states, AttributeId.Value, v -> addStateLabels(c, stateLabels(items(v))));
        }
      }
    }
    for (NodeEntry e : nodes.values()) {
      if (e.nodeClass() != NodeClass.Object && e.nodeClass() != NodeClass.Method) {
        continue;
      }
      NodeId id;
      try {
        id = NodeIdMapper.toNodeId(e.key(), namespaceTable);
      } catch (IllegalArgumentException ex) {
        continue;
      }
      NodeExtras extra = extras.computeIfAbsent(e.key(), k -> new NodeExtras());
      read(ids, results, id, AttributeId.Description, v -> extra.description = text(v, null));
      if (e.nodeClass() == NodeClass.Object) {
        read(ids, results, id, AttributeId.EventNotifier, v -> {
          UByte notifier = valueAs(v, UByte.class);
          extra.eventNotifier = notifier == null
              ? null
              : NodeAttributeReader.flags(notifier.intValue(), NodeAttributeReader.EVENT_NOTIFIER_BITS);
        });
      } else {
        Map<String, NodeId> properties = argumentProperties.getOrDefault(e.key(), Map.of());
        NodeId input = properties.get("InputArguments");
        NodeId output = properties.get("OutputArguments");
        if (input != null) {
          read(ids, results, input, AttributeId.Value, v -> extra.inputArguments = arguments(v));
        }
        if (output != null) {
          read(ids, results, output, AttributeId.Value, v -> extra.outputArguments = arguments(v));
        }
      }
    }
    if (ids.isEmpty()) {
      return;
    }
    List<DataValue> values;
    try {
      values = readAll(ids);
    } catch (UaException e) {
      String message = "Onboarding attributes (" + ids.size() + " reads) could not be read and are left empty "
          + "this run: " + e.getMessage();
      stats.errors.add(message);
      log.warn(message);
      return;
    }
    for (int i = 0; i < ids.size(); i++) {
      try {
        results.get(i).accept(values.get(i));
      } catch (RuntimeException e) {
        log.debug("Onboarding attribute {} of {} not kept: {}", ids.get(i).getAttributeId(), ids.get(i).getNodeId(), e.toString());
      }
    }
  }

  private static void read(List<ReadValueId> ids, List<Consumer<DataValue>> results, NodeId node, AttributeId attribute,
      Consumer<DataValue> result) {
    ids.add(new ReadValueId(node, attribute.uid(), null, QualifiedName.NULL_VALUE));
    results.add(result);
  }

  /** Reads a String or LocalizedText property of a Variable, if it has it; a blank one is left out. */
  private void readText(List<ReadValueId> ids, List<Consumer<DataValue>> results, Candidate c, String property,
      Consumer<String> result) {
    NodeId node = c.properties.get(property);
    if (node != null) {
      read(ids, results, node, AttributeId.Value, v -> {
        Object value = decode(v);
        String text = value instanceof LocalizedText localized ? localized.text() : value instanceof String s ? s : null;
        if (text != null && !text.isBlank()) {
          result.accept(text);
        }
      });
    }
  }

  private static void addStateLabels(Candidate c, Map<String, String> labels) {
    if (!labels.isEmpty()) {
      c.stateLabels = c.stateLabels == null ? new LinkedHashMap<>() : c.stateLabels;
      c.stateLabels.putAll(labels);
    }
  }

  /**
   * The labels in an EnumStrings value (LocalizedTexts, the value is the position) or an EnumValues
   * value (EnumValueTypes, each with its own value), by the value as text.
   */
  static Map<String, String> stateLabels(List<?> items) {
    Map<String, String> labels = new LinkedHashMap<>();
    for (int i = 0; i < items.size(); i++) {
      Object item = items.get(i);
      String value = String.valueOf(i);
      LocalizedText text = item instanceof LocalizedText t ? t : null;
      if (item instanceof EnumValueType e) {
        value = String.valueOf(e.getValue());
        text = e.getDisplayName();
      }
      if (text != null && text.text() != null && !text.text().isBlank()) {
        labels.put(value, text.text());
      }
    }
    return labels;
  }

  /** The arguments in the value of an InputArguments or OutputArguments property. */
  private List<MethodArgument> arguments(DataValue value) {
    List<MethodArgument> list = new ArrayList<>();
    for (Object item : items(value)) {
      if (item instanceof Argument argument) {
        list.add(argument(argument, dataTypes, namespaceTable));
      }
    }
    return list;
  }

  /** The elements of an array value (or the one value), ExtensionObjects decoded; null where one cannot be. */
  private List<Object> items(DataValue value) {
    if (value == null || value.statusCode().isBad() || value.value().value() == null) {
      return List.of();
    }
    Object raw = value.value().value();
    List<Object> items = new ArrayList<>();
    for (Object item : raw instanceof Object[] array ? array : new Object[] {raw}) {
      items.add(item instanceof ExtensionObject xo ? decode(xo) : item);
    }
    return items;
  }

  static MethodArgument argument(Argument argument, DataTypeTree dataTypes, NamespaceTable namespaces) {
    NodeId type = argument.getDataType();
    String typeId = null;
    if (type != null && type.isNotNull()) {
      try {
        typeId = NodeIdMapper.toExpandedString(type, namespaces);
      } catch (IllegalArgumentException e) {
        typeId = type.toParseableString();
      }
    }
    return new MethodArgument(
        argument.getName(),
        type == null || type.isNull() ? null : dataTypeName(dataTypes, type),
        typeId,
        argument.getValueRank(),
        dimensions(argument.getArrayDimensions()),
        argument.getDescription() == null ? null : argument.getDescription().text());
  }

  static List<Long> dimensions(UInteger[] dimensions) {
    if (dimensions == null) {
      return null;
    }
    List<Long> list = new ArrayList<>(dimensions.length);
    for (UInteger d : dimensions) {
      list.add(d == null ? null : d.longValue());
    }
    return list;
  }

  private List<DataValue> readAll(List<ReadValueId> ids) throws UaException {
    List<DataValue> values = new ArrayList<>(ids.size());
    for (int from = 0; from < ids.size(); from += config.readBatchSize()) {
      List<ReadValueId> chunk = ids.subList(from, Math.min(ids.size(), from + config.readBatchSize()));
      DataValue[] results = client.read(0.0, TimestampsToReturn.Neither, chunk).getResults();
      for (int i = 0; i < chunk.size(); i++) {
        values.add(results != null && i < results.length ? results[i] : new DataValue(org.eclipse.milo.opcua.stack.core.StatusCodes.Bad_UnexpectedError));
      }
    }
    return values;
  }

  private Object decode(DataValue value) {
    if (value == null || value.statusCode().isBad()) {
      return null;
    }
    Object raw = value.value().value();
    return raw instanceof ExtensionObject xo ? decode(xo) : raw;
  }

  private Object decode(ExtensionObject xo) {
    try {
      return xo.decode(client.getStaticEncodingContext());
    } catch (RuntimeException e) {
      log.debug("Cannot decode ExtensionObject: {}", e.getMessage());
      return null;
    }
  }

  private static String text(DataValue value, String fallback) {
    if (value != null && value.statusCode().isGood() && value.value().value() instanceof LocalizedText lt
        && lt.text() != null && !lt.text().isEmpty()) {
      return lt.text();
    }
    return fallback;
  }

  private static <T> T valueAs(DataValue value, Class<T> type) {
    if (value != null && value.statusCode().isGood() && type.isInstance(value.value().value())) {
      return type.cast(value.value().value());
    }
    return null;
  }

  // endregion

  // region classification

  private List<SensorDefinition> classify() {
    // Without the VariableTypeTree only exact type definitions are recognised (see Types).
    TypeHierarchy hierarchy = TypeHierarchy.equalityOnly();
    Function<NodeId, String> typeName = WellKnownNodes::name;
    if (variableTypes != null) {
      VariableTypeTree tree = variableTypes;
      hierarchy = (type, superType) -> type.equals(superType) || tree.isSubtypeOf(type, superType);
      typeName = id -> {
        VariableType vt = tree.getVariableType(id);
        return vt != null && vt.getBrowseName() != null ? vt.getBrowseName().name() : WellKnownNodes.name(id);
      };
    }

    List<SensorDefinition> sensors = new ArrayList<>();
    for (Candidate c : candidates.values()) {
      ValueKind kind = valueKind(dataTypes, c.dataType, c.valueRank);
      EnumSet<AccessLevel> access = c.accessLevel == null ? EnumSet.noneOf(AccessLevel.class) : AccessLevel.fromValue(c.accessLevel);
      EnumSet<AccessLevel> userAccess = c.userAccessLevel == null ? access : AccessLevel.fromValue(c.userAccessLevel);
      boolean readable = userAccess.contains(AccessLevel.CurrentRead);
      String typeDefinitionName = c.typeDefinition == null ? null : typeName.apply(c.typeDefinition);

      VariableCandidate candidate =
          new VariableCandidate(c.key, c.browseName, c.typeDefinition, typeDefinitionName, kind, readable, c.properties.keySet());
      Optional<SensorDetector.Detection> detection = detector.detect(candidate, hierarchy);
      if (detection.isEmpty()) {
        log.debug("Not a sensor: {} ({}, type {}, {})", c.paths.iterator().next(), c.key, typeDefinitionName, kind);
        continue;
      }
      SensorDefinition sensor =
          new SensorDefinition(
              c.key,
              c.browseName,
              c.displayName,
              List.copyOf(c.paths),
              dataTypeName(dataTypes, c.dataType),
              c.dataType == null ? null : NodeIdMapper.toExpandedString(c.dataType, namespaceTable),
              kind,
              typeDefinitionName,
              c.typeDefinition == null ? null : NodeIdMapper.toExpandedString(c.typeDefinition, namespaceTable),
              c.engineeringUnits,
              c.euRange,
              access.stream().map(Enum::name).toList(),
              c.description,
              detection.get().rule(),
              detection.get().reason(),
              c.valueRank,
              c.arrayDimensions,
              c.userAccessLevel == null
                  ? null
                  : AccessLevel.fromValue(c.userAccessLevel).stream().map(Enum::name).toList(),
              c.minimumSamplingInterval,
              c.historizing,
              c.instrumentRange,
              c.stateLabels,
              c.definition);
      log.debug("Sensor: {} {} -> {}", sensor.paths(), sensor.nodeId(), sensor.detectionReason());
      sensors.add(sensor);
    }
    sensors.sort(Comparator.comparing((SensorDefinition s) -> s.paths().isEmpty() ? "" : s.paths().get(0)));
    return sensors;
  }

  /** Standard DataTypes that are subtypes of a built-in type, for when the DataTypeTree is not read. */
  private static final Map<NodeId, OpcUaDataType> STANDARD_SUBTYPES = Map.of(
      NodeIds.Duration, OpcUaDataType.Double,
      NodeIds.UtcTime, OpcUaDataType.DateTime,
      NodeIds.IntegerId, OpcUaDataType.UInt32,
      NodeIds.Counter, OpcUaDataType.UInt32,
      NodeIds.LocaleId, OpcUaDataType.String,
      NodeIds.NumericRange, OpcUaDataType.String);

  /**
   * The built-in type of a DataType without the server's DataTypeTree: the built-in types
   * themselves and a few standard subtypes; null for any other type.
   */
  static OpcUaDataType builtinWithoutTree(NodeId dataType) {
    OpcUaDataType builtin = dataType.getNamespaceIndex().intValue() == 0 ? OpcUaDataType.fromNodeId(dataType) : null;
    return builtin != null ? builtin : STANDARD_SUBTYPES.get(dataType);
  }

  static ValueKind valueKind(DataTypeTree dataTypes, NodeId dataType, Integer valueRank) {
    if (dataType == null || (valueRank != null && valueRank >= 0)) {
      return ValueKind.OTHER; // unknown or array
    }
    OpcUaDataType builtin;
    try {
      builtin = dataTypes != null ? dataTypes.getBuiltinType(dataType) : builtinWithoutTree(dataType);
    } catch (RuntimeException e) {
      return ValueKind.OTHER;
    }
    if (builtin == null) {
      return ValueKind.OTHER;
    }
    return switch (builtin) {
      case Boolean -> ValueKind.BOOLEAN;
      case SByte, Byte, Int16, UInt16, Int32, UInt32, Int64, UInt64, Float, Double -> ValueKind.NUMERIC;
      case String, LocalizedText -> ValueKind.STRING;
      default -> ValueKind.OTHER;
    };
  }

  static String dataTypeName(DataTypeTree dataTypes, NodeId dataType) {
    if (dataType == null) {
      return null;
    }
    if (dataTypes != null) {
      DataType type = dataTypes.getDataType(dataType);
      if (type != null && type.getBrowseName() != null) {
        return type.getBrowseName().name();
      }
    }
    // Without the tree: the name of a standard type, so it does not change once the tree is read.
    String standard = WellKnownNodes.name(dataType);
    if (standard != null && !standard.equals(dataType.toParseableString())) {
      return standard;
    }
    OpcUaDataType builtin = builtinWithoutTree(dataType);
    return builtin != null && builtin.getNodeId().equals(dataType) ? builtin.name() : dataType.toParseableString();
  }

  // endregion
}
