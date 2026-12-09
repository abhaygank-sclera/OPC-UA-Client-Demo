import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Adds an OPC UA DI (OPC 10000-100) style DeviceSet with three simulated devices (Chiller-1,
 * AirCompressor-1, MainMeter) to a Prosys OPC UA Simulation Server project.
 *
 * <p>Prosys keeps its address space in two NodeSet files: the nodes (namespace
 * http://www.prosysopc.com/OPCUA/SimulationNodes/) and their value simulations (namespace
 * .../SimulationConfiguration/). Both exist as a working copy in the data folder (simconf/) and
 * inside the project archive (.uasim, a zip of simconf/). This tool appends the new nodes to both
 * files and leaves every existing node untouched. Prosys must not be running.
 *
 * <pre>
 *   java ProsysDiGen.java dir   &lt;simconf folder&gt; [--port N]      rewrite the folder's NodeSet files in place
 *   java ProsysDiGen.java zip   &lt;in.uasim&gt; &lt;out.uasim&gt; [--port N] copy the project with the devices added
 *   java ProsysDiGen.java check &lt;simconf folder | .uasim&gt;         is the DeviceSet there?
 * </pre>
 *
 * --port also changes the OPC UA TCP port in serverSettings.xml (used for a sandbox copy).
 */
public class ProsysDiGen {

  static final String NS_NODES = "http://www.prosysopc.com/OPCUA/SimulationNodes/";
  static final String NS_SIMCONF = "http://www.prosysopc.com/OPCUA/SimulationNodes/SimulationConfiguration/";
  static final String NS_SIMSERVER = "http://www.prosysopc.com/OPCUA/SimulationServer/";
  static final String UNITS_URI = "http://www.opcfoundation.org/UA/units/un/cefact";

  // ---------------------------------------------------------------- model

  record Unit(String code, String symbol, String name) {
    /** UNECE code letters packed into an Int32, as OPC UA Part 8 defines UnitId. */
    int id() {
      int v = 0;
      for (char c : code.toCharArray()) {
        v = (v << 8) | c;
      }
      return v;
    }
  }

  static final Unit CEL = new Unit("CEL", "°C", "degree Celsius");
  static final Unit KWT = new Unit("KWT", "kW", "kilowatt");
  static final Unit KWH = new Unit("KWH", "kWh", "kilowatt hour");
  static final Unit KVR = new Unit("KVR", "kvar", "kilovar");
  static final Unit K3 = new Unit("K3", "kvarh", "kilovar hour");
  static final Unit KVA = new Unit("KVA", "kVA", "kilovolt - ampere");
  static final Unit VLT = new Unit("VLT", "V", "volt");
  static final Unit AMP = new Unit("AMP", "A", "ampere");
  static final Unit HTZ = new Unit("HTZ", "Hz", "hertz");
  static final Unit BAR = new Unit("BAR", "bar", "bar [unit of pressure]");
  static final Unit MQH = new Unit("MQH", "m³/h", "cubic metre per hour");
  static final Unit P1 = new Unit("P1", "%", "percent");
  static final Unit HUR = new Unit("HUR", "h", "hour");

  /**
   * A Prosys value simulation: its type (SimulationServer namespace) and parameters. Prosys
   * computes every signal from the clock, not from the time the server started: a waveform's phase
   * is the time since 1970 (Period and Time Offset in seconds), and a Random gives every Random
   * node the same fraction of its range on each tick (so phases of one meter must not all be Random).
   */
  record Sim(int type, String what, double min, double max, int period, int offset, double increment, double initial) {
    static Sim sinusoid(double min, double max, int period, int offset) {
      return new Sim(1006, "sinusoidal wave", min, max, period, offset, 0, (min + max) / 2);
    }
    static Sim triangle(double min, double max, int period) {
      return new Sim(1007, "triangle wave", min, max, period, 0, 0, (min + max) / 2);
    }
    static Sim square(double min, double max, int period) {
      return new Sim(1009, "square wave", min, max, period, 0, 0, min);
    }
    static Sim sawtooth(double min, double max, int period) {
      return new Sim(1008, "sawtooth wave", min, max, period, 0, 0, min);
    }
    static Sim random(double min, double max) {
      return new Sim(1005, "random", min, max, 0, 0, 0, (min + max) / 2);
    }
    /** A counter that reads about start now and then grows by increment per simulation interval. */
    static Sim counter(double start, double increment) {
      return new Sim(1004, "counter", start, Double.NaN, 0, 0, increment, start);
    }

    /**
     * Prosys's Counter (Direction Up) shows Min + (ticks x Increment) mod (Max - Min), where ticks
     * = time since 1970 / simulation interval. With Max - Min = ticks x Increment of today, the
     * counter reads about Min today and climbs from there; it wraps only when that span has passed
     * once more (decades).
     */
    Sim anchored(long ticks) {
      if (type != 1004) {
        return this;
      }
      double span = Math.floor(ticks * increment);
      return new Sim(type, what, min, min + span, period, offset, increment, min + (ticks * increment - span));
    }
    static Sim constant(double value) {
      return new Sim(1003, "constant", 0, 0, 0, 0, 0, value);
    }
    boolean waveform() {
      return type == 1006 || type == 1007 || type == 1008 || type == 1009;
    }
    boolean writable() {
      return type == 1003;
    }
  }

  enum Kind { ANALOG, MULTISTATE, TWOSTATE, HEALTH }

  record Param(String name, String description, Kind kind, Unit unit, double euLow, double euHigh, Sim sim, List<String> states) {}

  static Param analog(String name, String description, Unit unit, double euLow, double euHigh, Sim sim) {
    return new Param(name, description, Kind.ANALOG, unit, euLow, euHigh, sim, List.of());
  }

  /** A nameplate property: DataType i=12 String, i=21 LocalizedText or i=6 Int32. */
  record Prop(String name, String dataType, String value, boolean writable) {}

  record Device(String name, String displayName, String description, List<Prop> nameplate, List<Param> parameters) {}

  static List<Prop> nameplate(String manufacturer, String model, String serial, String hw, String sw, String manual,
      int revisionCounter, String manufacturerUri, String productCode, String deviceClass, String assetId, String componentName,
      String productPath) {
    return List.of(
        new Prop("Manufacturer", "i=21", manufacturer, false),
        new Prop("Model", "i=21", model, false),
        new Prop("SerialNumber", "i=12", serial, false),
        new Prop("HardwareRevision", "i=12", hw, false),
        new Prop("SoftwareRevision", "i=12", sw, false),
        new Prop("DeviceRevision", "i=12", "1.0", false),
        new Prop("DeviceManual", "i=12", manual, false),
        new Prop("RevisionCounter", "i=6", Integer.toString(revisionCounter), false),
        new Prop("ManufacturerUri", "i=12", manufacturerUri, false),
        new Prop("ProductCode", "i=12", productCode, false),
        new Prop("DeviceClass", "i=12", deviceClass, false),
        new Prop("ProductInstanceUri", "i=12", manufacturerUri + "/" + productPath + "/" + serial, false),
        new Prop("AssetId", "i=12", assetId, true),
        new Prop("ComponentName", "i=21", componentName, true));
  }

  static final double HOURS_PER_SECOND = 0.000278; // one simulation interval (1 s) in hours

  static final List<Device> DEVICES = List.of(
      new Device("Chiller-1", "Chiller-1", "Water-cooled screw chiller, about 1.1 MW cooling (simulated)",
          nameplate("Polar Systems", "PCW-1100 Water-Cooled Screw Chiller", "PS-23-004817", "B2", "4.12.3",
              "https://polarsystems.example/manuals/pcw-1100.pdf", 12, "https://polarsystems.example", "PCW1100-400-50",
              "Chiller", "CH-01", "Chiller 1 – Plant Room B1", "PCW1100"),
          List.of(
              analog("CHWSupplyTemp", "Chilled water supply temperature", CEL, 4, 15, Sim.sinusoid(6.4, 7.0, 600, 0)),
              analog("CHWReturnTemp", "Chilled water return temperature", CEL, 8, 20, Sim.sinusoid(11.9, 12.7, 600, 30)),
              analog("CHWSetpoint", "Chilled water supply temperature setpoint (writable)", CEL, 5, 10, Sim.constant(6.7)),
              analog("CHWFlowRate", "Chilled water flow rate", MQH, 0, 300, Sim.random(160, 180)),
              analog("CondWaterSupplyTemp", "Condenser water supply temperature", CEL, 20, 40, Sim.sinusoid(29.0, 30.5, 720, 0)),
              analog("CondWaterReturnTemp", "Condenser water return temperature", CEL, 25, 45, Sim.sinusoid(34.0, 35.5, 720, 40)),
              analog("Power", "Electrical input power", KWT, 0, 400, Sim.sinusoid(160, 200, 600, 0)),
              analog("LoadPercent", "Cooling load in percent of capacity", P1, 0, 100, Sim.sinusoid(60, 75, 600, 0)),
              analog("COP", "Coefficient of performance (cooling output / electrical input)", null, 0, 10, Sim.sinusoid(5.6, 6.2, 600, 300)),
              new Param("State", "Operating state", Kind.MULTISTATE, null, 0, 0, Sim.constant(2),
                  List.of("Off", "Starting", "Running", "Stopping", "Fault")),
              new Param("AlarmActive", "A chiller alarm is active", Kind.TWOSTATE, null, 0, 0, Sim.constant(0),
                  List.of("Alarm", "Normal")),
              analog("RunHours", "Total running hours", HUR, 0, 200000, Sim.counter(18450, HOURS_PER_SECOND)),
              analog("HoursToService", "Running hours until the next service", HUR, 0, 4000, Sim.constant(350)))),
      new Device("AirCompressor-1", "Air Compressor-1", "Oil-injected screw air compressor, 55 kW, 400 V (simulated)",
          nameplate("AirWorks", "AW-55 Oil-Injected Screw Compressor", "AW-22-118204", "3", "2.8.0",
              "https://airworks.example/manuals/aw-55.pdf", 5, "https://airworks.example", "AW55-7.5-A",
              "Compressor", "AC-01", "Air Compressor 1 – Utility Room", "AW55"),
          List.of(
              analog("DischargePressure", "Compressed air discharge pressure", BAR, 0, 16, Sim.sawtooth(6.5, 7.5, 60)),
              analog("PressureSetpoint", "Discharge pressure setpoint (writable)", BAR, 4, 13, Sim.constant(7.0)),
              analog("ElementOutletTemp", "Compression element outlet temperature", CEL, 0, 120, Sim.sinusoid(80, 90, 1200, 0)),
              analog("OilTemp", "Oil temperature", CEL, 0, 120, Sim.sinusoid(60, 70, 1200, 120)),
              analog("MotorCurrent", "Main motor current", AMP, 0, 150, Sim.square(35, 90, 60)),
              analog("Power", "Electrical input power", KWT, 0, 75, Sim.square(20, 55, 60)),
              analog("FlowRate", "Free air delivery", MQH, 0, 700, Sim.square(0, 570, 60)),
              analog("LoadPercent", "Load in percent of capacity", P1, 0, 100, Sim.square(0, 100, 60)),
              new Param("LoadState", "Load state", Kind.MULTISTATE, null, 0, 0, Sim.constant(2),
                  List.of("Stopped", "Unloaded", "Loaded", "Fault")),
              analog("RunHours", "Total running hours", HUR, 0, 200000, Sim.counter(9870, HOURS_PER_SECOND)),
              analog("LoadedHours", "Running hours in loaded state", HUR, 0, 200000, Sim.counter(7420, HOURS_PER_SECOND)),
              analog("HoursToService", "Running hours until the next service", HUR, 0, 4000, Sim.constant(350)))),
      new Device("MainMeter", "Main Meter", "Main incomer power meter, 50 Hz, 230/400 V (simulated)",
          nameplate("VoltSense", "VS-PM8000 Power Meter", "VS-24-660153", "1.1", "3.2.1",
              "https://voltsense.example/manuals/pm8000.pdf", -1, "https://voltsense.example", "VSPM8000-RS485",
              "EnergyMeter", "EM-MAIN", "Main Incomer – LV Panel", "PM8000"),
          List.of(
              // Short, different periods: the phases fluctuate independently (Random would give all
              // three the same value on every tick).
              analog("VoltageL1N", "Phase voltage L1-N", VLT, 0, 300, Sim.sinusoid(228, 233, 47, 0)),
              analog("VoltageL2N", "Phase voltage L2-N", VLT, 0, 300, Sim.sinusoid(228, 233, 53, 0)),
              analog("VoltageL3N", "Phase voltage L3-N", VLT, 0, 300, Sim.sinusoid(228, 233, 59, 0)),
              analog("VoltageL1L2", "Line voltage L1-L2", VLT, 0, 500, Sim.sinusoid(396, 404, 61, 0)),
              analog("VoltageL2L3", "Line voltage L2-L3", VLT, 0, 500, Sim.sinusoid(396, 404, 67, 0)),
              analog("VoltageL3L1", "Line voltage L3-L1", VLT, 0, 500, Sim.sinusoid(396, 404, 71, 0)),
              analog("CurrentL1", "Phase current L1", AMP, 0, 1600, Sim.sinusoid(700, 900, 900, 0)),
              analog("CurrentL2", "Phase current L2", AMP, 0, 1600, Sim.sinusoid(700, 900, 900, 20)),
              analog("CurrentL3", "Phase current L3", AMP, 0, 1600, Sim.sinusoid(700, 900, 900, 40)),
              analog("CurrentN", "Neutral current", AMP, 0, 400, Sim.random(10, 40)),
              analog("ActivePowerTotal", "Total active power", KWT, 0, 1000, Sim.sinusoid(460, 600, 900, 0)),
              analog("ReactivePowerTotal", "Total reactive power", KVR, 0, 600, Sim.sinusoid(150, 200, 900, 0)),
              analog("ApparentPowerTotal", "Total apparent power", KVA, 0, 1100, Sim.sinusoid(485, 630, 900, 0)),
              analog("PowerFactor", "Total power factor", null, 0, 1, Sim.sinusoid(0.94, 0.97, 900, 450)),
              analog("Frequency", "Supply frequency", HTZ, 45, 55, Sim.triangle(49.95, 50.05, 97)),
              analog("THDVoltage", "Total harmonic distortion of the voltage", P1, 0, 20, Sim.sinusoid(1.8, 2.6, 131, 0)),
              analog("ActiveEnergyImport", "Imported active energy", KWH, 0, 1e9, Sim.counter(1254300, 0.147)),
              analog("ReactiveEnergyImport", "Imported reactive energy", K3, 0, 1e9, Sim.counter(402100, 0.049)))));

  static final String HEALTH_DESCRIPTION =
      "DeviceHealthEnumeration: 0 NORMAL, 1 FAILURE, 2 CHECK_FUNCTION, 3 OFF_SPEC, 4 MAINTENANCE_REQUIRED (writable)";

  // ---------------------------------------------------------------- XML writer

  static final class Xml {
    final StringBuilder out = new StringBuilder();
    final String nl;
    Xml(String nl) {
      this.nl = nl;
    }
    Xml line(int indent, String text) {
      out.append("  ".repeat(indent)).append(text).append(nl);
      return this;
    }
  }

  static String esc(String s) {
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
  }

  static String num(double d) {
    String s = BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    return s.contains(".") ? s : s + ".0";
  }

  static String localizedText(String text) {
    return "<uax:LocalizedText><uax:Locale>en</uax:Locale><uax:Text>" + esc(text) + "</uax:Text></uax:LocalizedText>";
  }

  /** Nodes of the SimulationNodes namespace (local index 1 in the instances file). */
  static final class InstanceWriter {
    final Xml x;
    final List<String> created = new ArrayList<>();
    InstanceWriter(String nl) {
      x = new Xml(nl);
    }

    void object(String id, String name, String displayName, String description, String type, String parentRef, String parent,
        List<String> organizes) {
      created.add("ns=1;s=" + id);
      x.line(1, "<UAObject BrowseName=\"1:" + esc(name) + "\" NodeId=\"ns=1;s=" + esc(id) + "\">");
      x.line(2, "<DisplayName>" + esc(displayName) + "</DisplayName>");
      x.line(2, "<Description>" + esc(description) + "</Description>");
      x.line(2, "<References>");
      x.line(3, "<Reference ReferenceType=\"i=40\">" + type + "</Reference>");
      x.line(3, "<Reference IsForward=\"false\" ReferenceType=\"" + parentRef + "\">" + esc(parent) + "</Reference>");
      for (String target : organizes) {
        x.line(3, "<Reference ReferenceType=\"i=35\">ns=1;s=" + esc(target) + "</Reference>");
      }
      x.line(2, "</References>");
      x.line(1, "</UAObject>");
    }

    /**
     * A Variable. browseName is written as given ("1:Name" for our own names, "Name" for the
     * standard properties of namespace 0).
     */
    void variable(String id, String browseName, String description, String dataType, int accessLevel, boolean historizing,
        int arrayLength, String type, String parentRef, String parentId, String valueXml) {
      created.add("ns=1;s=" + id);
      StringBuilder head = new StringBuilder("<UAVariable");
      if (accessLevel != 1) {
        head.append(" AccessLevel=\"").append(accessLevel).append('"');
      }
      if (arrayLength > 0) {
        head.append(" ArrayDimensions=\"").append(arrayLength).append('"');
      }
      head.append(" BrowseName=\"").append(esc(browseName)).append('"');
      head.append(" DataType=\"").append(dataType).append('"');
      if (historizing) {
        head.append(" Historizing=\"true\"");
      }
      head.append(" MinimumSamplingInterval=\"-1.0\" NodeId=\"ns=1;s=").append(esc(id)).append('"');
      head.append(" UserAccessLevel=\"").append(accessLevel).append('"');
      if (arrayLength > 0) {
        head.append(" ValueRank=\"1\"");
      }
      x.line(1, head.append('>').toString());
      String displayName = browseName.contains(":") ? browseName.substring(browseName.indexOf(':') + 1) : browseName;
      x.line(2, "<DisplayName>" + esc(displayName) + "</DisplayName>");
      if (description != null) {
        x.line(2, "<Description>" + esc(description) + "</Description>");
      }
      x.line(2, "<References>");
      x.line(3, "<Reference ReferenceType=\"i=40\">" + type + "</Reference>");
      x.line(3, "<Reference IsForward=\"false\" ReferenceType=\"" + parentRef + "\">ns=1;s=" + esc(parentId) + "</Reference>");
      x.line(2, "</References>");
      x.line(2, "<Value>");
      x.line(3, valueXml);
      x.line(2, "</Value>");
      x.line(1, "</UAVariable>");
    }

    void property(String parentId, String browseName, String dataType, boolean writable, int arrayLength, String valueXml) {
      String name = browseName.contains(":") ? browseName.substring(browseName.indexOf(':') + 1) : browseName;
      variable(parentId + "/" + name, browseName, null, dataType, writable ? 3 : 1, false, arrayLength, "i=68", "i=46",
          parentId, valueXml);
    }
  }

  /** ValueSimulation objects of the SimulationConfiguration namespace (local index 1 there). */
  static final class SimulationWriter {
    final Xml objects;
    final Xml properties;
    final List<String> created = new ArrayList<>();
    final Map<String, String> targets = new LinkedHashMap<>(); // simulation id -> simulated variable (ns=3)
    SimulationWriter(String nl) {
      objects = new Xml(nl);
      properties = new Xml(nl);
    }

    void add(String variableId, Sim sim) {
      String id = "Sim/" + variableId;
      created.add("ns=1;s=" + id);
      targets.put("ns=1;s=" + id, "ns=3;s=" + variableId);
      Xml x = objects;
      x.line(1, "<UAObject BrowseName=\"2:ValueSimulation\" NodeId=\"ns=1;s=" + esc(id) + "\">");
      x.line(2, "<DisplayName>ValueSimulation</DisplayName>");
      x.line(2, "<Description>Simulation configuration for " + sim.what() + " values.</Description>");
      x.line(2, "<References>");
      x.line(3, "<Reference IsForward=\"false\" ReferenceType=\"ns=2;i=4002\">ns=3;s=" + esc(variableId) + "</Reference>");
      x.line(3, "<Reference ReferenceType=\"i=40\">ns=2;i=" + sim.type() + "</Reference>");
      x.line(3, "<Reference IsForward=\"false\" ReferenceType=\"i=35\">ns=2;i=5003</Reference>");
      x.line(2, "</References>");
      x.line(1, "</UAObject>");

      if (sim.type() == 1004) {
        property(id, "Direction", "i=26", "<uax:Int32>0</uax:Int32>");
      }
      property(id, "HasReadHistoryAccess", "i=1", "<uax:Boolean>true</uax:Boolean>");
      if (sim.type() == 1004) {
        property(id, "Increment", "i=26", "<uax:Double>" + num(sim.increment()) + "</uax:Double>");
      }
      if (sim.type() == 1003) {
        property(id, "Initial Value", "i=11", "<uax:Double>" + num(sim.initial()) + "</uax:Double>");
      }
      property(id, "IsInherited", "i=1", "<uax:Boolean>false</uax:Boolean>");
      property(id, "IsReadOnly", "i=1", "<uax:Boolean>" + !sim.writable() + "</uax:Boolean>");
      if (sim.type() != 1003) {
        property(id, "Max Value", "i=26", "<uax:Double>" + num(sim.max()) + "</uax:Double>");
        property(id, "Min Value", "i=26", "<uax:Double>" + num(sim.min()) + "</uax:Double>");
      }
      if (sim.waveform()) {
        property(id, "Period", "i=26", "<uax:Int32>" + sim.period() + "</uax:Int32>");
        property(id, "Time Offset", "i=26", "<uax:Int32>" + sim.offset() + "</uax:Int32>");
      }
    }

    private void property(String simId, String name, String dataType, String valueXml) {
      String id = simId + "/0:" + name;
      created.add("ns=1;s=" + id);
      Xml x = properties;
      x.line(1, "<UAVariable BrowseName=\"1:" + name + "\" DataType=\"" + dataType
          + "\" MinimumSamplingInterval=\"-1.0\" NodeId=\"ns=1;s=" + esc(id) + "\" UserAccessLevel=\"3\">");
      x.line(2, "<DisplayName>" + name + "</DisplayName>");
      x.line(2, "<References>");
      x.line(3, "<Reference ReferenceType=\"i=40\">i=68</Reference>");
      x.line(3, "<Reference IsForward=\"false\" ReferenceType=\"i=46\">ns=1;s=" + esc(simId) + "</Reference>");
      x.line(2, "</References>");
      x.line(2, "<Value>");
      x.line(3, valueXml);
      x.line(2, "</Value>");
      x.line(1, "</UAVariable>");
    }
  }

  /** Both generated fragments, written with the line separator of the files they go into. */
  record Fragments(String instances, String simulations, int devices, int instanceNodes, int simulatedVariables,
      int simulationNodes) {}

  static Fragments generate(String nl, long ticks) {
    InstanceWriter in = new InstanceWriter(nl);
    SimulationWriter sims = new SimulationWriter(nl);

    in.object("DeviceSet", "DeviceSet", "DeviceSet",
        "Entry point to the devices of this server (OPC UA for Devices, OPC 10000-100)", "i=58", "i=35", "i=85", List.of());
    int simulated = 0;
    for (Device d : DEVICES) {
      String dev = d.name();
      in.object(dev, dev, d.displayName(), d.description(), "i=58", "i=47", "ns=1;s=DeviceSet", List.of());
      for (Prop p : d.nameplate()) {
        String value = switch (p.dataType()) {
          case "i=21" -> localizedText(p.value());
          case "i=6" -> "<uax:Int32>" + p.value() + "</uax:Int32>";
          default -> "<uax:String>" + esc(p.value()) + "</uax:String>";
        };
        in.property(dev, "1:" + p.name(), p.dataType(), p.writable(), 0, value);
      }

      String health = dev + "/DeviceHealth";
      in.variable(health, "1:DeviceHealth", HEALTH_DESCRIPTION, "i=6", 7, true, 0, "i=63", "i=47", dev,
          "<uax:Int32>0</uax:Int32>");
      sims.add(health, Sim.constant(0));
      simulated++;

      String parameterSet = dev + "/ParameterSet";
      in.object(parameterSet, "ParameterSet", "ParameterSet", "Process values of " + d.displayName(), "i=58", "i=47",
          "ns=1;s=" + dev, List.of());
      for (Param p : d.parameters()) {
        String id = parameterSet + "/" + p.name();
        Sim sim = p.sim().anchored(ticks);
        int access = sim.writable() ? 7 : 5;
        switch (p.kind()) {
          case ANALOG -> {
            in.variable(id, "1:" + p.name(), p.description(), "i=11", access, true, 0, "i=2368", "i=47", parameterSet,
                "<uax:Double>" + num(sim.initial()) + "</uax:Double>");
            in.property(id, "EURange", "i=884", false, 0,
                "<uax:ExtensionObject><uax:TypeId><uax:Identifier>i=885</uax:Identifier></uax:TypeId><uax:Body><uax:Range>"
                    + "<uax:Low>" + num(p.euLow()) + "</uax:Low><uax:High>" + num(p.euHigh()) + "</uax:High>"
                    + "</uax:Range></uax:Body></uax:ExtensionObject>");
            if (p.unit() != null) {
              Unit u = p.unit();
              in.property(id, "EngineeringUnits", "i=887", false, 0,
                  "<uax:ExtensionObject><uax:TypeId><uax:Identifier>i=888</uax:Identifier></uax:TypeId><uax:Body><uax:EUInformation>"
                      + "<uax:NamespaceUri>" + UNITS_URI + "</uax:NamespaceUri><uax:UnitId>" + u.id() + "</uax:UnitId>"
                      + "<uax:DisplayName><uax:Locale>en</uax:Locale><uax:Text>" + esc(u.symbol()) + "</uax:Text></uax:DisplayName>"
                      + "<uax:Description><uax:Locale>en</uax:Locale><uax:Text>" + esc(u.name()) + "</uax:Text></uax:Description>"
                      + "</uax:EUInformation></uax:Body></uax:ExtensionObject>");
            }
          }
          case MULTISTATE -> {
            in.variable(id, "1:" + p.name(), p.description(), "i=7", access, true, 0, "i=2376", "i=47", parameterSet,
                "<uax:UInt32>" + (int) sim.initial() + "</uax:UInt32>");
            StringBuilder list = new StringBuilder("<uax:ListOfLocalizedText>");
            p.states().forEach(s -> list.append(localizedText(s)));
            in.property(id, "EnumStrings", "i=21", false, p.states().size(), list.append("</uax:ListOfLocalizedText>").toString());
          }
          case TWOSTATE -> {
            in.variable(id, "1:" + p.name(), p.description(), "i=1", access, true, 0, "i=2373", "i=47", parameterSet,
                "<uax:Boolean>" + (sim.initial() != 0) + "</uax:Boolean>");
            in.property(id, "TrueState", "i=21", false, 0, localizedText(p.states().get(0)));
            in.property(id, "FalseState", "i=21", false, 0, localizedText(p.states().get(1)));
          }
          case HEALTH -> throw new IllegalStateException("DeviceHealth is not a parameter");
        }
        sims.add(id, sim);
        simulated++;
      }

      List<String> identification = d.nameplate().stream().map(p -> dev + "/" + p.name()).toList();
      in.object(dev + "/Identification", "Identification", "Identification",
          "Functional group (DI FunctionalGroupType): the nameplate properties of " + d.displayName(), "i=61", "i=47",
          "ns=1;s=" + dev, identification);
    }
    return new Fragments(in.x.out.toString(), sims.objects.out.toString() + sims.properties.out.toString(), DEVICES.size(),
        in.created.size(), simulated, sims.created.size());
  }

  // ---------------------------------------------------------------- applying to the files

  static final Pattern URIS = Pattern.compile("<NamespaceUris>(.*?)</NamespaceUris>", Pattern.DOTALL);
  static final Pattern URI = Pattern.compile("<Uri>(.*?)</Uri>");

  static List<String> namespaceUris(String xml) {
    Matcher m = URIS.matcher(xml);
    List<String> uris = new ArrayList<>();
    if (m.find()) {
      Matcher u = URI.matcher(m.group(1));
      while (u.find()) {
        uris.add(u.group(1).trim());
      }
    }
    return uris;
  }

  static boolean isInstances(String xml) {
    return namespaceUris(xml).equals(List.of(NS_NODES));
  }

  static boolean isSimulations(String xml) {
    return namespaceUris(xml).equals(List.of(NS_SIMCONF, NS_SIMSERVER, NS_NODES));
  }

  static boolean hasDeviceSet(String instancesXml) {
    return instancesXml.contains("NodeId=\"ns=1;s=DeviceSet\"") || instancesXml.contains("BrowseName=\"1:DeviceSet\"");
  }

  static String insertBeforeEnd(String xml, String fragment) {
    int end = xml.lastIndexOf("</UANodeSet>");
    if (end < 0) {
      throw new IllegalStateException("No </UANodeSet> end tag");
    }
    int lineStart = xml.lastIndexOf('\n', end) + 1;
    if (!xml.substring(lineStart, end).isBlank()) {
      throw new IllegalStateException("</UANodeSet> is not on its own line");
    }
    return xml.substring(0, lineStart) + fragment + xml.substring(lineStart);
  }

  record Result(String instances, String simulations, Fragments fragments) {}

  static Result apply(String instancesXml, String simulationsXml, long ticks) {
    if (!isInstances(instancesXml)) {
      throw new IllegalStateException("The instances NodeSet does not have the expected namespace table: " + namespaceUris(instancesXml));
    }
    if (!isSimulations(simulationsXml)) {
      throw new IllegalStateException("The simulations NodeSet does not have the expected namespace table: " + namespaceUris(simulationsXml));
    }
    if (hasDeviceSet(instancesXml)) {
      throw new AlreadyThere();
    }
    String nl = instancesXml.contains("\r\n") ? "\r\n" : "\n";
    String simNl = simulationsXml.contains("\r\n") ? "\r\n" : "\n";
    Fragments f = generate(nl, ticks);
    Fragments fs = simNl.equals(nl) ? f : generate(simNl, ticks);
    Result r = new Result(insertBeforeEnd(instancesXml, f.instances()), insertBeforeEnd(simulationsXml, fs.simulations()), f);
    validate(instancesXml, simulationsXml, r);
    return r;
  }

  static final class AlreadyThere extends RuntimeException {
    AlreadyThere() {
      super("DeviceSet is already present: nothing changed");
    }
  }

  /** Parses both results and checks ids and references, so a broken file is never written. */
  static void validate(String oldInstances, String oldSimulations, Result r) {
    Document inst = parse(r.instances());
    Document sims = parse(r.simulations());
    Map<String, Element> instNodes = nodes(inst);
    Map<String, Element> simNodes = nodes(sims);
    int before = nodes(parse(oldInstances)).size();
    int beforeSims = nodes(parse(oldSimulations)).size();
    if (instNodes.size() != before + r.fragments().instanceNodes()) {
      throw new IllegalStateException("Instances: expected " + (before + r.fragments().instanceNodes()) + " nodes, found " + instNodes.size());
    }
    if (simNodes.size() != beforeSims + r.fragments().simulationNodes()) {
      throw new IllegalStateException("Simulations: expected " + (beforeSims + r.fragments().simulationNodes()) + " nodes, found " + simNodes.size());
    }
    Set<String> simulatedTargets = new HashSet<>();
    for (Element node : simNodes.values()) {
      for (Element ref : references(node)) {
        String target = ref.getTextContent().trim();
        if ("ns=2;i=4002".equals(ref.getAttribute("ReferenceType"))) {
          String local = "ns=1;" + target.substring("ns=3;".length());
          if (!target.startsWith("ns=3;") || !instNodes.containsKey(local)) {
            throw new IllegalStateException("Simulation " + node.getAttribute("NodeId") + " points to a missing node " + target);
          }
          if (!simulatedTargets.add(local)) {
            throw new IllegalStateException("Two simulations for " + local);
          }
        } else if (target.startsWith("ns=1;") && !simNodes.containsKey(target)) {
          throw new IllegalStateException("Simulations: " + node.getAttribute("NodeId") + " refers to a missing node " + target);
        }
      }
    }
    for (Map.Entry<String, Element> e : instNodes.entrySet()) {
      if (!e.getKey().startsWith("ns=1;s=DeviceSet") && !isOurs(e.getKey())) {
        continue;
      }
      for (Element ref : references(e.getValue())) {
        String target = ref.getTextContent().trim();
        if (target.startsWith("ns=1;") && !instNodes.containsKey(target)) {
          throw new IllegalStateException("Instances: " + e.getKey() + " refers to a missing node " + target);
        }
      }
    }
  }

  static boolean isOurs(String nodeId) {
    for (Device d : DEVICES) {
      if (nodeId.equals("ns=1;s=" + d.name()) || nodeId.startsWith("ns=1;s=" + d.name() + "/")) {
        return true;
      }
    }
    return false;
  }

  static Document parse(String xml) {
    try {
      DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
      f.setNamespaceAware(true);
      f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      return f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException("Not well-formed XML: " + e.getMessage(), e);
    }
  }

  static Map<String, Element> nodes(Document doc) {
    Map<String, Element> nodes = new LinkedHashMap<>();
    NodeList children = doc.getDocumentElement().getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      if (children.item(i) instanceof Element el && el.hasAttribute("NodeId")) {
        if (nodes.put(el.getAttribute("NodeId"), el) != null) {
          throw new IllegalStateException("Duplicate NodeId " + el.getAttribute("NodeId"));
        }
      }
    }
    return nodes;
  }

  static List<Element> references(Element node) {
    List<Element> refs = new ArrayList<>();
    NodeList list = node.getElementsByTagNameNS("*", "Reference");
    for (int i = 0; i < list.getLength(); i++) {
      refs.add((Element) list.item(i));
    }
    return refs;
  }

  static String setPort(String serverSettings, int port) {
    String result = serverSettings.replaceFirst("<opcTcpPort>\\d+</opcTcpPort>", "<opcTcpPort>" + port + "</opcTcpPort>");
    if (result.equals(serverSettings) && !serverSettings.contains("<opcTcpPort>" + port + "</opcTcpPort>")) {
      throw new IllegalStateException("No <opcTcpPort> in serverSettings.xml");
    }
    return result;
  }

  // ---------------------------------------------------------------- simconf folder

  static Path find(Path dir, java.util.function.Predicate<String> kind, String what) throws IOException {
    List<Path> found = new ArrayList<>();
    try (Stream<Path> files = Files.list(dir)) {
      for (Path p : files.filter(p -> p.getFileName().toString().endsWith(".NodeSet2.xml")).toList()) {
        if (kind.test(Files.readString(p, StandardCharsets.UTF_8))) {
          found.add(p);
        }
      }
    }
    if (found.size() != 1) {
      throw new IllegalStateException("Expected one " + what + " NodeSet in " + dir + ", found " + found);
    }
    return found.get(0);
  }

  static void dir(Path simconf, Integer port) throws IOException {
    Path instances = find(simconf.resolve("instances"), ProsysDiGen::isInstances, "instances");
    Path simulations = find(simconf.resolve("simulations"), ProsysDiGen::isSimulations, "simulations");
    Path project = simconf.resolve("simconf.xml");
    long ticks = ticks(Files.exists(project) ? Files.readString(project, StandardCharsets.UTF_8) : null);
    Result r = apply(Files.readString(instances, StandardCharsets.UTF_8), Files.readString(simulations, StandardCharsets.UTF_8), ticks);
    String settings = null;
    Path settingsFile = simconf.resolve("serverSettings.xml");
    if (port != null) {
      settings = setPort(Files.readString(settingsFile, StandardCharsets.UTF_8), port);
    }
    write(instances, r.instances());
    write(simulations, r.simulations());
    if (settings != null) {
      write(settingsFile, settings);
    }
    report(simconf.toString(), r.fragments(), port);
  }

  static final Pattern INTERVAL = Pattern.compile("<simulationInterval>\\s*(\\d+)\\s*</simulationInterval>");

  /** Simulation ticks since 1970 (see Sim.anchored), from the interval in simconf.xml (default 1000 ms). */
  static long ticks(String projectSettings) {
    long intervalMs = 1000;
    if (projectSettings != null) {
      Matcher m = INTERVAL.matcher(projectSettings);
      if (m.find()) {
        intervalMs = Long.parseLong(m.group(1));
      }
    }
    if (intervalMs <= 0) {
      throw new IllegalStateException("Invalid simulationInterval " + intervalMs);
    }
    return System.currentTimeMillis() / intervalMs;
  }

  static void write(Path file, String content) throws IOException {
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    Files.writeString(tmp, content, StandardCharsets.UTF_8);
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  // ---------------------------------------------------------------- project archive

  static String entryName(ZipEntry e) {
    return e.getName().replace('\\', '/');
  }

  static void zip(Path in, Path out, Integer port) throws IOException {
    Map<String, byte[]> replaced = new LinkedHashMap<>();
    Fragments fragments;
    Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
    try (ZipFile zip = new ZipFile(in.toFile(), StandardCharsets.UTF_8)) {
      String instName = null;
      String simName = null;
      String instXml = null;
      String simXml = null;
      String settingsName = null;
      String settings = null;
      String projectSettings = null;
      for (ZipEntry e : zip.stream().toList()) {
        String name = entryName(e);
        if (e.isDirectory()) {
          continue;
        }
        if (name.endsWith(".NodeSet2.xml")) {
          String xml = read(zip, e);
          if (name.startsWith("simconf/instances/") && isInstances(xml)) {
            if (instName != null) {
              throw new IllegalStateException("Two instances NodeSets in " + in);
            }
            instName = e.getName();
            instXml = xml;
          } else if (name.startsWith("simconf/simulations/") && isSimulations(xml)) {
            if (simName != null) {
              throw new IllegalStateException("Two simulations NodeSets in " + in);
            }
            simName = e.getName();
            simXml = xml;
          }
        } else if (name.equals("simconf/serverSettings.xml")) {
          settingsName = e.getName();
          settings = read(zip, e);
        } else if (name.equals("simconf/simconf.xml")) {
          projectSettings = read(zip, e);
        }
      }
      if (instName == null || simName == null) {
        throw new IllegalStateException("No instances/simulations NodeSet in " + in);
      }
      Result r = apply(instXml, simXml, ticks(projectSettings));
      fragments = r.fragments();
      replaced.put(instName, r.instances().getBytes(StandardCharsets.UTF_8));
      replaced.put(simName, r.simulations().getBytes(StandardCharsets.UTF_8));
      if (port != null) {
        if (settingsName == null) {
          throw new IllegalStateException("No simconf/serverSettings.xml in " + in);
        }
        replaced.put(settingsName, setPort(settings, port).getBytes(StandardCharsets.UTF_8));
      }

      try (OutputStream os = Files.newOutputStream(tmp); ZipOutputStream zos = new ZipOutputStream(os, StandardCharsets.UTF_8)) {
        for (ZipEntry e : zip.stream().toList()) {
          ZipEntry copy = new ZipEntry(e.getName());
          copy.setTime(e.getTime());
          zos.putNextEntry(copy);
          if (!e.isDirectory()) {
            byte[] data = replaced.containsKey(e.getName()) ? replaced.get(e.getName()) : zip.getInputStream(e).readAllBytes();
            zos.write(data);
          }
          zos.closeEntry();
        }
      }
      // Check the new archive before it replaces anything.
      try (ZipFile check = new ZipFile(tmp.toFile(), StandardCharsets.UTF_8)) {
        if (check.size() != zip.size()) {
          throw new IllegalStateException("The new archive has " + check.size() + " entries, the old one " + zip.size());
        }
        for (Map.Entry<String, byte[]> e : replaced.entrySet()) {
          byte[] data = check.getInputStream(check.getEntry(e.getKey())).readAllBytes();
          if (!java.util.Arrays.equals(data, e.getValue())) {
            throw new IllegalStateException("The new archive does not hold the new " + e.getKey());
          }
        }
      }
    } catch (IOException | RuntimeException e) {
      Files.deleteIfExists(tmp);
      throw e;
    }
    // Only now is the old archive closed, so it can be replaced even when out is in.
    Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    report(out.toString(), fragments, port);
  }

  static String read(ZipFile zip, ZipEntry e) throws IOException {
    try (InputStream is = zip.getInputStream(e)) {
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      is.transferTo(bos);
      return bos.toString(StandardCharsets.UTF_8);
    }
  }

  static void check(Path target) throws IOException {
    String inst;
    if (Files.isDirectory(target)) {
      inst = Files.readString(find(target.resolve("instances"), ProsysDiGen::isInstances, "instances"), StandardCharsets.UTF_8);
    } else {
      try (ZipFile zip = new ZipFile(target.toFile(), StandardCharsets.UTF_8)) {
        inst = null;
        for (ZipEntry e : zip.stream().toList()) {
          if (!e.isDirectory() && entryName(e).startsWith("simconf/instances/")) {
            String xml = read(zip, e);
            if (isInstances(xml)) {
              inst = xml;
            }
          }
        }
        if (inst == null) {
          throw new IllegalStateException("No instances NodeSet in " + target);
        }
      }
    }
    System.out.println(target + ": DeviceSet " + (hasDeviceSet(inst) ? "present" : "absent"));
  }

  static void report(String where, Fragments f, Integer port) {
    System.out.printf("%s: added DeviceSet with %d devices (%d nodes, %d simulated variables, %d simulation nodes)%s%n",
        where, f.devices(), f.instanceNodes(), f.simulatedVariables(), f.simulationNodes(),
        port == null ? "" : ", OPC UA port " + port);
  }

  public static void main(String[] args) throws Exception {
    List<String> a = new ArrayList<>(List.of(args));
    Integer port = null;
    int p = a.indexOf("--port");
    if (p >= 0) {
      port = Integer.valueOf(a.get(p + 1));
      a.remove(p + 1);
      a.remove(p);
    }
    try {
      switch (a.isEmpty() ? "" : a.get(0)) {
        case "dir" -> dir(Path.of(a.get(1)), port);
        case "zip" -> zip(Path.of(a.get(1)), Path.of(a.get(2)), port);
        case "check" -> check(Path.of(a.get(1)));
        default -> {
          System.err.println("Usage: dir <simconf> [--port N] | zip <in.uasim> <out.uasim> [--port N] | check <simconf|.uasim>");
          System.exit(2);
        }
      }
    } catch (AlreadyThere e) {
      System.out.println(e.getMessage());
      System.exit(3);
    } catch (IllegalStateException e) {
      System.err.println("ERROR: " + e.getMessage() + " (nothing written)");
      System.exit(1);
    }
  }
}
