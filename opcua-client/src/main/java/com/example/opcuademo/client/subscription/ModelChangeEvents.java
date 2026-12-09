package com.example.opcuademo.client.subscription;

import com.example.opcuademo.client.connection.NodeIdMapper;
import com.example.opcuademo.client.discovery.AddressSpaceChangedEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.FilterOperator;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElement;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.LiteralOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.ModelChangeStructureDataType;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Model change events (OPC UA Part 3, "ModelChangeEvents"): a server that supports them fires a
 * BaseModelChangeEventType, or its subtype GeneralModelChangeEventType with the list of changed
 * nodes, from the Server object whenever nodes or references are added or deleted. An event
 * MonitoredItem on the Server object with this filter receives exactly those events.
 */
final class ModelChangeEvents {

  private static final Logger log = LoggerFactory.getLogger(ModelChangeEvents.class);

  /** Fields selected from each event, in this order. */
  private static final int EVENT_TYPE = 0;
  private static final int TIME = 1;
  private static final int CHANGES = 2;

  /** ModelChangeStructureVerbMask bits. */
  private static final Map<Integer, String> VERBS = Map.of(
      1, "NodeAdded", 2, "NodeDeleted", 4, "ReferenceAdded", 8, "ReferenceDeleted", 16, "DataTypeChanged");

  private ModelChangeEvents() {}

  /** Selects EventType, Time and Changes; the where clause keeps only (subtypes of) BaseModelChangeEventType. */
  static EventFilter filter() {
    SimpleAttributeOperand[] select = {
      field(NodeIds.BaseEventType, "EventType"),
      field(NodeIds.BaseEventType, "Time"),
      field(NodeIds.GeneralModelChangeEventType, "Changes")
    };
    ExtensionObject ofType =
        ExtensionObject.encode(DefaultEncodingContext.INSTANCE, new LiteralOperand(new Variant(NodeIds.BaseModelChangeEventType)));
    ContentFilter where =
        new ContentFilter(new ContentFilterElement[] {new ContentFilterElement(FilterOperator.OfType, new ExtensionObject[] {ofType})});
    return new EventFilter(select, where);
  }

  private static SimpleAttributeOperand field(NodeId eventType, String name) {
    return new SimpleAttributeOperand(eventType, new QualifiedName[] {new QualifiedName(0, name)}, AttributeId.Value.uid(), null);
  }

  /** Decodes the selected fields of one event. Fields the server did not fill are null. */
  static AddressSpaceChangedEvent toEvent(Object source, Variant[] fields, OpcUaClient client) {
    String type = "BaseModelChangeEventType";
    if (fields.length > EVENT_TYPE && fields[EVENT_TYPE].value() instanceof NodeId id) {
      type = id.equals(NodeIds.GeneralModelChangeEventType) ? "GeneralModelChangeEventType"
          : id.equals(NodeIds.BaseModelChangeEventType) ? "BaseModelChangeEventType"
          : NodeIdMapper.toExpandedString(id, client.getNamespaceTable());
    }
    Instant time = null;
    if (fields.length > TIME && fields[TIME].value() instanceof DateTime dt && dt.isValid()) {
      time = dt.getJavaInstant();
    }
    List<String> changes = new ArrayList<>();
    if (fields.length > CHANGES && fields[CHANGES].value() instanceof ExtensionObject[] encoded) {
      for (ExtensionObject xo : encoded) {
        try {
          if (xo.decode(client.getStaticEncodingContext()) instanceof ModelChangeStructureDataType change) {
            changes.add(verbs(change.getVerb() == null ? 0 : change.getVerb().intValue()) + " "
                + NodeIdMapper.toExpandedString(change.getAffected(), client.getNamespaceTable()));
          }
        } catch (RuntimeException e) {
          log.debug("Cannot decode a model change entry: {}", e.getMessage());
        }
      }
    }
    return new AddressSpaceChangedEvent(source, type, time, changes);
  }

  private static String verbs(int mask) {
    List<String> names = new ArrayList<>();
    VERBS.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .filter(e -> (mask & e.getKey()) != 0)
        .forEach(e -> names.add(e.getValue()));
    return names.isEmpty() ? "Changed" : String.join("+", names);
  }
}
