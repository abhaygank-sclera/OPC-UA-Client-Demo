package com.example.opcuademo.server;

import java.util.List;
import java.util.Set;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional ({@code demo.di-devices: true}): a few devices modelled the way the OPC UA Devices
 * companion specification (DI, OPC 10000-100) does it, so a client's standards-based device
 * detection can be tried against a server. The standard nodes keep their official DI numbers:
 *
 * <pre>
 * Objects
 * ├── DeviceSet (DI i=5001)             BaseObjectType, the DI entry point
 * │   ├── DemoPump                      DemoPumpType, a subtype of DI DeviceType (i=1002)
 * │   │   ├── Manufacturer              Property (nameplate)
 * │   │   └── ParameterSet
 * │   │       └── Speed                 Double
 * │   └── DemoValve                     BaseObjectType: a device only because DeviceSet holds it
 * │       └── Position                  Double
 * └── Utilities                         FolderType
 *     └── Meter7                        BaseObjectType, HasInterface DI IVendorNameplateType (i=15035)
 *         └── Energy                    Double
 * </pre>
 *
 * Types: ComponentType (i=15063) below BaseObjectType, DeviceType (i=1002) below ComponentType,
 * IVendorNameplateType (i=15035) below BaseInterfaceType. To keep the demo server to one extra
 * namespace, DemoPumpType and the instances are in the DI namespace too; a real server keeps them in
 * its own. The namespace is registered after the sensor namespace, so the sensor NodeIds keep their
 * index.
 */
public class DiNamespace extends ManagedNamespaceWithLifecycle {

  public static final String NAMESPACE_URI = "http://opcfoundation.org/UA/DI/";

  private static final Logger log = LoggerFactory.getLogger(DiNamespace.class);

  private final SubscriptionModel subscriptionModel;

  DiNamespace(OpcUaServer server) {
    super(server, NAMESPACE_URI);
    subscriptionModel = new SubscriptionModel(server, this);
    getLifecycleManager().addLifecycle(subscriptionModel);
    getLifecycleManager().addStartupTask(this::createAddressSpace);
  }

  private void createAddressSpace() {
    UaObjectTypeNode componentType = addType(15063, "ComponentType", true, NodeIds.BaseObjectType);
    UaObjectTypeNode deviceType = addType(1002, "DeviceType", true, componentType.getNodeId());
    UaObjectTypeNode vendorNameplate = addType(15035, "IVendorNameplateType", true, NodeIds.BaseInterfaceType);
    UaObjectTypeNode pumpType = addType("DemoPumpType", false, deviceType.getNodeId());

    UaObjectNode deviceSet = addObject(newNodeId(5001), "DeviceSet", NodeIds.BaseObjectType);
    deviceSet.addReference(
        new Reference(deviceSet.getNodeId(), NodeIds.Organizes, NodeIds.ObjectsFolder.expanded(), false));

    UaObjectNode pump = addObject(newNodeId("DeviceSet/DemoPump"), "DemoPump", pumpType.getNodeId());
    link(deviceSet, NodeIds.HasComponent, pump);
    UaVariableNode manufacturer =
        addVariable("DeviceSet/DemoPump/Manufacturer", "Manufacturer", NodeIds.LocalizedText,
            LocalizedText.english("Demo Pumps Inc."), NodeIds.PropertyType);
    link(pump, NodeIds.HasProperty, manufacturer);
    UaObjectNode parameterSet = addObject(newNodeId("DeviceSet/DemoPump/ParameterSet"), "ParameterSet", NodeIds.BaseObjectType);
    link(pump, NodeIds.HasComponent, parameterSet);
    link(parameterSet, NodeIds.HasComponent,
        addVariable("DeviceSet/DemoPump/ParameterSet/Speed", "Speed", NodeIds.Double, 1450.0, NodeIds.BaseDataVariableType));

    UaObjectNode valve = addObject(newNodeId("DeviceSet/DemoValve"), "DemoValve", NodeIds.BaseObjectType);
    link(deviceSet, NodeIds.HasComponent, valve);
    link(valve, NodeIds.HasComponent,
        addVariable("DeviceSet/DemoValve/Position", "Position", NodeIds.Double, 42.0, NodeIds.BaseDataVariableType));

    UaFolderNode utilities =
        new UaFolderNode(getNodeContext(), newNodeId("Utilities"), newQualifiedName("Utilities"),
            LocalizedText.english("Utilities"));
    getNodeManager().addNode(utilities);
    utilities.addReference(
        new Reference(utilities.getNodeId(), NodeIds.Organizes, NodeIds.ObjectsFolder.expanded(), false));
    UaObjectNode meter = addObject(newNodeId("Utilities/Meter7"), "Meter7", NodeIds.BaseObjectType);
    link(utilities, NodeIds.Organizes, meter);
    meter.addReference(
        new Reference(meter.getNodeId(), NodeIds.HasInterface, vendorNameplate.getNodeId().expanded(), true));
    link(meter, NodeIds.HasComponent,
        addVariable("Utilities/Meter7/Energy", "Energy", NodeIds.Double, 1234.5, NodeIds.BaseDataVariableType));

    log.info("DI namespace '{}' created: DeviceSet with DemoPump (DemoPumpType) and DemoValve, Utilities/Meter7 "
        + "with a nameplate interface", NAMESPACE_URI);
  }

  private UaObjectTypeNode addType(long id, String name, boolean isAbstract, NodeId superType) {
    return addType(newNodeId(id), name, isAbstract, superType);
  }

  private UaObjectTypeNode addType(String id, boolean isAbstract, NodeId superType) {
    return addType(newNodeId(id), id, isAbstract, superType);
  }

  private UaObjectTypeNode addType(NodeId nodeId, String name, boolean isAbstract, NodeId superType) {
    UaObjectTypeNode type = new UaObjectTypeNode.UaObjectTypeNodeBuilder(getNodeContext())
        .setNodeId(nodeId)
        .setBrowseName(newQualifiedName(name))
        .setDisplayName(LocalizedText.english(name))
        .setIsAbstract(isAbstract)
        .build();
    getNodeManager().addNode(type);
    // Inverse HasSubtype: the supertype (in namespace 0) lists it when browsed, as type trees need.
    type.addReference(new Reference(type.getNodeId(), NodeIds.HasSubtype, superType.expanded(), false));
    return type;
  }

  private UaObjectNode addObject(NodeId nodeId, String name, NodeId typeDefinition) {
    UaObjectNode node = new UaObjectNode.UaObjectNodeBuilder(getNodeContext())
        .setNodeId(nodeId)
        .setBrowseName(newQualifiedName(name))
        .setDisplayName(LocalizedText.english(name))
        .setTypeDefinition(typeDefinition)
        .build();
    getNodeManager().addNode(node);
    return node;
  }

  private UaVariableNode addVariable(String id, String name, NodeId dataType, Object value, NodeId typeDefinition) {
    Set<AccessLevel> readOnly = AccessLevel.READ_ONLY;
    UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(getNodeContext())
        .setNodeId(newNodeId(id))
        .setBrowseName(newQualifiedName(name))
        .setDisplayName(LocalizedText.english(name))
        .setDataType(dataType)
        .setValueRank(ValueRanks.Scalar)
        .setAccessLevel(readOnly)
        .setUserAccessLevel(readOnly)
        .setTypeDefinition(typeDefinition)
        .build();
    node.setValue(new DataValue(new Variant(value)));
    getNodeManager().addNode(node);
    return node;
  }

  private static void link(UaNode parent, NodeId referenceType, UaNode child) {
    parent.addReference(new Reference(parent.getNodeId(), referenceType, child.getNodeId().expanded(), true));
  }

  @Override
  public void onDataItemsCreated(List<DataItem> dataItems) {
    subscriptionModel.onDataItemsCreated(dataItems);
  }

  @Override
  public void onDataItemsModified(List<DataItem> dataItems) {
    subscriptionModel.onDataItemsModified(dataItems);
  }

  @Override
  public void onDataItemsDeleted(List<DataItem> dataItems) {
    subscriptionModel.onDataItemsDeleted(dataItems);
  }

  @Override
  public void onMonitoringModeChanged(List<MonitoredItem> monitoredItems) {
    subscriptionModel.onMonitoringModeChanged(monitoredItems);
  }
}
