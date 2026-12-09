package com.example.opcuademo.server;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.server.Lifecycle;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.objects.GeneralModelChangeEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.variables.AnalogItemTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.variables.TwoStateDiscreteTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.factories.NodeFactory;
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;
import org.eclipse.milo.opcua.stack.core.types.structured.ModelChangeStructureDataType;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@code urn:demo:opcua:sensors} namespace. It deliberately mixes structures, depths, node
 * classes and reference types so that a client's discovery logic is properly exercised:
 *
 * <pre>
 * Objects
 * ├── BACnet                      FolderType
 * │   ├── Device_1001             BaseObjectType (Organizes)
 * │   │   ├── AHU1                BaseObjectType (HasComponent)
 * │   │   │   ├── SupplyTemp      AnalogItemType, Double, °C, EURange 0–50
 * │   │   │   ├── ReturnTemp      AnalogItemType, Double, °C, EURange 0–50
 * │   │   │   ├── FanStatus       TwoStateDiscreteType, Boolean
 * │   │   │   └── Setpoint        BaseDataVariableType, Double, writable (NOT a sensor)
 * │   │   └── (Organizes → Favorites: closes a reference cycle)
 * │   └── Device_1002
 * │       └── Zone3
 * │           ├── Humidity        AnalogItemType, Double, %RH
 * │           └── CO2             AnalogItemType, Double, ppm
 * ├── Plant/Line2/Boiler/Sensors/TT-101/Value
 * │                               BaseDataVariableType + EngineeringUnits property only
 * ├── Config/PollRate (Int32), Config/SiteName (String)   (NOT sensors)
 * └── Favorites                   Organizes → SupplyTemp, Humidity, BACnet
 * </pre>
 *
 * NodeIds are strings in this namespace, e.g. {@code nsu=urn:demo:opcua:sensors;s=BACnet}.
 */
public class SensorNamespace extends ManagedNamespaceWithLifecycle {

  public static final String NAMESPACE_URI = "urn:demo:opcua:sensors";

  /** ModelChangeStructureVerbMask bits (OPC UA Part 3). */
  private static final int VERB_NODE_ADDED = 1;
  private static final int VERB_NODE_DELETED = 2;

  private static final String UNECE_NAMESPACE = "http://www.opcfoundation.org/UA/units/un/cefact";

  static final EUInformation CELSIUS = unit("CEL", "°C", "degree Celsius");
  static final EUInformation PERCENT_RH = unit("P1", "%RH", "percent relative humidity");
  static final EUInformation PPM = unit("59", "ppm", "parts per million");

  private static final Logger log = LoggerFactory.getLogger(SensorNamespace.class);

  private final SubscriptionModel subscriptionModel;
  private final DemoServerSettings.Simulation simulation;
  private final Random random = new Random();

  private volatile ScheduledExecutorService simulationExecutor;
  private volatile long simulationStartNanos;
  private volatile boolean commErrorActive;
  private volatile Boolean lastFanState;

  private UaVariableNode supplyTemp;
  private UaVariableNode returnTemp;
  private UaVariableNode fanStatus;
  private UaVariableNode humidity;
  private UaVariableNode co2;
  private UaVariableNode tt101Value;
  private UaFolderNode plantFolder;
  /** Nodes added by {@link #addRuntimeSensor}, in creation order. */
  private final List<UaNode> runtimeNodes = new ArrayList<>();

  SensorNamespace(OpcUaServer server, DemoServerSettings.Simulation simulation) {
    super(server, NAMESPACE_URI);
    this.simulation = simulation;

    // SubscriptionModel samples node attributes for MonitoredItems at their sampling interval.
    subscriptionModel = new SubscriptionModel(server, this);
    getLifecycleManager().addLifecycle(subscriptionModel);
    getLifecycleManager().addStartupTask(this::createAddressSpace);
    getLifecycleManager()
        .addLifecycle(
            new Lifecycle() {
              @Override
              public void startup() {
                startSimulation();
              }

              @Override
              public void shutdown() {
                stopSimulation();
              }
            });
  }

  // region address space

  private void createAddressSpace() {
    UaFolderNode bacnet = addRootFolder("BACnet");

    UaObjectNode device1001 = addObject(bacnet, "BACnet/Device_1001", "Device_1001", "BACnet device 1001");
    UaObjectNode ahu1 = addObject(device1001, "BACnet/Device_1001/AHU1", "AHU1", "Air handling unit 1");
    supplyTemp =
        addAnalogItem(
            ahu1, "BACnet/Device_1001/AHU1/SupplyTemp", "SupplyTemp", "Supply air temperature",
            CELSIUS, new Range(0.0, 50.0), 18.0);
    returnTemp =
        addAnalogItem(
            ahu1, "BACnet/Device_1001/AHU1/ReturnTemp", "ReturnTemp", "Return air temperature",
            CELSIUS, new Range(0.0, 50.0), 22.0);
    fanStatus =
        addTwoStateDiscrete(
            ahu1, "BACnet/Device_1001/AHU1/FanStatus", "FanStatus", "Supply fan running",
            "Running", "Stopped", true);
    addPlainVariable(
        ahu1, "BACnet/Device_1001/AHU1/Setpoint", "Setpoint",
        "Supply air temperature setpoint (writable configuration value, not a sensor)",
        NodeIds.Double, 18.0, AccessLevel.READ_WRITE);

    UaObjectNode device1002 = addObject(bacnet, "BACnet/Device_1002", "Device_1002", "BACnet device 1002");
    UaObjectNode zone3 = addObject(device1002, "BACnet/Device_1002/Zone3", "Zone3", "Zone 3 room sensors");
    humidity =
        addAnalogItem(
            zone3, "BACnet/Device_1002/Zone3/Humidity", "Humidity", "Relative humidity",
            PERCENT_RH, new Range(0.0, 100.0), 45.0);
    co2 =
        addAnalogItem(
            zone3, "BACnet/Device_1002/Zone3/CO2", "CO2", "CO2 concentration",
            PPM, new Range(0.0, 5000.0), 600.0);

    UaFolderNode plant = addRootFolder("Plant");
    plantFolder = plant;
    UaFolderNode line2 = addFolder(plant, "Plant/Line2", "Line2");
    UaFolderNode boiler = addFolder(line2, "Plant/Line2/Boiler", "Boiler");
    UaFolderNode sensors = addFolder(boiler, "Plant/Line2/Boiler/Sensors", "Sensors");
    UaObjectNode tt101 =
        addObject(sensors, "Plant/Line2/Boiler/Sensors/TT-101", "TT-101", "Boiler water temperature transmitter");
    tt101Value =
        addPlainVariable(
            tt101, "Plant/Line2/Boiler/Sensors/TT-101/Value", "Value",
            "Boiler water temperature (plain variable with an EngineeringUnits property only)",
            NodeIds.Double, 85.0, AccessLevel.READ_ONLY);
    // Creates a HasProperty child "EngineeringUnits" - the only hint that this is a measurement.
    tt101Value.setEngineeringUnits(CELSIUS);

    UaFolderNode config = addRootFolder("Config");
    addPlainVariable(
        config, "Config/PollRate", "PollRate", "Gateway poll rate in ms (configuration, not a sensor)",
        NodeIds.Int32, 1000, AccessLevel.READ_WRITE);
    addPlainVariable(
        config, "Config/SiteName", "SiteName", "Site name (configuration, not a sensor)",
        NodeIds.String, "Demo Site", AccessLevel.READ_WRITE);

    // Favorites references nodes that already exist elsewhere: duplicates for the client to merge.
    UaFolderNode favorites = addRootFolder("Favorites");
    favorites.addOrganizes(supplyTemp);
    favorites.addOrganizes(humidity);
    favorites.addOrganizes(bacnet);
    // ... and closes a real cycle: Favorites -> BACnet -> Device_1001 -> Favorites.
    device1001.addReference(
        new Reference(device1001.getNodeId(), NodeIds.Organizes, favorites.getNodeId().expanded(), true));

    // The Server object is the source of the model change events (see addRuntimeSensor).
    getServer().getAddressSpaceManager().getManagedNode(NodeIds.Server).ifPresent(node -> {
      if (node instanceof UaObjectNode server) {
        server.setEventNotifier(ubyte(1)); // SubscribeToEvents
      }
    });

    log.info(
        "Address space created in namespace '{}': 6 sensors, 3 non-sensor variables, "
            + "Favorites folder with duplicate references and a reference cycle",
        NAMESPACE_URI);
  }

  private UaFolderNode addRootFolder(String name) {
    UaFolderNode folder =
        new UaFolderNode(getNodeContext(), newNodeId(name), newQualifiedName(name), LocalizedText.english(name));
    getNodeManager().addNode(folder);
    // Inverse Organizes reference to the standard Objects folder makes it show up under Objects.
    folder.addReference(
        new Reference(folder.getNodeId(), NodeIds.Organizes, NodeIds.ObjectsFolder.expanded(), false));
    return folder;
  }

  private UaFolderNode addFolder(UaFolderNode parent, String id, String name) {
    UaFolderNode folder =
        new UaFolderNode(getNodeContext(), newNodeId(id), newQualifiedName(name), LocalizedText.english(name));
    getNodeManager().addNode(folder);
    parent.addOrganizes(folder);
    return folder;
  }

  private UaObjectNode addObject(UaObjectNode parent, String id, String name, String description) {
    UaObjectNode node =
        new UaObjectNode.UaObjectNodeBuilder(getNodeContext())
            .setNodeId(newNodeId(id))
            .setBrowseName(newQualifiedName(name))
            .setDisplayName(LocalizedText.english(name))
            .setDescription(LocalizedText.english(description))
            .setTypeDefinition(NodeIds.BaseObjectType)
            .build();
    getNodeManager().addNode(node);
    link(parent, node);
    return node;
  }

  private AnalogItemTypeNode addAnalogItem(
      UaObjectNode parent,
      String id,
      String name,
      String description,
      EUInformation engineeringUnits,
      Range euRange,
      double initialValue) {

    try {
      AnalogItemTypeNode node =
          (AnalogItemTypeNode)
              getNodeFactory()
                  .createNode(
                      newNodeId(id),
                      NodeIds.AnalogItemType,
                      new NodeFactory.InstantiationCallback() {
                        @Override
                        public boolean includeOptionalNode(NodeId typeDefinitionId, QualifiedName browseName) {
                          return "EngineeringUnits".equals(browseName.name())
                              || "EURange".equals(browseName.name());
                        }
                      });

      node.setBrowseName(newQualifiedName(name));
      node.setDisplayName(LocalizedText.english(name));
      node.setDescription(LocalizedText.english(description));
      node.setDataType(NodeIds.Double);
      node.setValueRank(ValueRanks.Scalar);
      node.setAccessLevel(AccessLevel.toValue(AccessLevel.READ_ONLY));
      node.setUserAccessLevel(AccessLevel.toValue(AccessLevel.READ_ONLY));
      node.setEngineeringUnits(engineeringUnits);
      node.setEuRange(euRange);
      node.setValue(new DataValue(new Variant(initialValue)));

      getNodeManager().addNode(node);
      link(parent, node);
      return node;
    } catch (UaException e) {
      throw new IllegalStateException("Cannot instantiate AnalogItemType for " + id, e);
    }
  }

  private TwoStateDiscreteTypeNode addTwoStateDiscrete(
      UaObjectNode parent,
      String id,
      String name,
      String description,
      String trueState,
      String falseState,
      boolean initialValue) {

    try {
      TwoStateDiscreteTypeNode node =
          (TwoStateDiscreteTypeNode)
              getNodeFactory().createNode(newNodeId(id), NodeIds.TwoStateDiscreteType);

      node.setBrowseName(newQualifiedName(name));
      node.setDisplayName(LocalizedText.english(name));
      node.setDescription(LocalizedText.english(description));
      node.setDataType(NodeIds.Boolean);
      node.setValueRank(ValueRanks.Scalar);
      node.setAccessLevel(AccessLevel.toValue(AccessLevel.READ_ONLY));
      node.setUserAccessLevel(AccessLevel.toValue(AccessLevel.READ_ONLY));
      node.setTrueState(LocalizedText.english(trueState));
      node.setFalseState(LocalizedText.english(falseState));
      node.setValue(new DataValue(new Variant(initialValue)));

      getNodeManager().addNode(node);
      link(parent, node);
      return node;
    } catch (UaException e) {
      throw new IllegalStateException("Cannot instantiate TwoStateDiscreteType for " + id, e);
    }
  }

  private UaVariableNode addPlainVariable(
      UaObjectNode parent,
      String id,
      String name,
      String description,
      NodeId dataType,
      Object initialValue,
      Set<AccessLevel> accessLevel) {

    UaVariableNode node =
        new UaVariableNode.UaVariableNodeBuilder(getNodeContext())
            .setNodeId(newNodeId(id))
            .setBrowseName(newQualifiedName(name))
            .setDisplayName(LocalizedText.english(name))
            .setDescription(LocalizedText.english(description))
            .setDataType(dataType)
            .setValueRank(ValueRanks.Scalar)
            .setAccessLevel(accessLevel)
            .setUserAccessLevel(accessLevel)
            .setTypeDefinition(NodeIds.BaseDataVariableType)
            .build();
    node.setValue(new DataValue(new Variant(initialValue)));

    getNodeManager().addNode(node);
    link(parent, node);
    return node;
  }

  /** Folders organize their children; objects own them as components. */
  private static void link(UaObjectNode parent, UaNode child) {
    if (parent instanceof UaFolderNode folder) {
      folder.addOrganizes(child);
    } else {
      parent.addComponent(child);
    }
  }

  // region runtime changes

  /**
   * Adds an AnalogItemType sensor while the server runs, below {@code Objects/Plant/<folderPath>},
   * creating missing folders, e.g. {@code addRuntimeSensor("Line3/Mixer", "PT-201", 2.5, true)}.
   * With {@code announce} a GeneralModelChangeEvent (NodeAdded) is fired from the Server object,
   * as servers that support model change events do; without it a client only notices the node when
   * it browses again.
   *
   * @return the expanded NodeId of the new variable
   */
  public synchronized String addRuntimeSensor(String folderPath, String name, double value, boolean announce) {
    return addRuntimeSensor(folderPath, name, value, announce, null);
  }

  /**
   * Like {@link #addRuntimeSensor(String, String, double, boolean)}, with an explicit string
   * identifier for the variable's NodeId (null: {@code Plant/<folderPath>/<name>}). Adding the same
   * path with another identifier after a restart imitates a server that numbers its nodes anew.
   */
  public synchronized String addRuntimeSensor(String folderPath, String name, double value, boolean announce, String identifier) {
    UaFolderNode parent = plantFolder;
    String id = "Plant";
    List<ModelChangeStructureDataType> changes = new ArrayList<>();
    for (String segment : folderPath.split("/")) {
      if (segment.isBlank()) {
        continue;
      }
      id = id + "/" + segment;
      NodeId folderId = newNodeId(id);
      UaNode existing = getNodeManager().getNode(folderId).orElse(null);
      if (existing instanceof UaFolderNode folder) {
        parent = folder;
        continue;
      }
      parent = addFolder(parent, id, segment);
      runtimeNodes.add(parent);
      changes.add(new ModelChangeStructureDataType(folderId, NodeIds.FolderType, ubyte(VERB_NODE_ADDED)));
    }
    String sensorId = identifier == null ? id + "/" + name : identifier;
    UaVariableNode sensor =
        addAnalogItem(parent, sensorId, name, "Sensor added at runtime", PPM, new Range(0.0, 100.0), value);
    runtimeNodes.add(sensor);
    changes.add(new ModelChangeStructureDataType(sensor.getNodeId(), NodeIds.AnalogItemType, ubyte(VERB_NODE_ADDED)));
    log.info("Added sensor {} at runtime{}", sensorId, announce ? " (GeneralModelChangeEvent fired)" : " (no event)");
    if (announce) {
      fireModelChange(changes);
    }
    return "nsu=" + NAMESPACE_URI + ";s=" + sensorId;
  }

  /** Deletes every node added by {@link #addRuntimeSensor}, newest first. */
  public synchronized void removeRuntimeNodes(boolean announce) {
    List<ModelChangeStructureDataType> changes = new ArrayList<>();
    for (int i = runtimeNodes.size() - 1; i >= 0; i--) {
      UaNode node = runtimeNodes.get(i);
      node.delete(); // the node, its properties and its references (including the parent's)
      changes.add(new ModelChangeStructureDataType(node.getNodeId(), NodeId.NULL_VALUE, ubyte(VERB_NODE_DELETED)));
    }
    runtimeNodes.clear();
    log.info("Removed {} runtime nodes{}", changes.size(), announce ? " (GeneralModelChangeEvent fired)" : " (no event)");
    if (announce && !changes.isEmpty()) {
      fireModelChange(changes);
    }
  }

  /** Fires a GeneralModelChangeEvent from the Server object (OPC UA Part 3, model change events). */
  private void fireModelChange(List<ModelChangeStructureDataType> changes) {
    try {
      BaseEventTypeNode event =
          getServer().getEventFactory().createEvent(newNodeId(UUID.randomUUID()), NodeIds.GeneralModelChangeEventType);
      UUID eventId = UUID.randomUUID();
      event.setBrowseName(new QualifiedName(0, "GeneralModelChangeEvent"));
      event.setDisplayName(LocalizedText.english("GeneralModelChangeEvent"));
      event.setEventId(ByteString.of(ByteBuffer.allocate(16)
          .putLong(eventId.getMostSignificantBits()).putLong(eventId.getLeastSignificantBits()).array()));
      event.setEventType(NodeIds.GeneralModelChangeEventType);
      event.setSourceNode(NodeIds.Server);
      event.setSourceName("Server");
      event.setTime(DateTime.now());
      event.setReceiveTime(DateTime.NULL_VALUE);
      event.setMessage(LocalizedText.english("Address space changed: " + changes.size() + " node(s)"));
      event.setSeverity(ushort(100));
      if (event instanceof GeneralModelChangeEventTypeNode modelChange) {
        modelChange.setChanges(changes.toArray(ModelChangeStructureDataType[]::new));
      }
      getServer().getEventNotifier().fire(event);
      event.delete();
    } catch (UaException | RuntimeException e) {
      log.warn("Could not fire a GeneralModelChangeEvent: {}", e.getMessage());
    }
  }

  // endregion

  private static EUInformation unit(String uneceCommonCode, String symbol, String description) {
    // OPC UA Part 8: UnitId = UNECE common code packed into an Int32, one ASCII character per byte.
    int unitId = 0;
    for (char c : uneceCommonCode.toCharArray()) {
      unitId = (unitId << 8) | c;
    }
    return new EUInformation(
        UNECE_NAMESPACE, unitId, LocalizedText.english(symbol), LocalizedText.english(description));
  }

  // endregion

  // region simulation

  private void startSimulation() {
    if (!simulation.isEnabled()) {
      log.info("Value simulation disabled (demo.simulation.enabled=false)");
      return;
    }
    simulationStartNanos = System.nanoTime();
    simulationExecutor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "sensor-simulation");
              t.setDaemon(true);
              return t;
            });
    simulationExecutor.scheduleAtFixedRate(
        this::safeTick, 0, simulation.getUpdateIntervalMs(), TimeUnit.MILLISECONDS);
    log.info(
        "Value simulation started: update every {} ms, FanStatus toggles every {} s, "
            + "Device_1002 reports Bad_CommunicationError for {} s every {} s",
        simulation.getUpdateIntervalMs(),
        simulation.getFanToggleSeconds(),
        simulation.getCommErrorDurationSeconds(),
        simulation.getCommErrorIntervalSeconds());
  }

  private void stopSimulation() {
    ScheduledExecutorService executor = simulationExecutor;
    if (executor != null) {
      executor.shutdownNow();
      simulationExecutor = null;
    }
  }

  private void safeTick() {
    try {
      tick();
    } catch (RuntimeException e) {
      log.warn("Simulation tick failed: {}", e.getMessage(), e);
    }
  }

  private void tick() {
    double t = (System.nanoTime() - simulationStartNanos) / 1e9;
    DateTime now = DateTime.now();

    // Temperatures: small sine drift plus noise.
    write(supplyTemp, 18.0 + 2.0 * Math.sin(2 * Math.PI * t / 120.0) + noise(0.05), now);
    write(returnTemp, 22.0 + 1.5 * Math.sin(2 * Math.PI * t / 180.0 + 1.0) + noise(0.05), now);
    write(tt101Value, 85.0 + 3.0 * Math.sin(2 * Math.PI * t / 240.0) + noise(0.1), now);

    boolean fanRunning = ((long) (t / simulation.getFanToggleSeconds())) % 2 == 0;
    if (lastFanState != null && lastFanState != fanRunning) {
      log.info("FanStatus toggled to {}", fanRunning ? "Running" : "Stopped");
    }
    lastFanState = fanRunning;
    write(fanStatus, fanRunning, now);

    // Device_1002 periodically loses communication.
    long interval = simulation.getCommErrorIntervalSeconds();
    long duration = simulation.getCommErrorDurationSeconds();
    boolean commError = duration > 0 && (t % interval) >= (interval - duration);
    if (commError != commErrorActive) {
      commErrorActive = commError;
      if (commError) {
        log.info("Simulating communication loss for Device_1002 ({} s): Humidity and CO2 -> Bad_CommunicationError", duration);
      } else {
        log.info("Device_1002 communication restored: Humidity and CO2 -> Good");
      }
    }

    if (commError) {
      DataValue bad = new DataValue(Variant.NULL_VALUE, new StatusCode(StatusCodes.Bad_CommunicationError), now, now);
      humidity.setValue(bad);
      co2.setValue(bad);
    } else {
      // Slowly changing room values.
      write(humidity, 45.0 + 5.0 * Math.sin(2 * Math.PI * t / 600.0) + noise(0.02), now);
      write(co2, 600.0 + 150.0 * Math.sin(2 * Math.PI * t / 900.0) + noise(1.0), now);
    }
  }

  private void write(UaVariableNode node, Object value, DateTime timestamp) {
    // SourceTimestamp and ServerTimestamp are set on every update.
    node.setValue(new DataValue(new Variant(value), StatusCode.GOOD, timestamp, timestamp));
  }

  private double noise(double amplitude) {
    return (random.nextDouble() * 2 - 1) * amplitude;
  }

  /** True while Device_1002 is simulating a communication loss. */
  public boolean isCommErrorActive() {
    return commErrorActive;
  }

  // endregion

  // region MonitoredItem callbacks delegated to the SubscriptionModel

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

  // endregion
}
