package com.example.opcuademo.client.vdms;

import com.example.opcuademo.client.connection.NodeIdMapper;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.connection.OpcUaServiceException;
import com.example.opcuademo.client.model.StatusCodeInfo;
import com.example.opcuademo.client.subscription.DataValueMapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Writes the Value of an onboarded point, for VDMS's "Write new value". Only a point that is active
 * in a configuration this client serves can be written. The text is converted to the variable's
 * built-in type, taken from its DataType (or, for a subtype such as an enumeration or UtcTime, from
 * the type of its current value). The server's answer, e.g. Good or Bad_NotWritable, is returned as
 * it is; the new value then arrives through the subscription like any other.
 */
@Service
public class VdmsWriter {

  private static final Logger log = LoggerFactory.getLogger(VdmsWriter.class);

  /**
   * Body of {@code POST /api/vdms/write}.
   *
   * @param value the new value: a JSON number or Boolean, or text converted to the variable's type
   */
  public record WriteRequest(String configurationId, String nodeId, JsonNode value) {}

  /**
   * Answer of {@code POST /api/vdms/write}.
   *
   * @param dataType the built-in type the value was written as
   * @param good whether the server accepted it
   */
  public record WriteResult(String nodeId, String dataType, String value, StatusCodeInfo statusCode, boolean good) {}

  private final VdmsLink link;
  private final OpcUaConnectionManager connection;

  public VdmsWriter(VdmsLink link, OpcUaConnectionManager connection) {
    this.link = link;
    this.connection = connection;
  }

  /**
   * @throws VdmsNotLinkedException if the client does not serve the configuration
   * @throws IllegalArgumentException if the point is not active in it, or the value does not fit
   */
  public WriteResult write(WriteRequest request) {
    if (request == null || request.nodeId() == null || request.nodeId().isBlank()) {
      throw new IllegalArgumentException("nodeId is required");
    }
    String nodeId = request.nodeId().trim();
    if (link.linked(request.configurationId()).isEmpty()) {
      throw new VdmsNotLinkedException("Configuration " + request.configurationId() + " is not served by this client");
    }
    if (!link.activeNodeIds(request.configurationId()).contains(nodeId)) {
      throw new IllegalArgumentException("Only an onboarded variable of the configuration can be written: " + nodeId);
    }
    JsonNode value = request.value();
    if (value == null || value.isNull() || value.isMissingNode() || value.isContainerNode()) {
      throw new IllegalArgumentException("value is required: a number, true/false or text");
    }
    String text = value.isTextual() ? value.asText() : value.toString();

    OpcUaClient client = connection.requireClient();
    NodeId id = NodeIdMapper.toNodeId(nodeId, client.getNamespaceTable());
    try {
      DataValue[] read = client.read(0.0, TimestampsToReturn.Neither, List.of(
          new ReadValueId(id, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE),
          new ReadValueId(id, AttributeId.DataType.uid(), null, QualifiedName.NULL_VALUE))).getResults();
      Object current = read[0].value() == null ? null : read[0].value().value();
      NodeId dataType = read[1].value() != null && read[1].value().value() instanceof NodeId n ? n : null;
      OpcUaDataType type = builtinType(dataType, current);
      Object converted = convert(type, text, current);
      StatusCode status = client.writeValues(List.of(id), List.of(DataValue.valueOnly(new Variant(converted))))
          .get(0);
      StatusCodeInfo info = DataValueMapper.statusCodeInfo(status);
      log.info("Wrote {} = {} ({}): {}", nodeId, text, type, info.name());
      return new WriteResult(nodeId, type.name(), text, info, status.isGood());
    } catch (UaException e) {
      throw OpcUaServiceException.of("Write of " + nodeId, e);
    }
  }

  /** The built-in type to write: the DataType when it is built in, else the current value's type. */
  static OpcUaDataType builtinType(NodeId dataType, Object current) {
    if (current != null && current.getClass().isArray()) {
      throw new IllegalArgumentException("Arrays cannot be written here");
    }
    if (dataType != null && OpcUaDataType.isBuiltin(dataType)) {
      OpcUaDataType type = OpcUaDataType.fromNodeId(dataType);
      if (type != null && type != OpcUaDataType.Variant) {
        return type;
      }
    }
    OpcUaDataType type = current == null ? null : OpcUaDataType.fromBackingClass(current.getClass());
    if (type == null) {
      throw new IllegalArgumentException("The variable's type is not known (DataType " + dataType + ", no value to go by)");
    }
    return type;
  }

  /** The text as a value of the built-in type. */
  static Object convert(OpcUaDataType type, String text, Object current) {
    String t = text.trim();
    try {
      return switch (type) {
        case Boolean -> bool(t);
        case SByte -> Byte.parseByte(t);
        case Byte -> Unsigned.ubyte(t);
        case Int16 -> Short.parseShort(t);
        case UInt16 -> Unsigned.ushort(t);
        case Int32 -> Integer.parseInt(t);
        case UInt32 -> Unsigned.uint(t);
        case Int64 -> Long.parseLong(t);
        case UInt64 -> Unsigned.ulong(new BigInteger(t));
        case Float -> finite(java.lang.Float.parseFloat(t), t);
        case Double -> finite(java.lang.Double.parseDouble(t), t);
        case String -> text;
        case DateTime -> new DateTime(Instant.parse(t));
        case LocalizedText -> new LocalizedText(current instanceof LocalizedText l ? l.locale() : null, text);
        default -> throw new IllegalArgumentException("Writing a " + type + " is not supported here");
      };
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("'" + text + "' is not a " + type + range(type));
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("'" + text + "' is not a DateTime: use ISO 8601, e.g. 2026-12-16T10:15:30Z");
    }
  }

  private static Boolean bool(String t) {
    return switch (t.toLowerCase(Locale.ROOT)) {
      case "true", "1" -> Boolean.TRUE;
      case "false", "0" -> Boolean.FALSE;
      default -> throw new IllegalArgumentException("'" + t + "' is not a Boolean: use true or false");
    };
  }

  private static <N extends Number> N finite(N n, String t) {
    if (java.lang.Double.isNaN(n.doubleValue()) || java.lang.Double.isInfinite(n.doubleValue())) {
      throw new NumberFormatException(t);
    }
    return n;
  }

  private static String range(OpcUaDataType type) {
    return switch (type) {
      case SByte -> " (-128 to 127)";
      case Byte -> " (0 to 255)";
      case Int16 -> " (-32768 to 32767)";
      case UInt16 -> " (0 to 65535)";
      case Int32 -> " (a 32-bit integer)";
      case UInt32 -> " (0 to 4294967295)";
      case Int64 -> " (a 64-bit integer)";
      case UInt64 -> " (an unsigned 64-bit integer)";
      default -> ": a number is needed";
    };
  }
}
