package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.ConnectionFailureHints;
import com.example.opcuademo.client.connection.NodeIdMapper;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.connection.OpcUaServiceException;
import com.example.opcuademo.client.connection.OpcUaSessionActivatedEvent;
import com.example.opcuademo.client.model.AttributeInfo;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.NodeDetails;
import com.example.opcuademo.client.model.ReferenceInfo;
import com.example.opcuademo.client.subscription.DataValueMapper;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumField;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureField;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Reads what a generic OPC UA client shows about any node, whatever the server models: all
 * attributes its NodeClass defines (OPC UA Part 3), and all its references in both directions.
 * Works for every node of the server, not only discovered ones; called from REST requests, never
 * from Milo threads.
 */
@Service
public class NodeAttributeReader {

  private static final String[] ACCESS_LEVEL_BITS = {
    "CurrentRead", "CurrentWrite", "HistoryRead", "HistoryWrite", "SemanticChange", "StatusWrite", "TimestampWrite"
  };
  private static final String[] ACCESS_LEVEL_EX_BITS = {
    "CurrentRead", "CurrentWrite", "HistoryRead", "HistoryWrite", "SemanticChange", "StatusWrite", "TimestampWrite",
    null, "NonatomicRead", "NonatomicWrite", "WriteFullArrayOnly", "NoSubDataTypes", "NonVolatile", "Constant"
  };
  static final String[] EVENT_NOTIFIER_BITS = {"SubscribeToEvents", null, "HistoryRead", "HistoryWrite"};
  private static final String[] ACCESS_RESTRICTION_BITS = {
    "SigningRequired", "EncryptionRequired", "SessionRequired", "ApplyRestrictionsToBrowse"
  };

  private final OpcUaConnectionManager connection;
  private final OpcUaClientProperties.Discovery config;
  private final TypeTrees typeTrees;
  /** Names of data types, reference types and type definitions, by expanded NodeId. */
  private final Map<String, String> names = new ConcurrentHashMap<>();
  private volatile DataValueMapper.Decoder decoder;
  private volatile OpcUaClient decoderClient;

  public NodeAttributeReader(OpcUaConnectionManager connection, OpcUaClientProperties props, TypeTrees typeTrees) {
    this.connection = connection;
    this.config = props.discovery();
    this.typeTrees = typeTrees;
  }

  /**
   * A new session may belong to a restarted server with another model: names are read again, and
   * structures are decoded with codecs built from the server's current type definitions.
   */
  @EventListener
  public void onSessionActivated(OpcUaSessionActivatedEvent event) {
    names.clear();
    if (!event.isSameSession()) {
      decoder = null;
    }
  }

  /**
   * Reads every attribute of a node in one Read call and keeps those its NodeClass defines.
   * Optional attributes the server does not support (Bad_AttributeIdInvalid) are left out; any other
   * failure, e.g. Bad_NotReadable on Value, is kept with its StatusCode.
   *
   * @throws NodeNotFoundException if the server does not know the node
   */
  public NodeDetails read(String nodeId) {
    OpcUaClient client = connection.requireClient();
    NamespaceTable namespaces = client.getNamespaceTable();
    NodeId id = NodeIdMapper.toNodeId(nodeId, namespaces);
    String key = NodeIdMapper.toExpandedString(id, namespaces);

    List<ReadValueId> ids = new ArrayList<>();
    for (AttributeId attribute : AttributeId.values()) {
      ids.add(new ReadValueId(id, attribute.uid(), null, QualifiedName.NULL_VALUE));
    }
    DataValue[] values;
    try {
      values = client.read(0.0, TimestampsToReturn.Both, ids).getResults();
    } catch (UaException e) {
      throw OpcUaServiceException.of("Read of " + key, e);
    }
    if (values == null || values.length < ids.size()) {
      throw new OpcUaServiceException("Read of " + key + " returned too few results", null, null);
    }
    if (hasCode(values[AttributeId.NodeClass.id() - 1], StatusCodes.Bad_NodeIdUnknown)) {
      throw new NodeNotFoundException(key);
    }

    NodeClass nodeClass = nodeClass(values[AttributeId.NodeClass.id() - 1]);
    Set<AttributeId> defined = attributesOf(nodeClass);
    NodeId dataTypeId = valueOf(values[AttributeId.DataType.id() - 1], NodeId.class);
    String dataTypeName = dataTypeId == null ? null : names(client, List.of(dataTypeId)).get(dataTypeId);

    List<AttributeInfo> attributes = new ArrayList<>();
    DataValueDto value = null;
    for (AttributeId attribute : AttributeId.values()) {
      DataValue dv = values[attribute.id() - 1];
      if (!defined.contains(attribute) || hasCode(dv, StatusCodes.Bad_AttributeIdInvalid)) {
        continue;
      }
      if (attribute == AttributeId.Value) {
        value = DataValueMapper.toDto(key, dataTypeName, dv, decoder(client));
      }
      attributes.add(attribute(client, attribute, dv, dataTypeName));
    }

    QualifiedName browseName = valueOf(values[AttributeId.BrowseName.id() - 1], QualifiedName.class);
    LocalizedText displayName = valueOf(values[AttributeId.DisplayName.id() - 1], LocalizedText.class);
    return new NodeDetails(
        key,
        nodeClass == null ? null : nodeClass.name(),
        browseName == null ? null : browseName.toParseableString(),
        displayName == null ? null : displayName.text(),
        attributes,
        value,
        null,
        false,
        null);
  }

  /**
   * All references of a node: forward and inverse, of every reference type, to targets of every
   * NodeClass. Continuation points are followed, so the list is complete.
   *
   * @throws NodeNotFoundException if the server does not know the node
   */
  public List<ReferenceInfo> references(String nodeId) {
    OpcUaClient client = connection.requireClient();
    NamespaceTable namespaces = client.getNamespaceTable();
    NodeId id = NodeIdMapper.toNodeId(nodeId, namespaces);
    AddressSpaceBrowser.Outcome outcome;
    try {
      outcome = AddressSpaceBrowser.browseAll(
          client, List.of(AddressSpaceBrowser.allReferences(id)), config.maxReferencesPerNode(),
          new AddressSpaceBrowser.Counters()).get(0);
    } catch (UaException e) {
      throw OpcUaServiceException.of("Browse of " + nodeId, e);
    }
    StatusCode status = outcome.status();
    if (status.isBad()) {
      if ((status.value() & 0xFFFF0000L) == StatusCodes.Bad_NodeIdUnknown) {
        throw new NodeNotFoundException(nodeId);
      }
      throw new OpcUaServiceException(
          "Browse of " + nodeId + " failed: " + ConnectionFailureHints.statusName(status), status, null);
    }

    Set<NodeId> types = new LinkedHashSet<>();
    for (ReferenceDescription r : outcome.references()) {
      types.add(r.getReferenceTypeId());
      NodeId typeDefinition = typeDefinition(r, namespaces);
      if (typeDefinition != null) {
        types.add(typeDefinition);
      }
    }
    Map<NodeId, String> typeNames = names(client, types);

    List<ReferenceInfo> result = new ArrayList<>();
    for (ReferenceDescription r : outcome.references()) {
      NodeId typeDefinition = typeDefinition(r, namespaces);
      result.add(new ReferenceInfo(
          typeNames.get(r.getReferenceTypeId()),
          NodeIdMapper.toExpandedString(r.getReferenceTypeId(), namespaces),
          r.getIsForward(),
          r.getNodeId().isLocal()
              ? NodeIdMapper.toExpandedString(r.getNodeId(), namespaces)
              : r.getNodeId().toParseableString(),
          r.getBrowseName() == null ? null : r.getBrowseName().toParseableString(),
          r.getDisplayName() == null ? null : r.getDisplayName().text(),
          r.getNodeClass() == null ? null : r.getNodeClass().name(),
          typeDefinition == null ? null : typeNames.get(typeDefinition)));
    }
    return result;
  }

  /**
   * The Value attribute, read with maxAge 0 (from the device, not a cache), with its DataType's name.
   * A failed read, e.g. Bad_NodeIdUnknown or Bad_NotReadable, is returned as the DataValue's status.
   */
  public DataValueDto readValue(String nodeId) {
    OpcUaClient client = connection.requireClient();
    NamespaceTable namespaces = client.getNamespaceTable();
    NodeId id = NodeIdMapper.toNodeId(nodeId, namespaces);
    String key = NodeIdMapper.toExpandedString(id, namespaces);
    try {
      DataValue[] values = client.read(0.0, TimestampsToReturn.Both, List.of(
          new ReadValueId(id, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE),
          new ReadValueId(id, AttributeId.DataType.uid(), null, QualifiedName.NULL_VALUE))).getResults();
      NodeId dataType = valueOf(values[1], NodeId.class);
      String dataTypeName = dataType == null ? null : names(client, List.of(dataType)).get(dataType);
      return DataValueMapper.toDto(key, dataTypeName, values[0], decoder(client));
    } catch (UaException e) {
      throw OpcUaServiceException.of("Read of " + key, e);
    }
  }

  /**
   * The Value attributes of many nodes, read with maxAge 0 in as few Read calls as the read batch
   * size allows, each with its DataType's name. Keyed by the NodeIds as given; a node that fails,
   * e.g. Bad_NodeIdUnknown, is returned with that StatusCode.
   */
  public Map<String, DataValueDto> readValues(List<String> nodeIds) {
    OpcUaClient client = connection.requireClient();
    NamespaceTable namespaces = client.getNamespaceTable();
    List<String> keys = new ArrayList<>(new LinkedHashSet<>(nodeIds));
    List<NodeId> ids = keys.stream().map(k -> NodeIdMapper.toNodeId(k, namespaces)).toList();
    DataValue[] values = new DataValue[keys.size()];
    NodeId[] dataTypes = new NodeId[keys.size()];
    int perCall = Math.max(1, config.readBatchSize() / 2); // two attributes per node
    for (int from = 0; from < ids.size(); from += perCall) {
      int to = Math.min(ids.size(), from + perCall);
      List<ReadValueId> reads = new ArrayList<>(2 * (to - from));
      for (NodeId id : ids.subList(from, to)) {
        reads.add(new ReadValueId(id, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE));
        reads.add(new ReadValueId(id, AttributeId.DataType.uid(), null, QualifiedName.NULL_VALUE));
      }
      try {
        DataValue[] results = client.read(0.0, TimestampsToReturn.Both, reads).getResults();
        for (int i = from; i < to; i++) {
          int at = 2 * (i - from);
          values[i] = results[at];
          dataTypes[i] = valueOf(results[at + 1], NodeId.class);
        }
      } catch (UaException e) {
        throw OpcUaServiceException.of("Read of " + (to - from) + " values", e);
      }
    }
    Map<NodeId, String> typeNames = names(client, Arrays.stream(dataTypes).filter(Objects::nonNull).toList());
    DataValueMapper.Decoder decoder = decoder(client);
    Map<String, DataValueDto> result = new LinkedHashMap<>();
    for (int i = 0; i < keys.size(); i++) {
      String key = NodeIdMapper.toExpandedString(ids.get(i), namespaces);
      String typeName = dataTypes[i] == null ? null : typeNames.get(dataTypes[i]);
      result.put(keys.get(i), DataValueMapper.toDto(key, typeName, values[i], decoder));
    }
    return result;
  }

  /**
   * AccessLevel and UserAccessLevel of a Variable as flag names, e.g. {@code [CurrentRead,
   * CurrentWrite]}; null when the attribute could not be read.
   */
  public record AccessLevels(List<String> accessLevel, List<String> userAccessLevel) {}

  /**
   * AccessLevel and UserAccessLevel of many Variables in as few Read calls as the read batch size
   * allows. Keyed by the NodeIds as given.
   */
  public Map<String, AccessLevels> readAccessLevels(List<String> nodeIds) {
    OpcUaClient client = connection.requireClient();
    NamespaceTable namespaces = client.getNamespaceTable();
    List<String> keys = new ArrayList<>(new LinkedHashSet<>(nodeIds));
    Map<String, AccessLevels> result = new LinkedHashMap<>();
    int perCall = Math.max(1, config.readBatchSize() / 2);
    for (int from = 0; from < keys.size(); from += perCall) {
      int to = Math.min(keys.size(), from + perCall);
      List<ReadValueId> reads = new ArrayList<>(2 * (to - from));
      for (String key : keys.subList(from, to)) {
        NodeId id = NodeIdMapper.toNodeId(key, namespaces);
        reads.add(new ReadValueId(id, AttributeId.AccessLevel.uid(), null, QualifiedName.NULL_VALUE));
        reads.add(new ReadValueId(id, AttributeId.UserAccessLevel.uid(), null, QualifiedName.NULL_VALUE));
      }
      try {
        DataValue[] results = client.read(0.0, TimestampsToReturn.Neither, reads).getResults();
        for (int i = from; i < to; i++) {
          int at = 2 * (i - from);
          result.put(keys.get(i), new AccessLevels(accessFlags(results[at]), accessFlags(results[at + 1])));
        }
      } catch (UaException e) {
        throw OpcUaServiceException.of("Read of " + (to - from) + " access levels", e);
      }
    }
    return result;
  }

  private static List<String> accessFlags(DataValue dv) {
    UByte mask = valueOf(dv, UByte.class);
    return mask == null ? null : flags(mask.intValue(), ACCESS_LEVEL_BITS);
  }

  // region attributes

  /** The attributes Part 3 defines for a NodeClass (all of them when the NodeClass is unknown). */
  static Set<AttributeId> attributesOf(NodeClass nodeClass) {
    if (nodeClass == null) {
      return Set.of(AttributeId.values());
    }
    return switch (nodeClass) {
      case Object -> AttributeId.OBJECT_ATTRIBUTES;
      case Variable -> AttributeId.VARIABLE_ATTRIBUTES;
      case Method -> AttributeId.METHOD_ATTRIBUTES;
      case ObjectType -> AttributeId.OBJECT_TYPE_ATTRIBUTES;
      case VariableType -> AttributeId.VARIABLE_TYPE_ATTRIBUTES;
      case ReferenceType -> AttributeId.REFERENCE_TYPE_ATTRIBUTES;
      case DataType -> AttributeId.DATA_TYPE_ATTRIBUTES;
      case View -> AttributeId.VIEW_ATTRIBUTES;
      default -> AttributeId.BASE_ATTRIBUTES;
    };
  }

  private AttributeInfo attribute(OpcUaClient client, AttributeId attribute, DataValue dv, String dataTypeName) {
    StatusCode status = dv.statusCode() == null ? StatusCode.GOOD : dv.statusCode();
    if (status.isBad()) {
      return new AttributeInfo(attribute.name(), attribute.id(), typeOf(attribute, dataTypeName), null,
          ConnectionFailureHints.statusName(status), DataValueMapper.statusCodeInfo(status));
    }
    Object raw = dv.value() == null ? null : dv.value().value();
    Object json;
    String text;
    switch (attribute) {
      case NodeId, DataType -> {
        NodeId nodeId = raw instanceof NodeId n ? n : null;
        json = nodeId == null ? null : NodeIdMapper.toExpandedString(nodeId, client.getNamespaceTable());
        text = nodeId == null ? null
            : attribute == AttributeId.DataType
                ? names(client, List.of(nodeId)).get(nodeId) + " (" + nodeId.toParseableString() + ")"
                : nodeId.toParseableString();
      }
      case NodeClass -> {
        NodeClass nc = nodeClass(dv);
        json = nc == null ? raw : nc.name();
        text = nc == null ? String.valueOf(raw) : nc.name() + " (" + nc.getValue() + ")";
      }
      case BrowseName -> {
        json = raw instanceof QualifiedName qn ? qn.toParseableString() : raw;
        text = String.valueOf(json);
      }
      case DisplayName, Description, InverseName -> {
        LocalizedText lt = raw instanceof LocalizedText l ? l : null;
        json = lt == null ? null : lt.text();
        text = lt == null || lt.text() == null ? "" : lt.locale() == null || lt.locale().isEmpty()
            ? lt.text() : lt.text() + " [" + lt.locale() + "]";
      }
      case WriteMask, UserWriteMask -> {
        int mask = raw instanceof Number n ? n.intValue() : 0;
        List<String> flags = WriteMask.fromMask(mask).stream().map(Enum::name).toList();
        json = flags;
        text = flagsText(flags, mask);
      }
      case EventNotifier -> {
        int mask = raw instanceof Number n ? n.intValue() : 0;
        List<String> flags = flags(mask, EVENT_NOTIFIER_BITS);
        json = flags;
        text = flagsText(flags, mask);
      }
      case AccessLevel, UserAccessLevel -> {
        int mask = raw instanceof Number n ? n.intValue() : 0;
        List<String> flags = flags(mask, ACCESS_LEVEL_BITS);
        json = flags;
        text = flagsText(flags, mask);
      }
      case AccessLevelEx -> {
        int mask = raw instanceof Number n ? n.intValue() : 0;
        List<String> flags = flags(mask, ACCESS_LEVEL_EX_BITS);
        json = flags;
        text = flagsText(flags, mask);
      }
      case AccessRestrictions -> {
        int mask = raw instanceof Number n ? n.intValue() : 0;
        List<String> flags = flags(mask, ACCESS_RESTRICTION_BITS);
        json = flags;
        text = flagsText(flags, mask);
      }
      case ValueRank -> {
        json = raw;
        text = raw instanceof Integer rank ? rank + " (" + valueRankName(rank) + ")" : String.valueOf(raw);
      }
      case MinimumSamplingInterval -> {
        json = raw;
        text = raw instanceof Double d && d < 0 ? d + " (indeterminate)" : raw + " ms";
      }
      case DataTypeDefinition -> {
        json = dataTypeDefinition(client, raw);
        text = definitionText(json);
      }
      default -> {
        json = DataValueMapper.toJsonValue(dv.value(), decoder(client));
        text = compact(json);
      }
    }
    return new AttributeInfo(attribute.name(), attribute.id(), typeOf(attribute, dataTypeName), json, text,
        status.isGood() ? null : DataValueMapper.statusCodeInfo(status));
  }

  /** The data type of an attribute (Part 3), or the Variable's own DataType for Value. */
  static String typeOf(AttributeId attribute, String valueDataType) {
    return switch (attribute) {
      case NodeId, DataType -> "NodeId";
      case NodeClass -> "NodeClass";
      case BrowseName -> "QualifiedName";
      case DisplayName, Description, InverseName -> "LocalizedText";
      case WriteMask, UserWriteMask -> "AttributeWriteMask";
      case IsAbstract, Symmetric, ContainsNoLoops, Historizing, Executable, UserExecutable -> "Boolean";
      case EventNotifier -> "EventNotifierType";
      case AccessLevel, UserAccessLevel -> "AccessLevelType";
      case AccessLevelEx -> "AccessLevelExType";
      case AccessRestrictions -> "AccessRestrictionType";
      case ValueRank -> "Int32";
      case ArrayDimensions -> "UInt32[]";
      case MinimumSamplingInterval -> "Duration";
      case DataTypeDefinition -> "DataTypeDefinition";
      case RolePermissions, UserRolePermissions -> "RolePermissionType[]";
      case Value -> valueDataType == null ? "BaseDataType" : valueDataType;
    };
  }

  /** Names of the set bits; {@code names[i]} is the name of bit i (null for reserved bits). */
  static List<String> flags(int mask, String[] names) {
    List<String> flags = new ArrayList<>();
    for (int bit = 0; bit < names.length; bit++) {
      if ((mask & (1 << bit)) != 0 && names[bit] != null) {
        flags.add(names[bit]);
      }
    }
    return flags;
  }

  static String flagsText(List<String> flags, int mask) {
    return (flags.isEmpty() ? "None" : String.join(", ", flags)) + " (" + mask + ")";
  }

  /** Part 3: -3 ScalarOrOneDimension, -2 Any, -1 Scalar, 0 OneOrMoreDimensions, n > 0 dimensions. */
  static String valueRankName(int rank) {
    return switch (rank) {
      case -3 -> "ScalarOrOneDimension";
      case -2 -> "Any";
      case -1 -> "Scalar";
      case 0 -> "OneOrMoreDimensions";
      case 1 -> "OneDimension";
      default -> rank > 1 ? rank + " dimensions" : "invalid";
    };
  }

  /** The fields of a structure or the values of an enumeration, with data type names. */
  private Object dataTypeDefinition(OpcUaClient client, Object raw) {
    Object decoded = raw instanceof ExtensionObject xo ? decoder(client).decode(xo) : raw;
    if (decoded instanceof StructureDefinition sd) {
      StructureField[] fields = sd.getFields() == null ? new StructureField[0] : sd.getFields();
      List<NodeId> fieldTypes = new ArrayList<>();
      for (StructureField f : fields) {
        fieldTypes.add(f.getDataType());
      }
      Map<NodeId, String> typeNames = names(client, fieldTypes);
      List<Map<String, Object>> list = new ArrayList<>();
      for (StructureField f : fields) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", f.getName());
        field.put("dataType", typeNames.get(f.getDataType()));
        field.put("valueRank", f.getValueRank());
        field.put("isOptional", f.getIsOptional());
        field.put("description", f.getDescription() == null ? null : f.getDescription().text());
        list.add(field);
      }
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("kind", sd.getStructureType() == null ? "Structure" : sd.getStructureType().name());
      map.put("fields", list);
      return map;
    }
    if (decoded instanceof EnumDefinition ed) {
      List<Map<String, Object>> list = new ArrayList<>();
      for (EnumField f : ed.getFields() == null ? new EnumField[0] : ed.getFields()) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("value", f.getValue());
        field.put("name", f.getName());
        list.add(field);
      }
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("kind", "Enumeration");
      map.put("fields", list);
      return map;
    }
    return DataValueMapper.toJsonObject(decoded, decoder(client));
  }

  private static String definitionText(Object json) {
    if (json instanceof Map<?, ?> map && map.get("fields") instanceof List<?> fields) {
      List<String> parts = new ArrayList<>();
      for (Object f : fields) {
        if (f instanceof Map<?, ?> field) {
          parts.add(field.containsKey("dataType")
              ? field.get("name") + ": " + field.get("dataType")
              : field.get("value") + " = " + field.get("name"));
        }
      }
      return map.get("kind") + " {" + String.join(", ", parts) + "}";
    }
    return compact(json);
  }

  /** Short one-line text of a JSON value, for the Attributes view. */
  static String compact(Object json) {
    if (json == null) {
      return "null";
    }
    if (json instanceof Collection<?> list) {
      List<String> parts = new ArrayList<>();
      int shown = 0;
      for (Object item : list) {
        if (shown++ == 20) {
          parts.add("... " + list.size() + " values");
          break;
        }
        parts.add(compact(item));
      }
      return "[" + String.join(", ", parts) + "]";
    }
    if (json instanceof Map<?, ?> map) {
      List<String> parts = new ArrayList<>();
      map.forEach((k, v) -> parts.add(k + ": " + compact(v)));
      return "{" + String.join(", ", parts) + "}";
    }
    if (json.getClass().isArray()) {
      List<Object> items = new ArrayList<>();
      for (int i = 0; i < Array.getLength(json); i++) {
        items.add(Array.get(json, i));
      }
      return compact(items);
    }
    return String.valueOf(json);
  }

  // endregion

  // region names

  /**
   * Readable names of data types, reference types and type definitions: from the well-known names,
   * the client's DataTypeTree (if it is read within {@link TypeTrees#WAIT}), a cache, and finally
   * one batched Read of the BrowseNames of the rest.
   * A NodeId whose name cannot be read is named by its parseable form.
   */
  private Map<NodeId, String> names(OpcUaClient client, Collection<NodeId> ids) {
    NamespaceTable namespaces = client.getNamespaceTable();
    Map<NodeId, String> result = new LinkedHashMap<>();
    List<NodeId> unknown = new ArrayList<>();
    DataTypeTree dataTypes = null;
    boolean dataTypesAsked = false;
    for (NodeId id : new LinkedHashSet<>(ids)) {
      if (id == null || id.isNull()) {
        continue;
      }
      String cached = names.get(NodeIdMapper.toExpandedString(id, namespaces));
      if (cached != null) {
        result.put(id, cached);
      } else if (WellKnownNodes.isKnown(id)) {
        result.put(id, WellKnownNodes.name(id));
      } else {
        if (!dataTypesAsked) { // waits at most TypeTrees.WAIT; without the tree the BrowseNames are read below
          dataTypes = typeTrees.dataTypes(client, TypeTrees.WAIT).orElse(null);
          dataTypesAsked = true;
        }
        String fromTree = dataTypeTreeName(dataTypes, id);
        if (fromTree != null) {
          result.put(id, fromTree);
        } else {
          unknown.add(id);
        }
      }
    }
    if (!unknown.isEmpty()) {
      List<ReadValueId> reads = unknown.stream()
          .map(id -> new ReadValueId(id, AttributeId.BrowseName.uid(), null, QualifiedName.NULL_VALUE))
          .toList();
      DataValue[] values = null;
      try {
        values = client.read(0.0, TimestampsToReturn.Neither, reads).getResults();
      } catch (UaException e) {
        // fall through: the NodeIds are shown instead of names
      }
      for (int i = 0; i < unknown.size(); i++) {
        NodeId id = unknown.get(i);
        QualifiedName qn = values != null && i < values.length ? valueOf(values[i], QualifiedName.class) : null;
        String name = qn != null && qn.name() != null ? qn.name() : id.toParseableString();
        if (qn != null) {
          names.put(NodeIdMapper.toExpandedString(id, namespaces), name);
        }
        result.put(id, name);
      }
    }
    return result;
  }

  private static String dataTypeTreeName(DataTypeTree dataTypes, NodeId id) {
    if (dataTypes == null) {
      return null;
    }
    try {
      DataType type = dataTypes.getDataType(id);
      return type != null && type.getBrowseName() != null ? type.getBrowseName().name() : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  // endregion

  private DataValueMapper.Decoder decoder(OpcUaClient client) {
    DataValueMapper.Decoder current = decoder;
    if (current == null || decoderClient != client) {
      current = DataValueMapper.Decoder.forClient(client);
      decoder = current;
      decoderClient = client;
    }
    return current;
  }

  private static NodeId typeDefinition(ReferenceDescription r, NamespaceTable namespaces) {
    if (r.getTypeDefinition() == null || r.getTypeDefinition().isNull()) {
      return null;
    }
    return r.getTypeDefinition().toNodeId(namespaces).filter(NodeId::isNotNull).orElse(null);
  }

  private static NodeClass nodeClass(DataValue dv) {
    Object raw = dv == null || dv.value() == null ? null : dv.value().value();
    if (raw instanceof NodeClass nc) {
      return nc;
    }
    if (raw instanceof Number n) {
      return NodeClass.from(n.intValue());
    }
    return null;
  }

  private static boolean hasCode(DataValue dv, long code) {
    return dv != null && dv.statusCode() != null && (dv.statusCode().value() & 0xFFFF0000L) == code;
  }

  private static <T> T valueOf(DataValue dv, Class<T> type) {
    if (dv != null && (dv.statusCode() == null || dv.statusCode().isGood()) && dv.value() != null
        && type.isInstance(dv.value().value())) {
      return type.cast(dv.value().value());
    }
    return null;
  }
}
