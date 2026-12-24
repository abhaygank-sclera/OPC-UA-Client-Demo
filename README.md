# OPC UA Sensor Client (Spring Boot + Eclipse Milo 1.x)

A demo **OPC UA client** that connects to a server, **discovers every node of the address space**
(all NodeClasses, with their attributes and references), **monitors the readable variables you
choose** (onboarded in VDMS; `opcua.subscription.monitor: all` subscribes to every one) and
serves it all through a **REST API**, **Server-Sent Events** and a
**desktop-style client UI** (address space tree, Data Access View, Attributes, References, log).
The repository also contains a **demo OPC UA server** (simulator) with a BACnet-like address
space. The client works unchanged against a real server such as the Prosys Simulation Server or a
Kepware BACnet gateway: only configuration changes.

Discovery, interpretation and monitoring are separate steps: the crawl records every node it
reaches; attributes and values keep their DataType, StatusCode, timestamps, ValueRank and
ArrayDimensions (structures are decoded, never dropped); and which variables are monitored is
configuration (`include-all-variables`, `live-values-only`, `max-monitored-items`), not something
that limits what is discovered.

```
opcua-demo/
├── pom.xml                  parent (Java 21, Spring Boot 3.5, Milo 1.1.8)
├── demo-server/             OPC UA simulator (plain Spring Boot app, no web)
├── opcua-client/            the client: connection, discovery, subscription, handlers, REST/SSE, UI
├── mock-vdms/               a stand-in VDMS: folder onboarding, MySQL tables (own parent: Spring Boot 3.2.2; see its README)
├── docs/AUTO-DISCOVERY.md   how added/removed nodes are picked up at runtime
├── docs/HOW-IT-WORKS.md     the runtime logic: connection, discovery, NodeId changes, devices, filtering
├── docs/DEVICE-DETECTION.md what the standards say about devices, and how the client detects them
├── docs/LIVE-STREAM.md      how the Devices page gets its values in real time
├── docs/PROJECT-STRUCTURE.md what every folder and file is for
├── security/                runtime only, git-ignored: certificates, keystores, PKI folders
├── data/                    runtime only, git-ignored: discovery cache, remembered connection
├── Dockerfile, docker-compose.yml
└── mvnw, mvnw.cmd           Maven wrapper
```

---

## 1. Quick start

Prerequisites: **JDK 21**. Maven is provided by the wrapper.

```bash
./mvnw clean verify          # builds the three modules, runs unit + integration tests (~3 min)
                             # Windows: mvnw.cmd clean verify

# terminal 1 - demo server on opc.tcp://0.0.0.0:4840/demo
java -jar demo-server/target/demo-server-1.0.0-SNAPSHOT-exec.jar

# terminal 2 - client on http://localhost:8080 (None / anonymous)
java -jar opcua-client/target/opcua-client-1.0.0-SNAPSHOT.jar --spring.profiles.active=local
```

Start both from the repository root: `./security` and `./data` are resolved against the working
directory. (`./mvnw -pl demo-server spring-boot:run` works too; the plugin runs it in the
repository root.)

Open **http://localhost:8080**: a workbench laid out like a desktop OPC UA client (an original
design, no third-party assets):

* **menu bar and toolbar**: Connect, Disconnect, Certificates, Discover, Refresh, Read, Copy NodeId,
  Show in tree, connection state;
* **Connect dialog** (Connect in the toolbar or the Server menu, or double-click the server in the
  Project panel): enter any endpoint URL, press **Get endpoints** to list what the server offers
  (click one to take over its security policy and mode), choose Anonymous or user name and
  password, and connect. No restart is needed; see [Connecting to another server](#connecting-to-another-server-from-the-web-page);
* **Certificates** (toolbar, Server menu, Server Diagnostics): this client's certificate (download
  it for the server's trust list), and the rejected and trusted server certificates with Trust,
  Delete and Remove trust. When the client rejects a server certificate, a **Certificate
  validation** prompt shows it and trusts it with one click; see
  [section 6](#6-secure-mode-and-certificate-trust);
* **Project** panel (server, endpoint, security, identity) and the **Address Space** tree, loaded
  lazily from Root with an icon per NodeClass; monitored variables carry a green dot. Arrow-key
  navigation and a context menu (Read value, Show in Data Access View, Copy NodeId, Refresh
  children);
* **Data Access View**: every monitored item with Server, Node Id, Display Name, Value, Datatype,
  Source and Server Timestamp and Statuscode, updated live from SSE; changed values flash. Sort by
  any column, filter, resize columns (double-click a header edge to reset);
* **Node Inventory**: every discovered node, with NodeClass chips, browse path, reference and
  TypeDefinition;
* **Server Diagnostics**: session (including whether the server certificate is trusted),
  subscription (requested and revised), discovery, NamespaceArray and endpoints;
* **Attributes** (all attributes of the node's NodeClass, the Value group updating live) and
  **References** (forward and inverse) of the selected node;
* **Log** window (level and text filter) and a status bar (connection, monitored items, changes
  per second, last discovery, stream). Light and dark theme; panel sizes are remembered.

Against the demo server every readable variable is monitored (set `include-all-variables: false`
to keep only the six sensors); Humidity and CO2 turn **BAD (Bad_CommunicationError)** for 10 s
every minute. API docs: http://localhost:8080/swagger-ui.html.

**Client view: http://localhost:8080/client.html** shows the same connection from the client's side:

* session details: endpoint, security, identity, session id, reconnects, last error;
* the subscription parameters the client **requested** next to what the server **revised**, with what each one means in seconds;
* when the last Publish response arrived, against the stale threshold;
* data changes per second by quality, plus all readings by quality since start;
* every MonitoredItem with its revised sampling interval and queue size, value, quality, change count and a sparkline;
* click an item for its value chart, metadata, the last readings with server-to-client latency, and a one-off Read;
* the endpoints the server offers, with the one in use marked;
* the NamespaceArray, the last discovery run, and the client's own log (INFO and above), live.

**Devices: http://localhost:8080/devices.html** shows only the devices, without folders,
configuration and server internals:

* every device the client found (by OPC UA device markers such as DI's DeviceSet, nameplate data
  or a vendor type, otherwise the nearest Object above its variables that is not a folder;
  section 4), with its path, type, the rule that found it ("found by", hover for why) and how many
  values, properties and parts it has;
* as a **tree**: only the top-level devices are listed; a device made of other devices (a boiler
  with its controllers, pipes and drum) shows them as **Parts** when it is opened, and each part
  opens the same way, down to the transmitters;
* an opened device shows an **info bar** (name, type, "found by", path and its **properties**, e.g.
  the nameplate: Manufacturer, Model, SerialNumber; Online/Offline and **Read now** on the right),
  its object's attributes on request, and its **values as round tiles**: icon, value with unit,
  name, quality, data type and age; the ring is blue for numbers, orange for true/false and grey
  for text or other values, yellow or red when the quality is uncertain or bad;
* while a device is open, all its values stream live: the page has its own per-sensor handler for
  the devices it shows, and values discovery did not choose are monitored on demand until it is
  closed (section 12, [docs/LIVE-STREAM.md](docs/LIVE-STREAM.md)); only values the server will not
  let the client monitor are read every 5 s.
  **Read now** reads at once; click a tile for all its attributes;
* the filter also finds parts: their parents open on the way to them. The page follows the
  system's light or dark setting.

**What is monitored is chosen in VDMS.** By default (`opcua.subscription.monitor: claimed`) the
client discovers everything but monitors only the variables someone asked for: those onboarded in
VDMS, and a device open on the Devices page. The mock VDMS ([mock-vdms/README.md](mock-vdms/README.md),
http://127.0.0.1:9090) is the page for it:

* **A configuration is one asset**: a device of an OPC UA server (its endpoint URL), with all its
  parts: `Boiler #1` with `CCX001`, `FCX001`, `DrumX001/LIX001`, `PipeX001/FTX001`, … (the devices
  of section 4: the outermost one, and every device below it as a part). Each part is an
  `opcua_asset` with its own variables. Folders of values that belong to no device are listed on
  their own. The main page lists the assets (filtered by server URL when there are several); a click
  opens the asset's own page. "Onboard Asset" starts from the client's server; "Connect & find
  assets" connects the client only when the server, the security or the user differ. The client has
  one connection: configurations of the other servers are Offline until it is back there.
* **The asset list is sorted:** devices first, then those the server says nothing about. Test data,
  memory buffers and nameplates are in a closed group, with the reason; "Show as device" and "Hide"
  overrule that for good.
* **Onboard variables:** the asset's variables, grouped by part, with current value, unit, EU
  range, data type and access. The chosen ones become active `opcua_asset_attributes`; VDMS pushes
  them, and the client adds just those MonitoredItems to its one subscription and sends their
  readings to VDMS.
* **Dials** show the values VDMS stored, each labelled with its part (`LIX001`, then the variable,
  `Output`). A click opens that part only: its device details in columns (type, part of,
  manufacturer, model, serial number, as far as the server gives them) and each of its onboarded
  variables with its live value. A variable there shows its metadata, writes a writable one through
  the client (`POST /api/vdms/write`) or removes it from onboarding (its item is deleted).
* Configurations made from a folder before devices were listed keep working: the folder is their
  only part.
* Every configuration on the client's server is served at once, over its one session; one on
  another server is Offline until the client is back there.

**Docker** (the client only, on port 8080):

```bash
docker compose up --build
CLIENT_PROFILE=secure docker compose up --build      # Basic256Sha256 + SignAndEncrypt + opcuser
```

Docker Compose runs only the client. Set `OPCUA_ENDPOINT_URL` in `.env` to the server to use, such
as Prosys. Without it, the client connects to the demo server on this machine
(`opc.tcp://host.docker.internal:4840/demo`): start that first with `java -jar`, as in terminal 1
above.

`./security` and `./data` are mounted into the container, so certificates and trust decisions
survive restarts. In secure mode the first start fails until the server certificate is trusted.
The web page asks you to trust it (**Certificate validation** prompt, or **Server → Certificates…**),
and the running client connects at once (section 6). For a throw-away demo you can instead start
with `OPCUA_TRUST_ALL_SERVER_CERTS=true`.

| Profile | File | Security | Identity |
|---|---|---|---|
| *(default)* | `application.yml` | None / None | anonymous |
| `local` | `application-local.yml` | None / None | anonymous, DEBUG logging |
| `secure` | `application-secure.yml` | Basic256Sha256 / SignAndEncrypt | `opcuser` / `opcpass` (override with `OPCUA_USERNAME` / `OPCUA_PASSWORD`) |

Every property can be set as an environment variable, e.g. `OPCUA_ENDPOINT_URL`,
`OPCUA_DISCOVERY_BROWSE_ROOTS`, `OPCUA_SUBSCRIPTION_PUBLISHING_INTERVAL_MS`.

---

## 2. Architecture

```mermaid
flowchart LR
  subgraph Server["OPC UA server (demo-server or Kepware)"]
    AS[(Address space)]
  end

  subgraph Client["opcua-client (Spring Boot)"]
    CM["OpcUaConnectionManager<br/>GetEndpoints, endpoint selection,<br/>secure channel, session, backoff"]
    SEC["ClientSecurity + ServerTrustStore<br/>client cert, PKI trusted/issuer/rejected"]
    DS["SensorDiscoveryService<br/>crawl + detection rules"]
    NODES["NodeRegistry<br/>every discovered node"]
    ATTR["NodeAttributeReader<br/>attributes, references, values"]
    REG["SensorRegistry<br/>monitored variables"]
    CACHE[("data/discovered-sensors.json")]
    SUB["SensorSubscriptionService<br/>1 subscription, 1 item per sensor"]
    STORE["ReadingStore<br/>latest + ring buffer"]
    SSE["SseBroadcaster"]
    API["REST controllers"]
    HEALTH["Health + Micrometer"]
    HD["HandlerDispatcher<br/>per-sensor handlers"]
    LIVE["DeviceService + DeviceLiveService<br/>devices, one live stream per page"]
    UI["index.html (client workbench)<br/>+ client.html (vanilla JS)"]
    DUI["devices.html (vanilla JS)"]
  end

  CM -- "OPC UA binary over TCP" --- AS
  SEC --> CM
  CM -- "session activated (event)" --> DS
  CM -- "session activated (event)" --> SUB
  DS -- "Browse / BrowseNext / Read" --> CM
  DS --> NODES
  DS --> REG
  DS <--> CACHE
  REG -- "SensorsChangedEvent" --> SUB
  SUB -- "Publish responses" --> STORE
  SUB -- "SensorReadingEvent" --> SSE
  SUB -- "SensorReadingEvent" --> HD
  HD -- "readings of the devices a page shows" --> LIVE
  NODES --> LIVE
  LIVE -- "acquire / release (on demand)" --> REG
  ATTR -- "Read / Browse" --> CM
  API --> NODES & ATTR & REG & STORE & CM & SUB & SEC & LIVE
  SSE -- "text/event-stream /api/stream" --> UI
  LIVE -- "text/event-stream /api/devices/live" --> DUI
  API -- JSON --> UI
  API -- JSON --> DUI
  HEALTH --> CM & SUB
```

Threads: Milo calls back on its own threads, which must never block. Every callback only enqueues
work:

| Thread | Work |
|---|---|
| `opcua-connection` | connect attempts, backoff, session state transitions |
| `opcua-discovery` | startup discovery run (API runs use the HTTP thread) |
| `opcua-subscription-control` | create/recreate subscription, add/remove MonitoredItems (serial) |
| `opcua-data` | DataValue → `SensorReading`, store, metrics, Spring event |
| `opcua-subscription-watchdog` | stale check |
| `opcua-type-trees` | reads the server's ObjectType, VariableType and DataType trees once per session; nobody waits for them without a limit |
| `opcua-dynamic-codecs` | builds the decoders for the server's own structure types; nobody waits, values are shown undecoded until it is done |
| `sse-broadcast` | writes to SSE clients (bounded queue; a slow browser never slows the data path) |
| `opcua-handlers` | matches sensors to handlers after each sensor change, and their devices every 30 s (section 12) |
| `handler-<name>` | one per forwarding handler: batches its buffer and POSTs it, retries with backoff |
| `devices-live` | writes to the Devices pages' live streams (bounded queue; a slow page never slows the data path) |

### Connection sequence

```mermaid
sequenceDiagram
  autonumber
  participant C as OpcUaConnectionManager
  participant S as OPC UA server
  C->>S: GetEndpoints (unsecured discovery)
  S-->>C: EndpointDescriptions (policy, mode, token types, server certificate)
  Note over C: select endpoint matching policy + mode + identity type<br/>(or fail, listing what the server offers)<br/>optionally rewrite host:port of the endpoint URL
  C->>S: OpenSecureChannel (client certificate, signed/encrypted)
  Note over C,S: both sides validate the other's certificate against their trust lists
  C->>S: CreateSession
  C->>S: ActivateSession (Anonymous or UserName token, encrypted with the server certificate)
  C->>S: Read NamespaceArray (i=2255)
  C->>S: CreateSubscription, CreateMonitoredItems (batches of 500)
  C->>S: Browse / BrowseNext / Read (discovery, in parallel)
  loop every publishing interval
    C->>S: Publish
    S-->>C: data change notifications or keep-alive
  end
  Note over C,S: connection lost: Milo reconnects, re-activates the session<br/>or creates a new one and calls TransferSubscriptions.<br/>Transfer failed / Bad_Timeout: the client recreates the subscription.
  C->>S: DeleteSubscriptions, CloseSession (on shutdown)
```

Before the first successful connect the client retries with exponential back-off (1 s, 2 s, 4 s ...
up to 30 s; `opcua.reconnect.*`). After that Milo's session state machine reconnects on its own;
the client only observes it (`SessionActivityListener`). `GET /api/connection` reports `CONNECTING`,
`CONNECTED`, `RECONNECTING` or `DISCONNECTED`.

NodeIds are always stored and exposed in the **expanded form with the namespace URI**,
e.g. `nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/SupplyTemp`. Namespace *indexes* can
change when a server restarts; URIs do not. Namespace 0 nodes stay short (`i=85`).

### Connecting to another server from the web page

`opcua.endpoint-url` (in Docker: `OPCUA_ENDPOINT_URL` in `.env`) is only the **default**. The
**Connect** dialog of the web page switches the running client to any other server:

1. Enter the endpoint URL, e.g. `opc.tcp://ABHAYGAN-K:53530/OPCUA/SimulationServer`. The client
   application opens the connection, not the browser: in Docker, `localhost` is the container, so
   use the machine name (listed in `extra_hosts`) or `host.docker.internal`.
2. **Get endpoints** calls GetEndpoints on that URL and lists the offered endpoints (security
   policy, mode, level, user token types). Click one to take over its policy and mode; the dialog
   warns when no endpoint matches the chosen policy, mode and identity.
3. Choose **Anonymous** or **User name and password**, then **Connect**.

The client closes the current session (the server deletes its subscription with it), connects
to the new target with the usual sequence, and logs it. For **another server**, the sensors and
nodes of the old one are dropped (or replaced by the sensor cache, if the cache belongs to the new
server), a crawl that still runs against the old server is discarded, and the startup discovery
runs on the new server's first session. The Data Access View, address space tree and inventory
follow automatically. If only security or the user changed, the new session counts as a
reconnect: the sensors stay and a rescan checks for differences.

The choice is remembered in `opcua.connection-file` (`./data/connection.json`), **without the
password**, and used after a restart instead of `endpoint-url`. A remembered user name target
needs its password again (the client stays disconnected and says so), unless it is the configured
`opcua.identity.username`. **Use configured default** in the dialog (`POST /api/connection/reset`)
goes back to `endpoint-url` and deletes the file; **Disconnect** closes the session until the next
connect or restart.

Secure endpoints (Sign, SignAndEncrypt) need certificate trust on both sides, as in
[section 6](#6-secure-mode-and-certificate-trust). The REST API has no authentication: wherever
untrusted users can reach the web port, set `opcua.allow-endpoint-change=false` and
`opcua.allow-trust-list-change=false`. The Connect dialog then shows the settings read-only, the
Certificates dialog cannot change the trust list, and the changing endpoints answer 403.

---

## 3. The demo server

| | |
|---|---|
| Endpoint | `opc.tcp://0.0.0.0:4840/demo` (advertised for the local hostname and `localhost`; set `demo.hostnames`) |
| Security | None/None, Basic256Sha256/Sign, Basic256Sha256/SignAndEncrypt |
| Identity | Anonymous, UserName `opcuser` / `opcpass` (`demo.users`) |
| Certificate | self-signed, generated on first start in `security/server/demo-server.pfx` |
| Client trust | `demo.auto-trust-clients=true` trusts every client certificate (logged as a **DEMO MODE** warning, not for production) |
| Namespace | `urn:demo:opcua:sensors` (ns=2; `demo.extra-namespaces` registers URIs before it, which moves it to ns=3, ... to test a namespace index change) |
| DI devices | `demo.di-devices=true` adds devices modelled after the OPC UA Devices specification (DI), in its namespace: `DeviceSet` with `DemoPump` (a DeviceType subtype) and `DemoValve`, and `Utilities/Meter7` with a nameplate interface. Off by default, so the tests' address space stays as shown below |

```
Objects
├── BACnet
│   ├── Device_1001 ──Organizes──▶ Favorites            (creates a cycle)
│   │   └── AHU1
│   │       ├── SupplyTemp   AnalogItemType, Double, °C, EURange 0..50     sensor
│   │       ├── ReturnTemp   AnalogItemType, Double, °C                    sensor
│   │       ├── FanStatus    TwoStateDiscreteType, Boolean                 sensor
│   │       └── Setpoint     BaseDataVariableType, writable                NOT a sensor
│   └── Device_1002
│       └── Zone3
│           ├── Humidity     AnalogItemType, %RH                           sensor
│           └── CO2          AnalogItemType, ppm                           sensor
├── Plant/Line2/Boiler/Sensors/TT-101
│       └── Value            BaseDataVariableType + EngineeringUnits only  sensor
├── Config
│   ├── PollRate             Int32                                         NOT a sensor
│   └── SiteName             String                                        NOT a sensor
└── Favorites ──Organizes──▶ SupplyTemp, Humidity, BACnet
```

Simulation (`demo.simulation.*`): temperatures follow a sine wave plus noise, updated every
500 ms; humidity and CO2 drift slowly; FanStatus toggles every 30 s; every 60 s the Device_1002
values (Humidity, CO2) are `Bad_CommunicationError` for 10 s. Every update sets the
SourceTimestamp.

---

## 4. Discovery

Discovery is a breadth-first crawl from `opcua.discovery.browse-roots` (default `i=85`, the
Objects folder):

* Browse **forward HierarchicalReferences including subtypes** (Organizes, HasComponent,
  HasProperty, ...), **all NodeClasses** (Object, Variable, Method, ObjectType, VariableType,
  ReferenceType, DataType, View), all result fields.
* **Every node reached is recorded** in the `NodeRegistry` with its NodeClass, BrowseName,
  DisplayName, shortest browse path, parent, the reference that led to it and its TypeDefinition
  (`GET /api/nodes`). Properties are recorded too, but not browsed further.
* Continuation points are followed with **BrowseNext** until each node's list is complete. If the
  server runs out of continuation points (`Bad_NoContinuationPoints`), the node is browsed again on
  its own.
* A **visited set** guarantees each node is expanded once, so cycles (Favorites → BACnet →
  Device_1001 → Favorites) terminate. A node reached through several parents is listed **once**
  with **all its paths** (SupplyTemp: `Objects/Favorites/SupplyTemp` and
  `Objects/BACnet/Device_1001/AHU1/SupplyTemp`). BFS order makes the first path the shortest one.
* Not followed from the Objects folder: `Server` (i=2253, the server's own diagnostics), `Types`
  and `Views`, and all of namespace 0 except the Objects folder when `skip-namespace-zero=true`.
  Depth is limited by `max-depth`. These parts can still be browsed in the tree and read with
  `GET /api/nodes/{nodeId}`; to put them in the inventory as well, add them to `browse-roots`
  (e.g. `["i=85", "i=86"]`) and set `skip-namespace-zero: false`.
* **Skipped by type** (`exclude-types`): an Object of type ServerType, AliasNameCategoryType,
  BaseEventType (events, conditions, alarms) or StateMachineType, or of a subtype of one, is
  skipped with everything below it, in any namespace. This also covers Server and Aliases.
  A vendor's own infrastructure is not covered: Prosys' `Objects/ServerControl` is discovered and
  its 8 variables are monitored (it is only kept off the Devices page, see [Devices](#devices)). List such
  Objects in `exclude-paths` to skip them here too.
* **Properties are never monitored.** HasProperty children are read as metadata of their parent
  (EngineeringUnits, EURange). A PropertyType variable reached through another reference (a
  DI-style `Identification` folder that Organizes the nameplate) is listed, but not monitored.

Discovery and monitoring are separate: the rules below only decide which **Variables** get a
MonitoredItem; they never decide what is discovered. Variables are classified after the crawl
(attributes and properties are read in batches of `read-batch-size`). The first matching rule
wins and is recorded as `detectionReason`:

| # | Rule | Example |
|---|---|---|
| 1 | TypeDefinition is, or is a subtype of, `AnalogItemType`, `AnalogUnitType`, `TwoStateDiscreteType`, `MultiStateDiscreteType` or `DataItemType` (the type tree is read from the server, so vendor subtypes count) | `TypeDefinition is AnalogItemType` |
| 2 | Has an `EngineeringUnits` or `EURange` property | `Has an EngineeringUnits property` |
| 3 | *Optional, off by default* (`fallback.enabled`): numeric or boolean, readable, BrowseName matches `fallback.name-pattern` | `Fallback: numeric, readable, name matches '...'` |
| 4 | *On by default* (`include-all-variables`): **any** readable variable, whatever its name, type or DataType. Set it to `false` to monitor only rules 1–3. | `Readable variable (string), include-all-variables` |

A variable none of these rules chose can still be monitored while a Devices page shows its device;
it then has the rule `ON_DEMAND` (section 12).

At most `subscription.max-monitored-items` (default 10000) variables get a MonitoredItem, those
monitored on demand first, then the discovered ones in browse-path order. The rest stay in the
inventory, show `monitoring.status=LIMIT_REACHED`, are counted in `/api/connection`
(`subscription.notMonitoredBeyondLimit`) and logged as a warning whenever their number changes.

**Only sensor values** (`live-values-only`, off by default). This filter applies on top of all
four rules. A variable is kept only if its value is a **number or boolean, single or a 1-D
array, whose value, status or source timestamp changes**. If the declared DataType is generic
(or the ValueRank is an array), the value actually read decides. An array is shown as one sensor
with the whole array. A new variable is watched for up to `live-value-window` (5 s); later
rescans check static ones again, and a variable found live stays. Combined with
`include-all-variables`, this finds every sensor value wherever it is and drops static
configuration and test data. On the Prosys Simulation Server it keeps about 10 of 416 variables
(without it, 413 are monitored: every readable one). The
reason then ends in `; live value`. Details are in
[docs/AUTO-DISCOVERY.md](docs/AUTO-DISCOVERY.md#33-only-sensor-values-the-live-value-filter).

Collected per monitored variable: NodeId, BrowseName, DisplayName, all paths, DataType (name and
id), value kind, TypeDefinition, EngineeringUnits (display name, description, UNECE unit id,
namespace), EURange, AccessLevel, Description and the detection rule. Every other attribute of
any node is read on demand (`GET /api/nodes/{nodeId}`).

**Values keep their type.** Readings carry the StatusCode (name and hex), source and server
timestamps and the DataType. Arrays become JSON arrays, matrices nested arrays. Structures
(`ExtensionObject`) are decoded with the server's own type definitions (the DataTypeDefinition
read by Milo's dynamic codec) and become `{"@type": "...", "Field": ...}`; a structure that cannot
be decoded is kept as `{"@encodingId", "@encoding", "@body"}` (base64) instead of being dropped.

The result is written to `data/discovered-sensors.json`. On startup the cache is loaded first,
so the subscription starts at once. A new crawl runs when the first session becomes active if
`run-on-startup=true` (or no usable cache exists), and on `POST /api/discovery/run`. A rerun adds
and removes MonitoredItems as needed. The cache is ignored if it was written for another endpoint
URL.

**Keeping up with the server.** Nodes added or deleted while the client runs are picked up
without a restart. Three triggers start a rescan:

* a periodic rescan every `rescan-interval` (default 30 s);
* a model change event (`GeneralModelChangeEvent`) from the server. The client watches for these
  with an event MonitoredItem on the Server object, and the rescan follows about 1 s later;
* a reconnect: about 1 s after every session re-activation, because the server may have changed
  (or restarted) while the client was away and model change events sent meanwhile are lost.

A rescan that finds nothing new changes nothing and logs only at DEBUG. Otherwise only the
difference is applied: new MonitoredItems are created, deleted ones removed, and every other
item keeps running. Browsers get an SSE `sensors` event with `added`, `removed` and `changed`.
Subtrees can be skipped with `exclude-paths` globs (`Objects/ComplianceNodes`, `**/Alarms`).
Design, threading, configuration and a step-by-step check are in
**[docs/AUTO-DISCOVERY.md](docs/AUTO-DISCOVERY.md)**.

### Devices

OPC UA's core specification has no "device" flag, but companion specifications and common
modelling give markers. `GET /api/devices` and the Devices page (`DeviceClassifier`,
`DeviceIndex`) use them, strongest first, and show for each device the rule that found it
(`detectedBy`) and what it found (`detectedReason`):

| Rule | A device is an Object that … | On Prosys |
|---|---|---|
| `CONFIGURED` | matches `opcua.devices.paths` or `opcua.devices.types` (folders allowed) | – |
| `DI_TYPE` | has DI ComponentType or a subtype as type (DeviceType, vendor device types) | – |
| `ENTRY_POINT` | is a direct child of DI's `DeviceSet` or Machinery's `Machines`, or of an Object named so below Objects | Chiller-1, AirCompressor-1, MainMeter, Water Pump |
| `NAMEPLATE_INTERFACE` | implements a DI or Machinery nameplate interface (HasInterface) | – |
| `IDENTIFICATION` | has an `Identification` group holding properties | – |
| `NAMEPLATE_PROPERTIES` | has properties with nameplate names (Manufacturer, SerialNumber, AssetId, …) | – |
| `VENDOR_TYPE` | has a type from a vendor namespace and owns variables, or has devices among its parts (HasComponent), like a boiler made of controllers | MyDevice (`MyDeviceType`) |
| `REPEATED_LAYOUT` | holds the same variables, at the same paths, as a sibling (at least 2), where no rule above found a device: a gateway's `Channel1/Meter1` and `Meter2` with the same tags | – |
| `STRUCTURE` | is the nearest Object above variables that no device above claims, not a folder | Pump1 |

1. A node below a Variable is metadata of that variable (EngineeringUnits, EURange, TrueState,
   Prosys' simulation settings) and belongs to no device.
2. For every other Variable, its parents are searched upwards over **all** of them, not only the
   shortest path, up to the nearest device. **Folders** (FolderType and subtypes), the groups
   **ParameterSet**, **MethodSet**, **SignalSet** and **Identification**, and plain Objects on the
   way are parts of that device: a Prosys device owns `ParameterSet/CHWFlowRate`, Pump1 owns
   `Motor/RPM` through the Motor folder, Water Pump would own `Parameter/Power` through a plain
   `Parameter` object. SupplyTemp belongs to AHU1 although discovery met it below `Favorites` first.
3. **Alarms, conditions and state machines** (subtypes of BaseEventType and StateMachineType) and
   paths in `opcua.devices.exclude-paths` (default: `Objects/ServerControl`, Prosys' simulation
   controls) are never devices, and nothing inside them belongs to one. Discovery already skips
   alarms, conditions and state machines by type (`opcua.discovery.exclude-types`). It does not
   skip `devices.exclude-paths`: ServerControl's variables are still discovered and monitored. Add
   the path to `opcua.discovery.exclude-paths` as well to drop them everywhere.
4. A device inside another one is listed on its own, with `parentDevice` (shown as "part of …").

A device's members are split into **properties** (PropertyType or HasProperty; nameplate ones are
marked), **values** and **methods** (listed, not called). Variables below folders only
(Config/PollRate, Prosys' Simulation folder) belong to no device; the list counts them as
`variablesOutsideDevices`, and they stay on the other pages. On the demo server the devices are
AHU1, Zone3 and TT-101, all `STRUCTURE` (Device_1001 owns no variable itself); with
`demo.di-devices=true` it also has DI devices for the other rules (section 3).

`opcua.devices.detection: structure` (or `OPCUA_DEVICES_DETECTION=structure`) switches back to the
structure rule alone, the grouping the client had before these rules; single rules can be switched
off in `opcua.devices.rules`.

The server's ObjectTypeTree is read once per session on a background thread, and requests wait
for it only during its first 3 s (it is read many types per request, in a few seconds on a remote
server, but a slow or overloaded one can take longer). Until it has arrived, folders, alarms and state machines are recognised by
type name only (`...FolderType`, DI's `FunctionalGroupType`, `...EventType`, `...ConditionType`,
`...AlarmType`, `...StateMachineType`): the list says `typeTreeLoaded: false`, and the Devices page
asks again every 5 s until the full rule applies. Value reads use the DataTypeTree the same way.
Server-specific structures are decoded with Milo's dynamic codecs, which are built from the
DataTypeTree on a background thread and never waited for: until they are ready, such a value is
shown undecoded (encoding id and raw body), and a later value is decoded.
Discovery waits at most 15 s for the ObjectType, VariableType and DataType trees together; without
them it runs with the standard types, and the next rescan uses the trees once they are read
([docs/HOW-IT-WORKS.md](docs/HOW-IT-WORKS.md), section 3.6).

What the OPC UA standards define for telling devices, their properties and their variables apart
(core Part 3, DI's `DeviceSet`, Machinery's `Machines`, nameplate interfaces), how the rules follow
from them, and their limits are in [docs/DEVICE-DETECTION.md](docs/DEVICE-DETECTION.md); how
detection fits into the rest of the client is in [docs/HOW-IT-WORKS.md](docs/HOW-IT-WORKS.md).

**Server restarts and changed NodeIds.**

* **Namespace index changes** (`ns=3` becomes `ns=5`) need nothing. NodeIds are kept with their
  namespace URI (`nsu=...;i=1001`) in the registry, the cache file, the API and the UI. The
  NamespaceArray is read again on every session activation, before any MonitoredItem is created,
  so each NodeId resolves to the server's current index. The client logs which URIs moved.
* **Restart detection.** On every activation the client reads `ServerStatus.StartTime`. If it
  changed (or is unknown and a new session was needed), or the NamespaceArray changed, it drops
  Milo's cached DataType, VariableType and ObjectType trees and structure codecs, and reads them
  again on next use. `GET /api/connection` shows `serverStartTime`.
* **Subscription.** A restarted server cannot transfer the old subscription, so it is created again
  with all items (section 5).
* **Rescan on reconnect.** About 1 s after every reconnect the address space is rescanned,
  whatever `rescan-interval` is. A node whose **identifier** changed (`i=1001` becomes `i=1050`)
  then gets a MonitoredItem under its new NodeId, and the item for the old one, which failed
  with `Bad_NodeIdUnknown`, is removed. The client identifies nodes by NodeId, so this is reported
  as one node removed and one added; the old node's reading history is not carried over.
  `changeDetection.reconnectRescans` in `GET /api/discovery` counts these rescans.
* **The web page** reloads the address space tree when the session changes, keeping open folders
  and the selection where those nodes still exist.

---

## 5. Configuration

```yaml
opcua:
  endpoint-url: opc.tcp://localhost:4840/demo
  security-policy: None            # None | Basic256Sha256 | Aes128_Sha256_RsaOaep | Aes256_Sha256_RsaPss | ...
  security-mode: None              # None | Sign | SignAndEncrypt  (None exactly when the policy is None)
  application-name: SensorDemoClient
  application-uri: urn:demo:sensor-client   # must equal the URI in the client certificate SAN
  security-dir: ./security/client
  keystore-password: changeit
  trust-all-server-certs: false    # true only for experiments (logs a warning per certificate)
  rewrite-endpoint-url: true       # connect to host:port of endpoint-url, not the advertised host
  request-timeout-ms: 10000
  session-timeout-ms: 120000
  identity: { type: anonymous, username: , password: }   # type: anonymous | username
  allow-endpoint-change: true      # the Connect dialog may point the client at another server
  allow-trust-list-change: true    # the Certificates dialog may trust/untrust server certificates
  connection-file: ./data/connection.json  # the server chosen there, remembered without password
  reconnect: { initial-delay-ms: 1000, max-delay-ms: 30000 }
  discovery:
    browse-roots: ["i=85"]
    max-depth: 15
    skip-namespace-zero: true
    run-on-startup: true
    cache-file: ./data/discovered-sensors.json
    max-references-per-node: 1000  # requestedMaxReferencesPerNode of Browse (0 = server decides)
    browse-batch-size: 50          # nodes per Browse request
    read-batch-size: 500           # attributes per Read request
    fallback: { enabled: false, name-pattern: "(?i)temp|humid|co2|pressure|flow|level|pv|value" }
    include-all-variables: true    # monitor every readable variable (rule 4); false: rules 1-3 only
    exclude-paths: []              # browse-path globs to skip: * one segment, ** any depth, ? one char
    exclude-types: ["i=2004", "i=23456", "i=2041", "i=2299"]  # Server, Aliases, events/alarms, state machines (+ subtypes); [] = off
    rescan-interval: 30s           # crawl again this often to follow added/removed nodes (0 = off)
    watch-model-changes: true      # also rescan right after a model change event from the server
    live-values-only: false        # true: keep only numeric/boolean variables whose value is updating
    live-value-window: 5s          # how long a newly found variable is watched for a change
  subscription: ...                # see below
  devices:
    detection: standard            # standard: the rules of section 4; structure: nearest non-folder Object only
    exclude-paths: [Objects/ServerControl]  # Objects that are never devices, with everything below them
    paths: []                      # rule CONFIGURED: device paths, folders allowed, e.g. ["Objects/Channel1/*"]
    types: []                      # rule CONFIGURED: device types with subtypes, e.g. ["PumpType"]
    rules: [CONFIGURED, DI_TYPE, ENTRY_POINT, NAMEPLATE_INTERFACE, IDENTIFICATION, NAMEPLATE_PROPERTIES, VENDOR_TYPE, REPEATED_LAYOUT, STRUCTURE]
```

All properties are validated at startup (`@Validated` records). An invalid combination, such as
`security-mode: None` with `Basic256Sha256` or `identity.type: username` without a password,
stops the application with a clear message. `toString()` masks passwords, so the configuration
can be logged.

### Subscription parameters

| Property | Default | Meaning |
|---|---|---|
| `publishing-interval-ms` | 1000 | How often the server sends a NotificationMessage with the changes collected since the last one. The server may revise it (logged as "requested/revised"). |
| `max-keep-alive-count` | 10 | After this many publishing intervals **without** changes the server sends an empty keep-alive message, so the client knows the subscription is alive (10 × 1 s = 10 s). |
| `lifetime-count` | 30 | After this many publishing intervals **without a Publish request** from the client the server deletes the subscription (30 s here). Must be ≥ 3 × `max-keep-alive-count`. It is what lets a subscription survive a short network outage. |
| `max-notifications-per-publish` | 0 | Maximum number of values per NotificationMessage (0 = no limit). The rest follows in the next message. |
| `priority` | 0 | Relative priority among subscriptions of one session (0-255). Irrelevant with a single subscription. |
| `sampling-interval-ms` | 500 | How often the server samples each item's source. 0 means as fast as possible or event-based. Gateways often revise it to their poll or scan rate; the revised value is logged per item and shown in `monitoring.revisedSamplingIntervalMs`. |
| `queue-size` | 1 | How many changes the server keeps per item between two publishes. 1 = only the latest value. Use more if every sample matters. |
| `discard-oldest` | true | When the queue overflows: drop the oldest (true) or the newest (false) value. |
| `trigger` | StatusValue | What counts as a change: `Status`, `StatusValue` or `StatusValueTimestamp` (also report a new SourceTimestamp with an unchanged value). |
| `deadband-type` | Absolute | `None`, `Absolute` (change must exceed `deadband-value` in engineering units) or `Percent` (of the EURange). Applied to **numeric** sensors only. Percent is requested only for sensors with an EURange; others get no deadband. If the server rejects the filter, the item is created again without one. |
| `deadband-value` | 0.1 | See above. 0-100 for Percent. |
| `batch-size` | 500 | Maximum MonitoredItems per CreateMonitoredItems call. Milo also honours the server's `MaxMonitoredItemsPerCall` operation limit. |
| `max-monitored-items` | 10000 | Upper bound on MonitoredItems. Variables monitored on demand by a Devices page come first. Variables beyond it are discovered and listed but not monitored (`LIMIT_REACHED`). |
| `history-size` | 500 | Readings kept per sensor in memory (`/history`). |
| `stale-check-interval-ms` | 2000 | How often the stale check runs. The subscription is **stale** when neither data nor keep-alive arrived for `publishing interval × max keep-alive count × 2` (revised values; 20 s by default). |
| `monitor` | `claimed` in `application.yml` (`OPCUA_SUBSCRIPTION_MONITOR`); `all` when unset | Which variables get a MonitoredItem. `all`: every variable discovery found (up to `max-monitored-items`). `claimed`: only those asked for, the variables onboarded in VDMS (its configurations' active points) and the variables of a device open on the Devices page; the others are still discovered and listed, with `monitoring.status=NOT_SELECTED`. Either way there is one subscription; items are added and deleted in it. |

Every created item logs its revised sampling interval and queue size. Failed items are logged with
their StatusCode and listed with `monitoring.status=FAILED` and `monitoring.error` in
`/api/sensors`.

**After a reconnect** the client relies on Milo: if the old session could be re-activated, the
subscription simply continues (missed messages are republished). If Milo had to create a new
session, it calls **TransferSubscriptions**. If the transfer fails (e.g. the server restarted:
`Bad_SubscriptionIdInvalid`) or the subscription expired (`Bad_Timeout`), the client creates a new
subscription with all items and logs which case happened.

---

## 6. Secure mode and certificate trust

With `Sign` or `SignAndEncrypt`, both applications authenticate each other with their
**application instance certificates**:

* The client generates `security/client/client-keystore.pfx` on first start: a self-signed RSA 2048
  certificate, valid 5 years. Its SubjectAltName contains `opcua.application-uri` and the local
  hostnames and IP addresses. A copy is written to `security/client/client-certificate.der` for
  import into servers.
* The client PKI (`security/client/pki`) has the folders `trusted/certs`, `trusted/crl`,
  `issuer/certs`, `issuer/crl` and `rejected/certs`. They are watched, so changes apply without a
  restart.

### What the client checks

Every server certificate goes through Milo's `DefaultClientCertificateValidator`:

* **Trust**: the certificate, or the CA that issued it, must be in the trust list. An unknown
  certificate fails with `Bad_SecurityChecksFailed` (with a known but untrusted CA:
  `Bad_CertificateUntrusted`), and the whole chain the server sent is put in `rejected/certs`.
* **ApplicationUri**: the URI in the certificate's SubjectAltName must equal the server's
  ApplicationUri (`Bad_CertificateUriInvalid`, also for a trusted certificate).
* For CA-issued certificates also validity, key usage and revocation (CRLs in the `crl` folders).
  A mismatching host name and an expired trusted self-signed certificate are only logged as
  warnings (Milo's default checks).

A failure is reported in `GET /api/connection` as `rejectedServerCertificate`: the certificate,
the reason (StatusCode), a hint, and `canTrust`, which is true when trusting the certificate fixes
the failure. It stays until a session is activated, the server is changed, or the certificate is
trusted.

### Trusting a server certificate

* **Web page** (`index.html`): after a rejection the **Certificate validation** prompt opens with
  the certificate's name, Application URI, host names, validity and SHA-1 thumbprint. Compare the
  thumbprint with the one the server shows (Prosys: Certificates tab; demo server: its log), then
  click **Trust server certificate**. The client connects at once, without waiting for the next
  back-off step. **Not now** closes the prompt for this certificate in this browser tab.
* **Server → Certificates…** (also in the toolbar and in Server Diagnostics) lists this client's
  certificate (with **Download certificate (.der)** for the server's trust list), the rejected
  server certificates (**Trust**, **Delete**), the trusted ones (**Remove trust**: back to
  rejected; an open session stays, the next new connection is refused) and the CA certificates of
  the issuer list. A click on a row shows all details.
* **REST**: `POST /api/certificates/trust` with `{"thumbprint": "..."}` (section 8).
* **By hand**: move the file from `security/client/pki/rejected/certs` to
  `security/client/pki/trusted/certs`. The watcher picks it up, and the next retry connects.

For a certificate issued by a CA, **Trust** also puts the CA certificates of the chain the server
sent into `issuer/certs`. If the server does not send its CA, the prompt cannot trust it
(`canTrust=false`): put the CA certificate into `issuer/certs` (or `trusted/certs`, to trust
everything that CA issues) first.

### First secure connection to the demo server

```bash
java -jar demo-server/target/demo-server-1.0.0-SNAPSHOT-exec.jar
java -jar opcua-client/target/opcua-client-1.0.0-SNAPSHOT.jar --spring.profiles.active=secure
```

1. **Server trusts the client**: the demo server does it automatically
   (`demo.auto-trust-clients=true`) and logs a `DEMO MODE` warning. With `false`, the client
   certificate lands in `security/server/pki/rejected/certs`; move it to
   `security/server/pki/trusted/certs`.
2. **Client trusts the server**: the first attempt fails with `Bad_SecurityChecksFailed` and the
   client logs:

   ```
   WARN  ClientSecurity : Server certificate 'CN=OPC UA Demo Sensor Server,...' [SHA-1 3b73...] was rejected by this client (Bad_SecurityChecksFailed). This client does not trust the server certificate. Compare its SHA-1 thumbprint with the one the server shows, then trust it: Server > Certificates... in the web UI, POST /api/certificates/trust, or move the file from ...\pki\rejected\certs to ...\pki\trusted\certs ...
   WARN  OpcUaConnectionManager : Connection attempt 1 to opc.tcp://localhost:4840/demo failed: Bad_SecurityChecksFailed. Retrying in 1000 ms.
   ```

   Open `http://localhost:8080/`: the **Certificate validation** prompt shows the server
   certificate. Compare the thumbprint with the server's log (or `serverCertificateThumbprint` in
   `GET /api/endpoints`) and click **Trust server certificate**. Without the browser:

   ```bash
   curl -s localhost:8080/api/connection | grep -o '"thumbprint":"[0-9a-f]*"' | head -1
   curl -s -X POST localhost:8080/api/certificates/trust -H 'Content-Type: application/json' \
        -d '{"thumbprint":"3b73d3f69c160c9b37c3881eaa29acfb3c027aa9"}'
   ```

   The client connects at once. No restart is needed. The integration test
   `SecureUsernameConnectionIT` automates this step.

`trust-all-server-certs: true` skips step 2 and warns once per certificate. Use it only for
experiments.

### Secure connection to Prosys OPC UA Simulation Server

1. **Connect…** → `opc.tcp://<machine>:53530/OPCUA/SimulationServer`, **Get endpoints**, pick
   `Basic256Sha256` / `SignAndEncrypt` (or `Sign`), identity as configured in Prosys.
2. Both sides must trust each other; the first attempts fail until they do, in either order:
   * **Prosys trusts the client**: in Prosys' **Certificates** tab, select the rejected
     `SensorDemoClient` certificate and trust it (its thumbprint is in **Server → Certificates…**,
     where **Download certificate (.der)** also gives you the file).
   * **The client trusts Prosys**: the **Certificate validation** prompt opens; compare the
     thumbprint with the one in Prosys' Certificates tab and click **Trust server certificate**.

---

## 7. Connecting to Kepware (BACnet gateway)

KEPServerEX exposes its channels, devices and tags through its OPC UA server (default
`opc.tcp://<host>:49320`). Check the actual endpoint URL and the enabled policies in the
**OPC UA Configuration Manager → Server Endpoints**.

```yaml
# application-kepware.yml (example)
opcua:
  endpoint-url: opc.tcp://kepware-host:49320
  security-policy: Basic256Sha256
  security-mode: SignAndEncrypt
  identity:
    type: username                 # or anonymous, if "Allow anonymous login" is enabled in Kepware
    username: ${OPCUA_USERNAME}
    password: ${OPCUA_PASSWORD}
  discovery:
    browse-roots: ["ns=2;s=BACnet"]   # narrow to the BACnet channel (see below)
    fallback:
      enabled: true                # see "No sensors found" below
```

1. Start the client once. Kepware rejects the unknown certificate (`Bad_SecurityChecksFailed`). In
   the **OPC UA Configuration Manager → Trusted Clients**, select `SensorDemoClient` and click
   **Trust**. Alternatively import `security/client/client-certificate.der`.
2. Trust Kepware's certificate on the client: the **Certificate validation** prompt of the web
   page, **Server → Certificates…**, or by hand from `security/client/pki/rejected/certs` to
   `security/client/pki/trusted/certs` (section 6).
3. User name logins are checked against Kepware's user management. Anonymous access is a project
   property (*OPC UA → Allow anonymous login*).
4. Kepware advertises the endpoint with its machine name. `rewrite-endpoint-url: true` (default)
   connects to the host and port from `endpoint-url` instead, which helps with Docker, NAT and
   unresolvable hostnames.

**Narrowing `browse-roots`.** Crawling all of Kepware also visits `_System`, `_Statistics`,
`_Hints` and every other channel. Use the tree on the web page or `GET /api/browse` to find the
NodeId of the BACnet channel or of individual devices, and list them:

```bash
curl -s "localhost:8080/api/browse?nodeId=i=85"                     # top level
curl -s "localhost:8080/api/browse?nodeId=ns%3D2%3Bs%3DBACnet"     # one channel
```

```yaml
browse-roots: ["ns=2;s=BACnet.Device_1001", "ns=2;s=BACnet.Device_1002"]
```

Roots may be given as `ns=` or `nsu=` NodeIds; the stored sensor ids always use `nsu=`. Reduce
`max-depth` for big projects, and keep `skip-namespace-zero: true`.

**Sensor detection on Kepware.** Many Kepware versions expose tags as plain variables
(`BaseDataVariableType`) without EngineeringUnits or EURange properties. Then rules 1 and 2 find
nothing, and the name heuristic (rule 3) is needed: `fallback.enabled: true`, with a
`name-pattern` matching your tag names (BACnet `Present_Value` matches `value`). Check
`detectionReason` in `/api/sensors` and tighten the pattern if configuration tags slip through.
Also consider `sampling-interval-ms` close to the device scan rate; Kepware revises it, as the log
shows.

---

## 8. REST API

All JSON. NodeIds in paths must be **URL-encoded**
(`nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/SupplyTemp` →
`nsu%3Durn%3Ademo%3Aopcua%3Asensors%3Bs%3DBACnet%2FDevice_1001%2FAHU1%2FSupplyTemp`); the
`ns=<index>;...` form is accepted too.

| Method | Path | |
|---|---|---|
| GET | `/api/connection` | state, endpoint, target (`configuredEndpointUrl`, `targetSource`: configuration or web UI, `defaultEndpointUrl`), security, session, NamespaceArray, server start time (`serverStartTime`), `rejectedServerCertificate` (set while the client does not accept the server certificate; see section 6), subscription (requested and revised) |
| GET | `/api/endpoints?refresh=false&url=` | endpoints from GetEndpoints (`refresh=true` calls the server again); with `url=opc.tcp://...` those of any other server, as the Connect dialog lists them |
| POST | `/api/connection/connect` | connect to another server or with other settings: `{"endpointUrl", "securityPolicy", "securityMode", "identityType", "username", "password"}` (identityType `anonymous` or `username`); 202, progress in `/api/connection`; 400 for an invalid combination, 403 if `allow-endpoint-change=false` |
| POST | `/api/connection/disconnect` | close the session and stay disconnected until the next connect or restart |
| POST | `/api/connection/reset` | connect to the configured `endpoint-url` again and forget the remembered server |
| POST | `/api/discovery/run` | crawl again; returns the summary and the updated subscription |
| GET | `/api/discovery` | last summary, where the sensors came from (cache or discovery), `changeDetection` (rescan schedule, model change events) |
| GET | `/api/nodes?nodeClass=&q=&monitored=&limit=1000` | the **node inventory**: every discovered node (any NodeClass) with path, parent (`parentNodeIds`: all of them when it is reachable on several paths), reference, TypeDefinition (name and `typeDefinitionId`) and whether it is monitored; `total`, `matched` and counts `byClass` |
| GET | `/api/devices` | the **devices** (section 4): NodeId, name, path, type, number of `values`, `monitored` values and `properties`; `variablesOutsideDevices` counts the variables of no device; `typeTreeLoaded` is false while devices are still told apart by type names (server type definitions not read yet) |
| GET | `/api/devices/{nodeId}` | one device: its object's attributes, its `properties` and data `values`, each with unit, range, access level, monitoring state and a value read fresh in one batched Read (`readError` and the last monitored values when the read fails, e.g. while disconnected); 404 for a node that is no device |
| GET | `/api/devices/{nodeId}/values` | fresh values of all of a device's variables in one batched Read (maxAge 0), by NodeId; 503 when not connected |
| GET | `/api/devices/live` | SSE for one Devices page (section 12): `hello` with the session id, then `reading` (only the watched devices' variables), `connection`, `sensors`, `keepalive`; 503 when 20 pages are open |
| PUT | `/api/devices/live/{session}` | `{"devices": [nodeIds]}`: the devices this page shows. Their data variables stream to it; those discovery did not choose are monitored while it shows them. Returns `devices`, `unknownDevices`, `variables`, `monitoredOnDemand`, `notMonitored` (NodeId → reason); 404 for a closed session |
| GET | `/api/nodes/{nodeId}` | **all attributes** of the node's NodeClass (one Read, maxAge 0), formatted (AccessLevel flags, ValueRank names, DataType name and id, DataTypeDefinition fields), plus the value, where discovery found it and its MonitoredItem state. Works for any node, discovered or not; 404 if the server does not know it. |
| GET | `/api/nodes/{nodeId}/references` | forward **and** inverse references, with reference type, target NodeClass and TypeDefinition names |
| GET | `/api/nodes/{nodeId}/value` | fresh Read of Value with DataType, StatusCode and both timestamps |
| GET | `/api/sensors` | all monitored variables with metadata, latest reading, MonitoredItem state |
| GET | `/api/sensors/{nodeId}` | one monitored variable |
| GET | `/api/sensors/{nodeId}/value` | **fresh Read** of the Value attribute (maxAge 0), same as `/api/nodes/{nodeId}/value`. Any readable node works. |
| GET | `/api/sensors/{nodeId}/history?limit=100` | readings received by the subscription, newest first |
| GET | `/api/browse?nodeId=i=85` | one level of the address space (for the tree) |
| GET | `/api/client-log?limit=200` | the client's recent log lines (INFO and above, Milo warnings), oldest first; at most 500 kept |
| GET | `/api/certificates` | the client certificate, the `trusted`, `issuers` and `rejected` server certificates (thumbprint, names, validity, Application URI, host names), `pendingRejection` (the server certificate rejected at the last attempt), `trustAllServerCerts`, `changesAllowed` and the PKI folders |
| GET | `/api/certificates/client` | the client certificate as a DER file (`application/pkix-cert`), to import into a server's trust list |
| POST | `/api/certificates/trust` | trust a rejected server certificate: `{"thumbprint": "<SHA-1, 40 hex digits>"}` (JSON only; 415 otherwise); CA certificates of its chain go to the issuer list; a waiting connection attempt runs at once. 400 invalid thumbprint, 404 unknown, 403 if `allow-trust-list-change=false` |
| DELETE | `/api/certificates/trusted/{thumbprint}` | remove a server certificate from the trust list (it moves back to `rejected`; an open session stays) |
| DELETE | `/api/certificates/rejected/{thumbprint}` | delete a rejected certificate (the next attempt to that server rejects it again) |
| GET | `/api/stream` | SSE: `snapshot`, `reading`, `connection` (also after every failed connection attempt), `sensors` (only when the set changed: `added`, `removed`, `changed`, `trigger`), `log`, `keepalive` (every 15 s) |
| GET | `/api/handlers` | the per-sensor handlers (section 12): target, header names, matched sensors, sent, dropped, buffered, failed attempts, last success and error |
| POST | `/api/vdms/connection` | VDMS has the client serve one of its configurations (`opcua_configuration`: one device of a server, with its parts): `configurationId`, `vdmsId`, `endpointUrl`, `securityPolicyUri`, `messageSecurityMode`, `userTokenType` (Anonymous or UserName), `username`, `password`, `dataUrl`. Several configurations are served at once over the one connection. Connects only when the client is not connected to that server; a push never changes the session's security or sign-in. Held in memory only |
| GET | `/api/vdms/connection` | health for VDMS's `is_connected`: the session state and the configurations served (none after a restart: VDMS pushes again), each with `onServer`, `activePoints` and its handler's counters |
| DELETE | `/api/vdms/connection?configurationId=` | stop serving the configuration (all of them without the parameter): its handler and claim go; the connection stays. An unknown configuration counts as success |
| GET | `/api/vdms/devices` | what VDMS can onboard: every device with no device above it, with `parts` (itself included), the number of `variables` of all its parts, up to 4 `names` (of its parts, or of its variables when it has no other part), `path`, `displayName`, `typeDefinition`, `detectedBy`; and the folders of values that belong to no device (`device: false`). Each with whether it holds the values of a device: `category` (`DEVICE`, `SYSTEM`, `METADATA` or `UNKNOWN`) with `rule`, `reason` and `evidence`, from its folders (docs/DEVICE-DETECTION.md, section 8). Empty until the first discovery run ends. `typesPending: true` while the server's ObjectTypeTree is still being read: a pipe or drum that is only a folder still counts as a part, so VDMS waits before it lists or stores them (false when the tree cannot be read) |
| GET | `/api/vdms/device?nodeId=` | one device with its parts, the device first: each part as an asset with its own variables as points (`nodeId`, `namespaceUri`, `browsePath` (the full path, through the part), `name`, `dataType`, `unit`, `node_info` with AccessLevel as a number, `stateLabels` such as `{"true": "Running"}`, `definition`, and `nameplate: true` for a property that only describes the device), `parentNodeId` (the part it is in, null for the device), and the current `values` of all of them. `typesPending` as in the list. A part's `node_info` describes it as a device: the nameplate as `deviceInfo`, and `device` with `name`, `type`, `path`, `partOf` and `assetId` (null without a device, missing when it could not be worked out). An Object that is no device is one part with the Variables directly under it (a configuration made from a folder). 404 for an unknown node, 400 for one that is not an Object or holds no variables |
| GET | `/api/vdms/assets` | onboarding data for the whole server: assets (devices, or the parent node of points without one) with their points, each with `nodeId`, `namespaceUri`, `browsePath`, `name` and the edge schema's `node_info` (AccessLevel as a number, EventNotifier as a Boolean, BrowseName without the namespace index, the device nameplate as `deviceInfo`) |
| PUT | `/api/vdms/points` | one configuration's active points: `{"configurationId": "...", "nodeIds": [...]}`. Their readings, and only theirs, are POSTed to its `dataUrl` by a handler named `vdms:<configurationId>` with headers `X-Configuration-Id` and `X-Vdms-Id` (batches as in section 12; the current values first). The points are claimed (owner `vdms:<configurationId>`), so they are monitored in `claimed` mode, while the client is on the configuration's server. Answers `accepted`, `unknown` and `notMonitored` (NodeId → StatusCode). 409 if the configuration is not served |
| POST | `/api/vdms/write` | `{"configurationId", "nodeId", "value"}`: write an active point of that configuration. The value (text or JSON scalar) is converted to the variable's built-in type (Boolean, integers, Float, Double, String, DateTime, LocalizedText; arrays are refused). Answers `{nodeId, dataType, value, statusCode, good}`: `good=false` with the server's StatusCode, e.g. `Bad_NotWritable`. 409 if not served, 400 for a point that is not active or a value that does not fit |
| GET | `/actuator/health`, `/actuator/metrics/...` | see section 9 |

Errors use one format, with the OPC UA StatusCode when there is one:

```json
{"timestamp":"2026-12-07T09:27:21.194Z","status":502,"error":"Bad Gateway",
 "message":"Read of nsu=...;s=X failed: Bad_SessionClosed - ...","path":"/api/sensors/.../value",
 "opcUaStatus":{"name":"Bad_SessionClosed","hex":"0x80260000"}}
```

`400` invalid NodeId · `404` unknown sensor · `409` discovery already running · `502` OPC UA
service failed · `503` not connected.

### Examples

Real responses from the demo server, shortened.

```bash
curl -s localhost:8080/api/connection
```
```json
{"state":"CONNECTED","configuredEndpointUrl":"opc.tcp://localhost:4840/demo","endpointUrl":"opc.tcp://localhost:4840/demo",
 "securityPolicy":"None","securityMode":"None","identityType":"ANONYMOUS","username":null,
 "applicationUri":"urn:demo:sensor-client","sessionId":"ns=1;s=Session:fc665203-...","sessionName":"SensorDemoClient@host",
 "connectedSince":"2026-12-07T09:15:03.508Z","reconnects":0,"lastError":null,"nextRetryAt":null,
 "namespaceArray":["http://opcfoundation.org/UA/","urn:demo:opcua:server","urn:demo:opcua:sensors"],
 "subscription":{"subscriptionId":1,"requestedPublishingIntervalMs":1000.0,"revisedPublishingIntervalMs":1000.0,
   "requestedLifetimeCount":30,"revisedLifetimeCount":30,"requestedMaxKeepAliveCount":10,"revisedMaxKeepAliveCount":10,
   "maxNotificationsPerPublish":0,"samplingIntervalMs":500.0,"queueSize":1,"discardOldest":true,"trigger":"StatusValue",
   "deadbandType":"Absolute","deadbandValue":0.1,"monitoredItems":6,"failedItems":0,"createdAt":"2026-12-07T09:15:03.566Z",
   "lastKeepAliveAt":null,"lastNotificationAt":"2026-12-07T09:15:13.604Z","stale":false,"staleThresholdMs":20000,
   "recreations":0,"transfers":0,"notificationsReceived":30}}
```

```bash
curl -s localhost:8080/api/endpoints
```
```json
[{"endpointUrl":"opc.tcp://localhost:4840/demo","securityPolicy":"None","securityPolicyUri":"http://opcfoundation.org/UA/SecurityPolicy#None",
  "securityMode":"None","securityLevel":32,"userTokenTypes":["Anonymous","UserName"],
  "transportProfileUri":"http://opcfoundation.org/UA-Profile/Transport/uatcp-uasc-uabinary",
  "serverCertificateThumbprint":"3b73d3f69c160c9b37c3881eaa29acfb3c027aa9"},
 {"endpointUrl":"opc.tcp://localhost:4840/demo","securityPolicy":"Basic256Sha256","securityMode":"SignAndEncrypt","securityLevel":136, "...":"..."}]
```

```bash
curl -s -X POST localhost:8080/api/discovery/run
```
```json
{"summary":{"trigger":"api","startedAt":"2026-12-07T09:27:20.855Z","durationMs":13,"browseRoots":["i=85"],
  "nodesBrowsed":22,"referencesSeen":39,"variablesSeen":9,"sensorsFound":6,"duplicateReferences":4,"skippedNodes":3,
  "truncatedAtMaxDepth":0,"maxDepthReached":6,"browseCalls":7,"browseNextCalls":0,"sensorsAdded":0,"sensorsRemoved":0,"errors":[]},
 "subscription":{"subscriptionId":1,"monitoredItems":6,"failedItems":0, "...":"..."}}
```

```bash
curl -s "localhost:8080/api/sensors/nsu%3Durn%3Ademo%3Aopcua%3Asensors%3Bs%3DBACnet%2FDevice_1001%2FAHU1%2FSupplyTemp"
```
```json
{"nodeId":"nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/SupplyTemp","browseName":"SupplyTemp","displayName":"SupplyTemp",
 "paths":["Objects/Favorites/SupplyTemp","Objects/BACnet/Device_1001/AHU1/SupplyTemp"],
 "dataType":"Double","dataTypeId":"i=11","valueKind":"NUMERIC","typeDefinition":"AnalogItemType","typeDefinitionId":"i=2368",
 "engineeringUnits":{"displayName":"°C","description":"degree Celsius","unitId":4408652,"namespaceUri":"http://www.opcfoundation.org/UA/units/un/cefact"},
 "euRange":{"low":0.0,"high":50.0},"accessLevel":["CurrentRead"],"description":"Supply air temperature",
 "detectionRule":"TYPE_DEFINITION","detectionReason":"TypeDefinition is AnalogItemType",
 "latest":{"nodeId":"nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/SupplyTemp","displayName":"SupplyTemp",
   "value":19.200379899848738,"dataType":"Double","statusCode":{"name":"Good","hex":"0x00000000"},"quality":"GOOD",
   "sourceTimestamp":"2026-12-07T09:15:13.183Z","serverTimestamp":"2026-12-07T09:15:13.183Z",
   "receivedAt":"2026-12-07T09:15:13.604Z","engineeringUnits":"°C"},
 "monitoring":{"status":"MONITORED","revisedSamplingIntervalMs":500.0,"revisedQueueSize":1,
   "filter":"trigger StatusValue, Absolute deadband 0.1","error":null}}
```

During a communication-error window (Humidity):

```json
"latest":{"value":null,"statusCode":{"name":"Bad_CommunicationError","hex":"0x80050000"},"quality":"BAD", "...":"..."}
```

```bash
curl -s "localhost:8080/api/sensors/nsu%3Durn%3Ademo%3Aopcua%3Asensors%3Bs%3DBACnet%2FDevice_1001%2FAHU1%2FSupplyTemp/value"
```
```json
{"nodeId":"nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/SupplyTemp","value":19.249120885035563,"dataType":"Double",
 "statusCode":{"name":"Good","hex":"0x00000000"},"quality":"GOOD",
 "sourceTimestamp":"2026-12-07T09:15:13.682Z","serverTimestamp":"2026-12-07T09:15:14.069Z"}
```

```bash
curl -s "localhost:8080/api/sensors/nsu%3Durn%3Ademo%3Aopcua%3Asensors%3Bs%3DBACnet%2FDevice_1001%2FAHU1%2FSupplyTemp/history?limit=2"
curl -s "localhost:8080/api/browse?nodeId=nsu%3Durn%3Ademo%3Aopcua%3Asensors%3Bs%3DBACnet%2FDevice_1001%2FAHU1"
```
```json
[{"nodeId":"nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/SupplyTemp","browseName":"SupplyTemp","displayName":"SupplyTemp",
  "nodeClass":"Variable","referenceType":"HasComponent","typeDefinition":"AnalogItemType","hasChildren":true,"sensor":true},
 {"nodeId":"nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/Setpoint","browseName":"Setpoint","displayName":"Setpoint",
  "nodeClass":"Variable","referenceType":"HasComponent","typeDefinition":"BaseDataVariableType","hasChildren":false,"sensor":false}]
```

```bash
curl -N localhost:8080/api/stream
```
```
event:snapshot
data:{"connection":{...},"readings":[...]}

event:reading
data:{"nodeId":"nsu=urn:demo:opcua:sensors;s=BACnet/Device_1002/Zone3/CO2","value":619.24,"quality":"GOOD",...}
```

---

## 9. Health and metrics

`GET /actuator/health`, component `opcua`:

* **UP**: session active, subscription delivering data or keep-alives.
* **DOWN**: no active session (`CONNECTING`, `RECONNECTING`, `DISCONNECTED`), with `lastError`.
* **OUT_OF_SERVICE**: connected, but the subscription is **stale**.

Micrometer meters (`/actuator/metrics/<name>`): `opcua.notifications.received`,
`opcua.readings` (tag `quality=GOOD|UNCERTAIN|BAD`), `opcua.nodes.discovered`,
`opcua.sensors.discovered`, `opcua.reconnects`,
`opcua.monitored.items`, `opcua.connected`.

---

## 10. Troubleshooting

**`Bad_SecurityChecksFailed` / `Bad_CertificateUntrusted`.** One side does not trust the other's
certificate. Read the client log:

* `Server certificate ... was rejected by this client` (and `rejectedServerCertificate` in
  `GET /api/connection`): the **client** rejected the server. Trust it in the web page's prompt
  or **Server → Certificates…** (section 6).
* Otherwise the **server** rejected the client. Trust the client certificate there (download it
  from **Server → Certificates…** or `GET /api/certificates/client`): Prosys in its
  *Certificates* tab; Kepware via
  *OPC UA Configuration Manager → Trusted Clients → Trust*; the demo server via
  `security/server/pki/rejected/certs` → `trusted/certs` when `demo.auto-trust-clients=false`. The
  client logs a `HINT:` line saying which case applies.
* `Bad_CertificateUriInvalid`: `opcua.application-uri` differs from the URI in the client
  certificate. Delete `security/client/client-keystore.pfx` to regenerate it. (The server then sees
  a new certificate, which it must trust again.)
* `Bad_CertificateUriInvalid` in `rejectedServerCertificate` (`canTrust=false`): the *server's*
  certificate was issued for another ApplicationUri than the server reports. Trusting does not
  help; the server needs a matching certificate.
* `Bad_CertificateTimeInvalid`: the clocks differ, or a certificate has expired.
* A CA-issued server certificate that cannot be trusted from the prompt: the server does not send
  its CA certificate. Put it into `security/client/pki/issuer/certs`, then trust the server
  certificate.

**`Bad_IdentityTokenRejected` / `Bad_UserAccessDenied`.** The session was created but
ActivateSession refused the user: wrong user name or password, the user is unknown to the server,
or anonymous login is disabled (Kepware: project property *Allow anonymous login*). Check
`opcua.identity.*`. Passwords are never logged. `GET /api/endpoints` shows which token types each
endpoint accepts.

**`No endpoint matches ...` at startup.** The server offers no endpoint with the configured
policy, mode and identity token type. The error lists every endpoint the server offers; adjust
`security-policy`, `security-mode` or `identity.type`. The client does not retry this error,
because it is a configuration mistake. Also check that `security-mode: None` goes with
`security-policy: None`.

**Connected, but no sensors.**
* `GET /api/discovery`: `lastSummary.variablesSeen = 0` means the crawl saw no variables. Check
  `browse-roots` (do they exist? `GET /api/browse?nodeId=...`), `max-depth`, and whether the data
  lives in namespace 0 (`skip-namespace-zero`).
* Variables seen but none monitored: with `include-all-variables: false` the server exposes plain
  variables without AnalogItemType/DataItemType types or EngineeringUnits/EURange properties.
  Set `discovery.include-all-variables: true` (the default: every readable variable), or enable
  `discovery.fallback.enabled` and adjust `name-pattern`. Run the crawl again with
  `POST /api/discovery/run`. `GET /api/nodes` shows what was discovered either way.
* A variable added on the server does not appear: wait for `rescan-interval`, or check
  `changeDetection` in `GET /api/discovery`. Also check that the variable is readable, below a
  browse root, within `max-depth` and not under an `exclude-paths` pattern. With
  `include-all-variables: false`, it also has to match one of rules 1–3. With
  `live-values-only: true`, its value must be numeric or boolean and actually changing. The
  summary's `notLive` counts the variables left out for that reason.
* Too many variables (configuration, test data): set `live-values-only: true`, or use
  `exclude-paths`.
* `run-on-startup: false` with an old cache for another endpoint: the cache is ignored, so trigger
  discovery once via the API.

**Stale subscription** (health `OUT_OF_SERVICE`, `subscription.stale=true`, a
`Subscription ... is STALE` warning). Neither data nor keep-alives arrived for
`publishingInterval × maxKeepAliveCount × 2`. Possible causes: an overloaded server or gateway, a
network path that drops idle TCP traffic, or a server that revised the intervals (compare the
requested and revised values in `/api/connection`). If it persists the server will time the
subscription out (`Bad_Timeout`), and the client recreates it and logs the reason. Increase
`lifetime-count` for unstable links.

**Endpoint URL with an unreachable hostname** (`UnknownHostException`, `Bad_TcpEndpointUrlInvalid`).
Keep `rewrite-endpoint-url: true`, or fix the server's advertised hostname (`demo.hostnames` for
the demo server).

---

## 11. Tests

`./mvnw clean verify` runs:

* **Unit tests** (Surefire):
  * `SensorDetectorTest`: all rules, vendor subtypes, and the negatives Setpoint, PollRate and
    SiteName, with the fallback heuristic both on and off, and the include-all rule.
  * `BrowsePathPatternTest`: `exclude-paths` glob semantics (`*`, `**`, `?`, literals).
  * `SensorRegistryTest`: added/removed/changed diff, and no event for an unchanged rescan;
    on-demand variables are monitored while an owner needs them, survive rescans, come first for
    the item limit, and keep discovery's definition when discovery also chooses them.
  * `LiveValueFilterTest`: changing values kept and static ones dropped; generically typed
    numbers and number arrays judged by their value (static arrays compared by content); text,
    dates and matrices dropped; slow values and late values promoted by a later rescan; live
    sensors stay.
  * `DataValueMapperTest`: StatusCode → quality (Good/Uncertain/Bad), name and hex, value
    conversion, structures with their type and fields, undecodable structures kept with their
    encoding id and raw body, matrices as nested lists.
  * `DynamicCodecsTest`: the dynamic structure codecs are built once, in the background, nobody
    waits for them, and a failed build is not retried at once.
  * `NodeAttributeReaderTest`: which attributes belong to each NodeClass, bit masks as named
    flags (reserved bits ignored), ValueRank names, attribute DataTypes, compact text for long
    arrays and structures.
  * `NodeRegistryTest`: every NodeClass kept and counted, a node reached twice listed once, a
    replacement forgets removed nodes.
  * `DeviceIndexTest`: the structure rule: the nearest non-folder Object over all parents (a
    variable met below Favorites first still belongs to AHU1), ParameterSet and folders passed
    through, properties told apart, variables below folders only, alarms, state machines and
    excluded paths belong to no device, cycles end.
  * `DeviceClassifierTest`: every standard rule (a Prosys-like DeviceSet matched by name, DI types
    and the DI DeviceSet by NodeId, Machinery's Machines and its Identification AddIn, nameplate
    interfaces, Identification groups, nameplate properties, vendor types, configured paths and
    types), plain parts absorbed, sub-devices with their parent, rules switched off, methods, and
    the demo layout giving the same devices as the structure rule.
  * `TypeRefsTest`: types in settings by NodeId or name, with subtypes through the type tree and
    without it; `DeviceSettingsBindingTest`: the defaults, `detection: structure` and an empty
    `exclude-types`.
  * `DeviceServiceTest`: while the ObjectTypeTree is not read yet, folders (`...FolderType`,
    `FunctionalGroupType`), alarms and state machines are recognised by type name.
  * `TypeTreesTest`: a type tree is waited for at most the limit and read only once meanwhile, a
    failed read is retried only after 30 s, another client or a reset reads it again.
  * `AddressSpaceCrawlerTest`: a PropertyType variable is a property whichever reference reached
    it, so it is never monitored.
  * `ObjectTypeTreeReaderTest`, `BatchingOpcUaClientTest`: types are read in batches, also from a
    server that reports no limits, and one at a time from a server that refuses a batch
  * `NodeIdMapperTest`: expanded-form round trip for all identifier types, namespace index changes,
    invalid input.
  * `ConnectionTargetTest`: the names the Connect dialog sends (policy name or URI, mode,
    identity), invalid combinations, masked password, same-server comparison, and the remembered
    file without password.
  * `RingBufferTest`.
  * `ServerTrustStoreTest`, with Milo's validator: an unknown certificate is quarantined with
    `Bad_SecurityChecksFailed` and accepted as soon as it is trusted (no restart); trusting twice,
    removing trust (back to rejected), deleting; a certificate quarantined again after trusting is
    not listed; a CA-issued certificate is trusted together with its CA (into the issuer list);
    an unknown CA; unknown thumbprints.
  * `CertificateInfoTest`: names, SubjectAltName entries, key, validity at a given time,
    self-signed or CA-issued, and the thumbprint equal to Milo's.
  * `CertificateServiceTest`: thumbprints with colons, spaces or upper case are accepted, anything
    else is a 400.
  * `HttpForwardHandlerTest` (against a JDK HttpServer): matching by path pattern or NodeId and
    nothing when disabled; full batches at once and the rest after the flush interval, with the
    headers; a failed batch retried in order and the latest values sent once the target is back;
    a full buffer drops the oldest and the snapshot goes ahead of the queue; stop sends what is left.
  * `HandlerDispatcherTest` (handlers given as Spring beans): each reading reaches only the handlers
    its sensor matches, with its device; a sensor attached later gets its current value passed on;
    a handler registered at runtime gets the current values, then readings until it is unregistered;
    without handlers nothing is routed.
  * `HandlerSettingsTest`: no handler by default; a handler binds with its defaults and its header
    names as written, header values masked in the log; a handler without paths or NodeIds, a
    non-http URL and two handlers of the same name are rejected.
* **Integration tests** (Failsafe, `*IT`). They start the demo server in-process on a free port
  with a short communication-error cycle (3 s of every 8 s). They set
  `include-all-variables=false`, so the detection rules and their negatives stay under test:
  * `AnonymousConnectionIT` (None/anonymous):
    * exactly the 6 sensors, without Setpoint, PollRate, SiteName or anything under Server;
    * SupplyTemp and Humidity once each with 2 paths, and the cycle terminates;
    * initial values for all 6 within 5 s, and later updates;
    * `Bad_CommunicationError` shown as BAD, then recovering to GOOD;
    * REST with encoded NodeIds, health, metrics and rediscovery;
    * the node API: an inventory with several NodeClasses, the monitored filter, all attributes of
      a Variable and of an Object, forward and inverse references, 404 for an unknown node;
    * the device API: devices AHU1, Zone3 and TT-101 only, all found by the structure rule,
      SupplyTemp in AHU1 although met below Favorites first, fresh values of monitored and
      unmonitored variables (Setpoint), 404 for a folder;
    * sensors added at runtime are discovered and monitored, both with a GeneralModelChangeEvent
      and silently (found by the periodic rescan), and disappear again when deleted;
    * a server stop and restart, followed by reconnect and a recreated subscription.
  * `ServerRestartIT` (periodic rescans off): a restart that moves the sensor namespace from ns=2
    to ns=3 and gives one sensor a new identifier. The other sensors keep their NodeIds and
    values, the rescan after the reconnect replaces the renumbered one, and `serverStartTime`
    changes.
  * `DeviceDetectionIT` (demo server with `demo.di-devices=true`): DemoPump found by `DI_TYPE`
    once the type tree is read, DemoValve by `ENTRY_POINT`, Meter7 by `NAMEPLATE_INTERFACE`,
    AHU1 still by `STRUCTURE`; the pump's nameplate property is marked and its
    `ParameterSet/Speed` read. For VDMS, DemoPump and Meter7 are listed as `DEVICE`, and DemoPump
    is read as one part with its ParameterSet value and its nameplate; its `ParameterSet` folder,
    as a configuration made before devices were listed, still reads as one part with the pump's
    nameplate.
  * `ConnectionSwitchIT` (two demo servers): through the REST API of the Connect dialog the client
    lists the endpoints of server B, switches from A to B with user name and password, monitors
    B's extra sensor, disconnects without reconnecting by itself, and returns to the configured A.
    Invalid requests are rejected with 400, and the password appears neither in the remembered
    file, nor in the API, nor in the log.
  * `HandlerIT`: a handler for `**/AHU1/**` pointed at a local HTTP receiver gets SupplyTemp with
    its device AHU1 and only AHU1's sensors, and `/api/handlers` shows them sent and none dropped.
  * `DeviceLiveIT`: a Devices page stream watching AHU1 gets only AHU1's readings, including its
    Setpoint, which discovery did not choose and which is monitored only while the page shows it;
    it is released when the page stops showing AHU1 or closes, and two pages share it.
  * `SecureUsernameConnectionIT` (Basic256Sha256/SignAndEncrypt/username): the server certificate
    is rejected first and reported in `/api/connection` and `/api/certificates`; the test trusts
    it with `POST /api/certificates/trust`, and the client connects before the next scheduled
    retry, discovers the sensors and receives values, and the password does not appear in the
    API. Also: the client certificate download, removing and restoring trust while connected,
    and 400/404/415 for invalid requests.

---

## 12. Per-sensor handlers

A **handler** attaches your own logic to particular sensors: the client hands it every reading of
the sensors it matches. Two kinds exist:

* **`forward`** (configured in the settings): sends the readings of its sensors to another
  application, as batches of JSON POSTed to a URL. Data flows one way: nothing is written back to
  the OPC UA server.
* **The Devices page's own handler**: every open Devices page gets one at runtime, for the devices
  it shows, and receives their readings over its live stream (below).

```mermaid
flowchart LR
  SUB["SensorSubscriptionService<br/>(opcua-data thread)"] -- SensorReadingEvent --> D["HandlerDispatcher<br/>sensor → handlers"]
  D -- "offer (never blocks)" --> Q[("bounded queue<br/>per forward handler")]
  Q --> S["sender thread<br/>handler-&lt;name&gt;"]
  S -- "POST, batches of JSON" --> APP["another application"]
  D -- "offer (never blocks)" --> P["Devices page handler<br/>(one per open page)"]
  P -- "SSE /api/devices/live" --> PAGE["devices.html"]
```

### Configuring a forward handler

In `application.yml` (or `.env`; a change needs a client restart). No handler is configured by
default.

```yaml
opcua:
  handlers:
    - name: boiler-1                       # unique; shown in /api/handlers and sent with each batch
      enabled: true
      paths: ["Objects/Boilers/Boiler #1/**"]   # browse-path globs (as exclude-paths): a whole device
      node-ids: []                         # and/or sensor NodeIds, exactly as /api/sensors shows them
      forward:
        url: https://historian.example.com/api/readings
        headers: { "[X-Api-Key]": change-me }   # optional; the brackets keep the dashes in the name
        batch-size: 200                    # readings per request at most
        flush-interval-ms: 1000            # or what arrived within this time
        buffer-capacity: 10000             # readings waiting while the target is down; then the oldest are dropped
        timeout-ms: 5000                   # connect and request timeout
        max-backoff-ms: 30000              # retry delay: 1 s, 2 s, 4 s … up to this
```

As environment variables: `OPCUA_HANDLERS_0_NAME=boiler-1`, `OPCUA_HANDLERS_0_PATHS_0=Objects/Boilers/**`,
`OPCUA_HANDLERS_0_FORWARD_URL=...`, `OPCUA_HANDLERS_0_FORWARD_HEADERS_X-API-KEY=...` (header names
are case-insensitive). A sensor matches a handler when one of its paths matches a pattern or its
NodeId is listed; a sensor can feed several handlers. The client checks the settings at start:
unique names, at least one path or NodeId, valid patterns, an absolute http(s) URL.

**What is sent** (one request):

```json
{"handler": "boiler-1", "source": "SensorDemoClient", "sentAt": "2026-12-10T10:34:23.27Z",
 "readings": [{"server": "opc.tcp://host:4840/demo", "nodeId": "nsu=...;i=1244",
   "path": "Objects/Boilers/Boiler #1/PipeX001/FTX001/Output", "paths": ["..."], "displayName": "Output",
   "device": {"nodeId": "nsu=...;i=1241", "displayName": "FTX001", "path": "Objects/Boilers/Boiler #1/PipeX001/FTX001"},
   "value": 0.334, "dataType": "Double", "unit": null, "quality": "GOOD",
   "statusCode": {"name": "Good", "hex": "0x00000000"},
   "sourceTimestamp": "...", "serverTimestamp": "...", "receivedAt": "..."}]}
```

`device` is the device the sensor belongs to (section 4), or null. Any 2xx answer counts as
delivered.

**Delivery.** Readings are delivered at most once and in order; none are lost as long as the target
is reachable and the buffer is not full:

* a failed request (no answer, or not 2xx) is retried with the same batch after 1 s, 2 s, 4 s …
  up to `max-backoff-ms`; meanwhile new readings wait in the buffer;
* when the buffer is full, the oldest readings are dropped and counted (`dropped`, and a warning
  every 1,000);
* after a failure, the first successful request is followed at once by the **latest reading of every
  matched sensor**, sent ahead of the buffer, so values that never change still reach an
  application that was restarted;
* a handler newly attached to a sensor (a new sensor, a rescan, or a handler registered at runtime)
  gets the sensor's current value at once;
* on shutdown the buffer is flushed for at most 2 s.

**Status:** `GET /api/handlers` lists each handler with its target (without user info and query),
header names (not values), matched sensors, `sent`, `batches`, `dropped`, `buffered`,
`failedAttempts`, `failing`, last success, last failure and last error. Open Devices pages are
listed too, as `devices-page-<session>`. Metrics: `opcua.handler.sent`, `opcua.handler.dropped`,
`opcua.handler.buffered` (tag `handler`, configured handlers only).

**Your own handler:** any Spring bean that implements `SensorHandler` (`name`, `matches`, `offer`,
`status`, optional `start`/`stop`) is attached the same way; code can also attach one at runtime
with `HandlerDispatcher.register` and detach it with `unregister`. `offer` runs on the `opcua-data`
thread and must never block: hand the reading to your own queue or thread.

### The Devices page's live stream

`devices.html` does not poll and does not take the stream of every reading (`/api/stream`). Each
open page has a stream of its own:

1. `GET /api/devices/live` (SSE) opens a session: event `hello` with its id. The session is a
   handler, registered with the dispatcher.
2. Whenever devices are opened or closed, the page sends the ones it shows (open, and not inside
   a closed parent): `PUT /api/devices/live/{session}` with `{"devices": [nodeIds]}`. The handler
   then matches exactly those devices' data variables.
3. Data variables that discovery did not choose (e.g. a setpoint, or all of them beyond
   `max-monitored-items`) are **monitored on demand** while a page shows their device: they are
   added to the subscription (rule `ON_DEMAND`, ahead of the discovered sensors for the
   `max-monitored-items` limit) and removed when no page shows them any more. Several pages share
   them. A value the server will not let the client monitor (e.g. `Bad_NotReadable`) is returned in
   `notMonitored`; the page reads those every 5 s instead.
4. Events: `reading` (the same JSON as one forwarded reading above, for the watched variables
   only), `connection`, `sensors` (discovery changed something: the page reloads its devices) and
   `keepalive` every 15 s.
5. Closing the page ends the session at the next event it would get: its handler is detached and
   its on-demand variables released. A server switch releases them too.

Properties (nameplate data) are read when a device is opened and with **Read now**; they are not
monitored. While the stream is down, the page reads all values every 5 s. At most 20 pages and
2000 variables per page (the rest are read every 5 s).

The whole flow, with the messages, which values stream and which are read, the threads and what
happens when something fails, is in **[docs/LIVE-STREAM.md](docs/LIVE-STREAM.md)**.

---

## 13. Simplifications, assumptions and Milo API notes


**Simplifications**
* One subscription for all sensors, and the readings history is in memory only (lost on restart).
* No authentication on the REST API or the web page.
* Self-signed certificates are tested end to end. CA-issued server certificates are covered by
  `ServerTrustStoreTest` (trusting one with its CA), but not against a real server.
* The demo server auto-trusts clients and keeps users in configuration (demo convenience,
  clearly logged).
* After the first connection the reconnect timing is Milo's. `opcua.reconnect.*` governs only the
  first connection attempts.

**Assumptions**
* A "sensor" is decided by type and properties (rules 1 and 2). The name heuristic exists for
  servers like many Kepware projects that expose only plain variables.
* The first path of a sensor is its shortest path (BFS). When a sensor has several paths, the
  others are listed too.
* Values of `Bad` DataValues are shown as `null`, with the StatusCode. Arrays and structures
  become JSON lists and strings.

**Milo API notes**
* Built against **Eclipse Milo 1.1.8**, the newest 1.x release when this was written. The code uses
  only the 1.x API. I did not test it against 1.0.x.
* **Changes from Milo 0.6 that this code relies on:**
  * `NodeIds` replaces `Identifiers`.
  * Built-in types are Java records: `DataValue.value()`, `statusCode()`, `sourceTime()`, and
    `DateTime.getJavaInstant()`.
  * Clients are created with `OpcUaClient.create(config, transportCustomizer)` and use
    `connectAsync()`/`disconnectAsync()`.
  * `DiscoveryClient.getEndpoints(url, customizer)`.
* **Subscriptions**: `OpcUaSubscription` + `OpcUaMonitoredItem` + `SubscriptionListener` replace
  0.6's `UaSubscriptionManager`/`UaSubscription.createMonitoredItems(...)`.
  * `setLifetimeAndKeepAliveCalculated(false)` is required, or Milo derives lifetime and keep-alive
    counts itself instead of using the configured ones.
  * `setMaxMonitoredItemsPerCall` makes Milo split CreateMonitoredItems calls.
  * Milo transfers subscriptions on reconnect by itself. On failure it resets the subscription
    object (`SyncState.INITIAL`) and calls `onTransferFailed`. A `Bad_Timeout` status change also
    resets it.
* **Security**:
  * `FileBasedTrustListManager` + `FileBasedCertificateQuarantine` +
    `DefaultClientCertificateValidator(trustList, quarantine)`, wrapped by `ServerTrustStore`.
  * The issuer folder is named `issuer` (not `issuers`).
  * The 2-argument validator uses `ValidationCheck.NO_OPTIONAL_CHECKS`: only the ApplicationUri
    check of the optional ones is enforced; hostname and the expiry of a trusted self-signed
    certificate are only logged. Only a failed trust check quarantines, and then the whole chain.
  * `addTrustedCertificate` / `removeTrustedCertificate` / `addIssuerCertificate` change the
    in-memory list at once (the folder watcher re-syncs later). The quarantine reads its folder on
    every call and does **not** name files by thumbprint, so certificates are matched by decoding
    them.
  * The client validates the server certificate once per new secure channel (OpenSecureChannel)
    and again at CreateSession (with the server's ApplicationUri); channel renewals do not
    validate again.
  * The server uses `DefaultApplicationGroup`, `DefaultCertificateManager`,
    `KeyStoreCertificateStore` and `RsaSha256CertificateFactory`.
* **Server**: `OpcUaServer(config, transportFactory)` with `OpcTcpServerTransport`; namespaces
  extend `ManagedNamespaceWithLifecycle`.
* `Stack.releaseSharedResources()` is called on shutdown. It is disabled in tests, where the
  in-process server shares Milo's event loops.
