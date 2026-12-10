package com.example.opcuademo.client.subscription;

import com.example.opcuademo.client.connection.ConnectionFailureHints;
import com.example.opcuademo.client.model.DataValueDto;
import com.example.opcuademo.client.model.Quality;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.model.StatusCodeInfo;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.types.DynamicEnumType;
import org.eclipse.milo.opcua.sdk.core.types.DynamicStructType;
import org.eclipse.milo.opcua.sdk.core.types.DynamicType;
import org.eclipse.milo.opcua.sdk.core.types.DynamicUnionType;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;

/** Maps OPC UA DataValues to the JSON friendly model. Stateless and thread-safe. */
public final class DataValueMapper {

  /**
   * Decodes the body of an ExtensionObject (a structured value) into a Java object, or returns
   * null when its type is unknown.
   */
  @FunctionalInterface
  public interface Decoder {

    Object decode(ExtensionObject xo);

    /** Decodes with one EncodingContext only, e.g. the client's static one (namespace 0 types). */
    static Decoder of(EncodingContext context) {
      return context == null ? xo -> null : xo -> xo.decode(context);
    }

    /**
     * Decodes namespace 0 structures with the static codecs and server-specific ones with Milo's
     * dynamic codecs, built from the DataTypeDefinitions the server exposes.
     *
     * <p>Milo builds the dynamic codecs on first use, from the whole DataTypeTree, and blocks every
     * caller until it is done: minutes on a slow server, which would stall the data thread and web
     * requests. So they are built on a background thread and never waited for; until they are
     * ready (or when the server does not offer them) such a structure is returned undecoded, and a
     * later value is decoded. A failed build is retried at most once a minute. Keep one decoder per
     * client.
     */
    static Decoder forClient(OpcUaClient client) {
      DynamicCodecs dynamic = new DynamicCodecs(client);
      return xo -> {
        try {
          return xo.decode(client.getStaticEncodingContext());
        } catch (RuntimeException staticFailed) {
          EncodingContext context = dynamic.ifReady();
          if (context == null) {
            return null;
          }
          try {
            return xo.decode(context);
          } catch (RuntimeException unknownType) {
            return null; // not a type the server describes either
          }
        }
      };
    }
  }

  /** Milo's dynamic EncodingContext of one client, built in the background. */
  static final class DynamicCodecs {

    private static final long RETRY_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final OpcUaClient client;
    private CompletableFuture<EncodingContext> build; // guarded by this
    private long startedAt;                           // guarded by this

    DynamicCodecs(OpcUaClient client) {
      this.client = client;
    }

    /** The context if it is built; otherwise null, and it is being built (again, after a minute). */
    EncodingContext ifReady() {
      CompletableFuture<EncodingContext> current = startIfNeeded();
      return current.isDone() && !current.isCompletedExceptionally() ? current.join() : null;
    }

    private synchronized CompletableFuture<EncodingContext> startIfNeeded() {
      long now = System.nanoTime();
      if (build == null || (build.isCompletedExceptionally() && now - startedAt >= RETRY_NANOS)) {
        CompletableFuture<EncodingContext> next = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
          try {
            next.complete(client.getDynamicEncodingContext());
          } catch (UaException | RuntimeException e) {
            next.completeExceptionally(e);
          }
        }, "opcua-dynamic-codecs");
        thread.setDaemon(true);
        thread.start();
        build = next;
        startedAt = now;
      }
      return build;
    }
  }

  /** Structure members that describe the encoding, not the value. */
  private static final Set<String> ENCODING_GETTERS =
      Set.of("getTypeId", "getBinaryEncodingId", "getXmlEncodingId", "getJsonEncodingId");

  private DataValueMapper() {}

  /**
   * Quality of a StatusCode. The two most significant bits of every OPC UA StatusCode give its
   * severity: 00 Good, 01 Uncertain, 10/11 Bad.
   */
  public static Quality quality(StatusCode statusCode) {
    if (statusCode == null) {
      return Quality.GOOD; // an omitted StatusCode means Good
    }
    if (statusCode.isGood()) {
      return Quality.GOOD;
    }
    if (statusCode.isUncertain()) {
      return Quality.UNCERTAIN;
    }
    return Quality.BAD;
  }

  /** Symbolic name (e.g. {@code Bad_CommunicationError}) and hex value ({@code 0x80050000}). */
  public static StatusCodeInfo statusCodeInfo(StatusCode statusCode) {
    StatusCode sc = statusCode == null ? StatusCode.GOOD : statusCode;
    return new StatusCodeInfo(ConnectionFailureHints.statusName(sc), "0x%08X".formatted(sc.value()));
  }

  public static Instant instant(DateTime time) {
    if (time == null || time.isNull() || time.getUtcTime() <= 0) {
      return null;
    }
    return time.getJavaInstant();
  }

  /** A notification of a monitored sensor. */
  public static SensorReading toReading(SensorDefinition sensor, DataValue value, Instant receivedAt, Decoder decoder) {
    return new SensorReading(
        sensor.nodeId(),
        sensor.displayName(),
        toJsonValue(value.value(), decoder),
        sensor.dataType(),
        statusCodeInfo(value.statusCode()),
        quality(value.statusCode()),
        instant(value.sourceTime()),
        instant(value.serverTime()),
        receivedAt,
        sensor.unit());
  }

  /** Result of an explicit Read. */
  public static DataValueDto toDto(String nodeId, String dataType, DataValue value, Decoder decoder) {
    return new DataValueDto(
        nodeId,
        toJsonValue(value.value(), decoder),
        dataType,
        statusCodeInfo(value.statusCode()),
        quality(value.statusCode()),
        instant(value.sourceTime()),
        instant(value.serverTime()));
  }

  /**
   * Converts a Variant to a value Jackson serializes naturally: numbers, booleans, strings, lists
   * for arrays and matrices, and objects for structures. A structure becomes {@code {"@type": name,
   * field: value, ...}}; one that cannot be decoded keeps its encoding id and raw body ({@code
   * "@encodingId"}, {@code "@body"}), so it can still be identified and decoded later.
   */
  public static Object toJsonValue(Variant variant, Decoder decoder) {
    return variant == null ? null : convert(variant.value(), decoder);
  }

  /** Like {@link #toJsonValue}, for a value that is not wrapped in a Variant. */
  public static Object toJsonObject(Object value, Decoder decoder) {
    return convert(value, decoder);
  }

  static Object convert(Object value, Decoder context) {
    if (value == null) {
      return null;
    }
    if (value instanceof Boolean || value instanceof String) {
      return value;
    }
    if (value instanceof Number number) {
      return convertNumber(number);
    }
    if (value instanceof DateTime dt) {
      return instant(dt);
    }
    if (value instanceof LocalizedText lt) {
      return lt.text();
    }
    if (value instanceof QualifiedName qn) {
      return qn.toParseableString();
    }
    if (value instanceof NodeId id) {
      return id.toParseableString();
    }
    if (value instanceof ExpandedNodeId id) {
      return id.toParseableString();
    }
    if (value instanceof StatusCode sc) {
      return ConnectionFailureHints.statusName(sc);
    }
    if (value instanceof ByteString bs) {
      return bs.isNull() ? null : Base64.getEncoder().encodeToString(bs.bytesOrEmpty());
    }
    if (value instanceof UUID uuid) {
      return uuid.toString();
    }
    if (value instanceof XmlElement xml) {
      return xml.getFragment();
    }
    if (value instanceof ExtensionObject xo) {
      Object decoded = null;
      if (context != null && !xo.isNull()) {
        try {
          decoded = context.decode(xo);
        } catch (RuntimeException e) {
          decoded = null;
        }
      }
      return decoded == null ? undecoded(xo) : convert(decoded, context);
    }
    if (value instanceof DynamicStructType struct) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("@type", name(struct.getDataType()));
      struct.getMembers().forEach((field, member) -> map.put(field, convert(member, context)));
      return map;
    }
    if (value instanceof DynamicUnionType union) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("@type", name(union.getDataType()));
      union.getValue().ifPresent(v -> map.put(v.fieldName(), convert(v.fieldValue(), context)));
      return map;
    }
    if (value instanceof DynamicEnumType e) {
      return e.getName();
    }
    if (value instanceof UaStructuredType struct && !(value instanceof DynamicType)) {
      return structFields(struct, context);
    }
    if (value instanceof Matrix matrix) {
      return matrix.isNull() ? null : convert(matrix.nestedArrayValue(), context);
    }
    if (value.getClass().isArray()) {
      int length = Array.getLength(value);
      List<Object> list = new ArrayList<>(length);
      for (int i = 0; i < length; i++) {
        list.add(convert(Array.get(value, i), context));
      }
      return list;
    }
    if (value instanceof Enum<?> e) {
      return e.name();
    }
    return String.valueOf(value);
  }

  /** An ExtensionObject whose type this client cannot decode: its encoding id and raw body. */
  private static Map<String, Object> undecoded(ExtensionObject xo) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("@encodingId", xo.getEncodingOrTypeId() == null ? null : xo.getEncodingOrTypeId().toParseableString());
    Object body = xo.getBody();
    if (body instanceof ByteString bs) {
      map.put("@encoding", "binary");
      map.put("@body", bs.isNull() ? null : Base64.getEncoder().encodeToString(bs.bytesOrEmpty()));
    } else if (body instanceof XmlElement xml) {
      map.put("@encoding", "xml");
      map.put("@body", xml.getFragment());
    } else {
      map.put("@encoding", "json");
      map.put("@body", body == null ? null : String.valueOf(body));
    }
    return map;
  }

  /**
   * The fields of a structure with a generated Java class (namespace 0 types such as
   * ServerStatusDataType or EUInformation): every instance field with a matching getter, in
   * declaration order, named as in the OPC UA specification ({@code startTime} becomes {@code
   * StartTime}).
   */
  private static Map<String, Object> structFields(UaStructuredType struct, Decoder context) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("@type", struct.getClass().getSimpleName());
    for (Field field : struct.getClass().getDeclaredFields()) {
      if (Modifier.isStatic(field.getModifiers())) {
        continue;
      }
      String name = field.getName();
      String property = Character.toUpperCase(name.charAt(0)) + name.substring(1);
      String getter = "get" + property;
      if (ENCODING_GETTERS.contains(getter)) {
        continue;
      }
      try {
        Method method = struct.getClass().getMethod(getter);
        map.put(property, convert(method.invoke(struct), context));
      } catch (ReflectiveOperationException | RuntimeException e) {
        // not a value field (no public getter)
      }
    }
    return map;
  }

  private static String name(org.eclipse.milo.opcua.sdk.core.typetree.DataType dataType) {
    if (dataType == null) {
      return null;
    }
    return dataType.getBrowseName() != null ? dataType.getBrowseName().name() : dataType.getNodeId().toParseableString();
  }

  private static Object convertNumber(Number number) {
    if (number instanceof UByte || number instanceof UShort || number instanceof UInteger) {
      return number.longValue();
    }
    if (number instanceof ULong ul) {
      return new java.math.BigInteger(ul.toString());
    }
    return number;
  }
}
