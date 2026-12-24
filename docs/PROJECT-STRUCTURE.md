# Project structure

This document describes what every folder and file is for, with the focus on the client
(`opcua-client`). The repository is a Maven build with two modules:

* the **OPC UA client**, which is the application;
* a small **demo server**, used by the tests and as the default server when no other one is
  configured.

Inside the client, each Java package covers one step of the path data takes, from the OPC UA
server to the browser.

* [1. Repository root](#1-repository-root)
* [2. The client: `opcua-client/`](#2-the-client-opcua-client)
  * [How the packages work together](#how-the-packages-work-together)
  * [config](#config-settings) · [connection](#connection-reaching-the-server) ·
    [discovery](#discovery-finding-the-sensors) · [subscription](#subscription-receiving-the-values) ·
    [web and api](#web-and-api-what-the-browser-talks-to) · [model](#model-the-data-shapes) ·
    [handler](#handler-per-sensor-handlers) · [health and activity](#health-and-activity)
  * [Resources](#srcmainresources) · [Tests](#srctest) · [Threads](#threads)
* [3. The demo server: `demo-server/`](#3-the-demo-server-demo-server)

---

## 1. Repository root

```
opcua-demo/
├── pom.xml                 parent build: Java 21, Spring Boot 3.5, Milo 1.1.8, the three modules
├── mvnw, mvnw.cmd, .mvn/   Maven Wrapper
├── opcua-client/           the client application
├── demo-server/            simulated OPC UA server (tests, local runs)
├── mock-vdms/              stand-in VDMS: device onboarding and MySQL tables, to test the client's /api/vdms
├── docs/                   design notes (this file, HOW-IT-WORKS.md, AUTO-DISCOVERY.md, DEVICE-DETECTION.md, LIVE-STREAM.md)
├── tools/prosys/           adds sample DI devices to a Prosys Simulation Server project (not built)
├── README.md               quick start, architecture, configuration, API, troubleshooting
├── Dockerfile              multi-stage build of both images
├── docker-compose.yml      runs the client container
├── .env                    machine-specific settings (git-ignored)
├── security/               runtime only: certificates, keystores, PKI folders (git-ignored)
├── data/                   runtime only: discovery cache, remembered server (git-ignored)
├── .gitignore, .dockerignore
```

| Item | Why it is there |
|---|---|
| `pom.xml` | The parent Maven build. Versions are set in one place: Java 21, Spring Boot 3.5, the Milo BOM 1.1.8 and springdoc. Lists the modules `demo-server`, `opcua-client` and `mock-vdms`; the first two inherit these settings, `mock-vdms` does not. |
| `mvnw`, `mvnw.cmd`, `.mvn/` | The Maven Wrapper. It builds with a fixed Maven version, so Maven does not have to be installed. |
| `opcua-client/` | The client application: connects to the server, discovers the sensors, subscribes to them, and serves the REST API, the SSE stream and the web pages (section 2). |
| `demo-server/` | A small OPC UA server built with Milo that simulates sensors (section 3). The integration tests start it in-process. Docker Compose does not run it; started with `java -jar`, it is the client container's default server unless `.env` points elsewhere. |
| `mock-vdms/` | A small stand-in for the VDMS edge server, to test the client end to end. Its home page (port 9090) creates configurations, each one device (with all its parts) of the server the client is on, and onboards their variables; it sends them to the client through `/api/vdms`, stores the readings in the edge schema's three MySQL tables, writes values through the client, and shows their live values. Its parent is Spring Boot 3.2.2, not this repository's `pom.xml`, because that version's libraries are in the local Maven cache. MySQL and phpMyAdmin run from its own `docker-compose.yml`. See its [README](../mock-vdms/README.md). |
| `docs/` | Design notes. [`HOW-IT-WORKS.md`](HOW-IT-WORKS.md) explains the runtime logic end to end: connection, discovery, NodeId changes, device detection and which data is collected. [`AUTO-DISCOVERY.md`](AUTO-DISCOVERY.md) explains how added and removed nodes and live values are detected. [`DEVICE-DETECTION.md`](DEVICE-DETECTION.md) collects what the OPC UA standards define for telling devices, properties and variables apart, and how the client's device rules follow from it. [`LIVE-STREAM.md`](LIVE-STREAM.md) explains how the Devices page gets its values in real time: its own stream and handler, on-demand monitoring, the messages and the failure cases. |
| `tools/prosys/` | A stand-alone Java file, run with `java ProsysDiGen.java`. It writes a DI-style DeviceSet (chiller, compressor, power meter) into a Prosys Simulation Server project, to test the client against a realistic plant. It is not part of the Maven build. See its [README](../tools/prosys/README.md). |
| `README.md` | Quick start, architecture, configuration, REST API, troubleshooting, tests. |
| `Dockerfile` | A multi-stage build. A Maven stage builds the `demo-server` and `opcua-client` jars (it reads `mock-vdms/pom.xml`, because Maven needs every module's pom, but does not build it), then a slim JRE image is made per application (targets `demo-server` and `opcua-client`). |
| `docker-compose.yml` | Runs the client container and publishes port 8080 (web UI); the OPC UA server runs outside it (Prosys, or the demo server as a jar). It mounts `security/` and `data/` so certificates and the cache survive restarts, reads `.env`, and maps the Docker host's name so the client can reach a server on the host, such as Prosys. |
| `.env` | Settings for this machine: the Prosys endpoint and the discovery options. It is git-ignored; without it the client container uses the demo server on this machine. |
| `security/` | Created at runtime. Holds the client and demo-server certificates and keystores, and the PKI folders `trusted/`, `rejected/` and `issuer/`. You trust a server by moving its certificate from `rejected/certs` to `trusted/certs`. |
| `data/discovered-sensors.json` | Created at runtime: the discovery cache. On startup the client subscribes right away from it, before the first crawl has finished. |
| `data/connection.json` | Created when a server is chosen in the Connect dialog: that server and its settings, without the password. Deleted by "Use configured default". |
| `.gitignore`, `.dockerignore` | Keep build output, private keys, the cache and `.env` out of git and out of the Docker build context. |

---

## 2. The client: `opcua-client/`

```
opcua-client/
├── pom.xml                  Spring Web, Actuator, Validation, Milo client SDK, springdoc;
│                            test: spring-boot-starter-test, Awaitility, demo-server
└── src/
    ├── main/java/com/example/opcuademo/client/
    │   ├── SensorClientApplication.java   Spring Boot entry point
    │   ├── config/        settings
    │   ├── connection/    endpoints, security, session, reconnect
    │   ├── discovery/     find every node, read attributes and references, pick what to monitor
    │   ├── subscription/  receive values (Subscription + MonitoredItems)
    │   ├── device/        group the variables under the devices that own them
    │   ├── handler/       per-sensor handlers: forward readings to other applications
    │   ├── web/           push to browsers (SSE)
    │   ├── api/           REST endpoints
    │   ├── model/         the JSON shapes of the API
    │   ├── health/        health check and metrics
    │   └── activity/      the client's own log, for the UI
    ├── main/resources/      configuration, logging, web pages
    └── test/                unit tests and integration tests
```

### How the packages work together

The packages are decoupled through **Spring application events**: one package publishes an event
such as "sensors changed", and the others react without calling into each other's internals.
This keeps each package testable on its own and makes it easy to change, for example, how
sensors are detected without touching the subscription code.

```mermaid
flowchart LR
  CFG["config<br/>OpcUaClientProperties"] --> CON["connection<br/>OpcUaConnectionManager"]
  CON -- "OpcUaSessionActivatedEvent" --> DIS["discovery<br/>SensorDiscoveryService"]
  CON -- "OpcUaSessionActivatedEvent" --> SUB["subscription<br/>SensorSubscriptionService"]
  DIS -- "SensorsChangedEvent" --> SUB
  SUB -- "AddressSpaceChangedEvent<br/>(model change)" --> DIS
  SUB -- "SensorReadingEvent" --> WEB["web<br/>SseBroadcaster"]
  DIS -- "SensorsChangedEvent" --> WEB
  SUB --> STORE["ReadingStore"]
  STORE --> API["api<br/>REST controllers"]
  DIS -- "every node" --> NODES["NodeRegistry"]
  NODES --> API
  DIS --> API
  ATTR["NodeAttributeReader<br/>(Read, Browse on demand)"] --> API
  NODES --> DEV["device<br/>DeviceService"]
  DEV --> API
  SUB -- "SensorReadingEvent" --> HD["handler<br/>HandlerDispatcher"]
  HD -- "readings of the devices<br/>a page shows" --> LIVE["device<br/>DeviceLiveService"]
  DEV --> LIVE
  LIVE -- "acquire / release<br/>(on demand)" --> REG["SensorRegistry"]
  REG -- "SensorsChangedEvent<br/>(on demand)" --> SUB
  WEB -- "SSE /api/stream" --> UI["index.html / client.html"]
  LIVE -- "SSE /api/devices/live" --> DUI["devices.html"]
  API -- "JSON /api/*" --> UI
  API -- "JSON /api/*" --> DUI
```

A typical start:

1. `OpcUaConnectionManager` connects and publishes `OpcUaSessionActivatedEvent`.
2. `SensorSubscriptionService` creates the subscription from the sensors already known, from the
   cache.
3. `SensorDiscoveryService` crawls the address space. Every node it reaches goes into
   `NodeRegistry` (the inventory); the variables chosen for monitoring replace the list in
   `SensorRegistry`.
4. If the list changed, `SensorsChangedEvent` makes the subscription add or remove only the
   differences and tells the browsers.
5. Each value notification becomes a `SensorReading` in `ReadingStore` and a `SensorReadingEvent`
   that `SseBroadcaster` pushes to every open page.

### `config/`: settings

| File | Purpose |
|---|---|
| `OpcUaClientProperties.java` | Every `opcua.*` setting (endpoint, security, identity, reconnect, discovery, subscription, devices) as typed Java records. They are **validated at startup** (`@Validated`, `@AssertTrue`), so a wrong combination stops the application with a clear message. `toString()` masks passwords, so the configuration can be logged safely. |
| `DeviceDetection.java`, `DeviceRule.java` | The values of `opcua.devices.detection` (standard, structure) and `opcua.devices.rules` (the eight device rules, in the order they are tried). |
| `OpenApiConfig.java` | The API description at `/v3/api-docs` and the Swagger UI at `/swagger-ui.html`. |

### `connection/`: reaching the server

| File | Purpose |
|---|---|
| `OpcUaConnectionManager.java` | **Owns the Milo `OpcUaClient`.** It runs the standard sequence:<br>• GetEndpoints<br>• choose an endpoint<br>• open the secure channel<br>• create and activate the session<br>It retries with back-off until the first connection works; after that, Milo reconnects by itself. On every session activation it re-reads the NamespaceArray and `ServerStatus.StartTime`; after a server restart or a namespace change it drops Milo's cached type trees. It publishes the connection events and provides `/api/connection` data. It also switches the client to another server at runtime (`connectTo`, `disconnect`, `resetToConfiguredTarget`, all on its own connection thread): it closes the old session, publishes `ConnectionTargetChangedEvent` and connects to the new target. |
| `BatchingOpcUaClient.java` | Milo's client with **larger requests for the type trees**: Milo asks for one node at a time when the server reports no limit (0). Also reads the ObjectTypeTree through `ObjectTypeTreeReader`. |
| `ConnectionTarget.java` | The server and how to connect: endpoint URL, security policy and mode, identity. It comes from the configuration or from the Connect dialog; it validates the combination, and its `toString` masks the password. |
| `ConnectionTargetStore.java` | Remembers the server chosen in the Connect dialog in `data/connection.json`, **without the password**, so the client returns to it after a restart. |
| `ConnectionTargetChangedEvent.java`, `EndpointChangeNotAllowedException.java` | The client was pointed at another server or settings (listeners drop the old subscription and sensors); changing it is turned off (`allow-endpoint-change=false`, HTTP 403). |
| `EndpointSelector.java` | Picks the endpoint that matches the configured SecurityPolicy, MessageSecurityMode and identity token type. If none matches, it lists everything the server offers. |
| `ClientSecurity.java` | The client side of PKI: the application instance certificate (created on first start), the keystore, and the validator for server certificates. It remembers the server certificate rejected at the last attempt (with reason, hint and whether trusting would help) until a session is up, the server changes or the certificate is trusted, and logs who trusted what. |
| `ServerTrustStore.java` | The trust list for server certificates in `security/client/pki` (`trusted`, `issuer`, `rejected`), wrapping Milo's trust list manager and quarantine: list, trust (a CA-issued certificate together with its CA), remove trust, delete. Certificates are found by SHA-1 thumbprint. |
| `CertificateService.java` | What the Certificates dialog and `/api/certificates` use: the overview, the client certificate as DER, and trust / remove trust / delete with thumbprint validation and `allow-trust-list-change`. After trusting it asks the connection manager to retry at once. |
| `CertificateNotFoundException.java`, `CertificateChangeNotAllowedException.java`, `CertificatesUnavailableException.java` | Unknown thumbprint (404), trust list changes turned off (403), PKI not loaded (503). |
| `NodeIdMapper.java` | Converts NodeIds to and from text. It always stores the **namespace URI** (`nsu=...`) rather than the index (`ns=3`), because the index can change when the server restarts. |
| `ConnectionFailureHints.java` | Turns raw OPC UA errors into a short explanation and a hint for the log and the web page, e.g. "server certificate not trusted: trust it in Server > Certificates..." or, for a server certificate issued for another ApplicationUri, why trusting does not help. |
| `ConnectionStateChangedEvent.java`, `ConnectionInfoChangedEvent.java`, `OpcUaSessionActivatedEvent.java` | Events that other packages listen to: the state changed; a connection attempt failed without a state change (new error, retry time or rejected server certificate); a session became active (first time or after a reconnect). |
| `NotConnectedException.java`, `NoMatchingEndpointException.java`, `OpcUaServiceException.java` | Specific errors, so callers and the API can report precisely what failed, with the OPC UA StatusCode. |

### `discovery/`: finding the nodes and choosing what to monitor

| File | Purpose |
|---|---|
| `SensorDiscoveryService.java` | **The coordinator.** It loads the cache, then runs discovery:<br>• at startup<br>• on `POST /api/discovery/run`<br>• every `rescan-interval`<br>• about 1 s after a model change event<br>• about 1 s after every reconnect (renumbered nodes after a server restart)<br>It applies the live-value filter, updates the registry, saves the cache and reports change-detection status. It runs on its own thread, `opcua-discovery`. |
| `AddressSpaceCrawler.java` | One discovery run: a breadth-first crawl from the browse roots over all NodeClasses (with cycle detection, `max-depth`, `exclude-paths` and `exclude-types`) that records **every node** it reaches, then, for the device rules, the Interfaces (HasInterface) of Objects that own variables, then batched reads of the variables' attributes and of the EngineeringUnits and EURange properties, then the detection rules. |
| `AddressSpaceBrowser.java` | A thin wrapper around the Browse and BrowseNext services. It follows continuation points, so large folders are read completely. Also browses all references of a node in both directions, and a node's Interfaces. |
| `TypeRefs.java` | ObjectTypes named in settings (`exclude-types`, `devices.types`) by NodeId or BrowseName, matched with their subtypes through the server's ObjectTypeTree. |
| `NodeRegistry.java` | **The node inventory**: every node of the last discovery run (any NodeClass) with path, parent, reference and TypeDefinition, and counts per NodeClass. Backs `GET /api/nodes`. Kept apart from `SensorRegistry`, so what is discovered never depends on what is monitored. |
| `NodeAttributeReader.java` | Reads **all attributes** of any node in one Read, keeping those its NodeClass defines, and formats them (AccessLevel and WriteMask flags, ValueRank names, DataType names, DataTypeDefinition fields). Also reads a node's references and a fresh value. Type and reference names are resolved from a small cache, the DataTypeTree (if `TypeTrees` has it within 3 s), then the server. |
| `ObjectTypeTreeReader.java` | Reads the ObjectType hierarchy level by level, many types per request. The device list is final only when it is in. |
| `TypeTrees.java` | The server's **ObjectType, VariableType and DataType trees**, without waiting for them. On a slow server a tree takes long and Milo makes every caller wait; here it is read on a background thread, a web request waits at most 3 s and a discovery run at most 15 s, then they fall back (type names, BrowseName reads, standard types only). A failed read is retried after 30 s; a new session starts over. |
| `NodeNotFoundException.java` | The server does not know the node (`Bad_NodeIdUnknown`); the API answers 404. |
| `SensorDetector.java` | Decides whether a variable is monitored and records why. The rules are type definition, engineering properties, an optional name pattern, and include-all (on by default). |
| `LiveValueFilter.java` | With `live-values-only`, keeps only variables whose value is a number or boolean, single or a 1-D array, **and is changing**. This separates sensor values from static configuration and test data. |
| `SensorRegistry.java` | The current list of sensors: those discovery chose, plus those monitored on demand while an owner (a Devices page) needs them, which come first for `max-monitored-items`. It computes what was added, removed or changed, and publishes `SensorsChangedEvent` only when something did. |
| `TypeHierarchy.java` | Answers "is type A a subtype of B?", so vendor-specific subtypes of AnalogItemType are recognised. |
| `VariableCandidate.java` | The facts about one variable that the detection rules look at. Kept separate so `SensorDetector` can be unit-tested without a server. |
| `BrowsePathPattern.java` | The glob matching behind `exclude-paths` (`*` within one segment, `**` any depth, `?` one character). |
| `DiscoveryCacheStore.java` | Reads and writes `data/discovered-sensors.json`. The cache is ignored if it was written for another endpoint, e.g. after the Connect dialog switched servers. |
| `AddressSpaceExplorer.java` | Browses one level at a time for the address-space tree (`GET /api/browse`). |
| `WellKnownNodes.java` | Readable names for standard reference types, type definitions and modelling rules, so the browse view and the References panel need no extra Read for them. |
| `SensorsChangedEvent.java` | The sensor list changed. |
| `AddressSpaceChangedEvent.java` | The server reported a model change. |
| `DiscoveryInProgressException.java` | A run is already in progress. |

More detail on change detection and live values: [AUTO-DISCOVERY.md](AUTO-DISCOVERY.md).

### `subscription/`: receiving the values

| File | Purpose |
|---|---|
| `SensorSubscriptionService.java` | **Keeps one OPC UA Subscription with one MonitoredItem per monitored variable.** It:<br>• creates items in batches, up to `max-monitored-items` (the rest are marked `LIMIT_REACHED`);<br>• adds, removes and re-creates only the items that changed;<br>• transfers or recreates the subscription after a reconnect;<br>• detects a stale subscription;<br>• holds the event item for model change events;<br>• reports requested vs. revised settings. |
| `ModelChangeEvents.java` | The event filter for "nodes added/deleted" on the Server object, and decoding of the received events. |
| `DataValueMapper.java` | Converts an OPC UA DataValue (value, StatusCode, timestamps) into JSON-friendly values and the GOOD / UNCERTAIN / BAD quality. Arrays become lists, matrices nested lists, and structures (`ExtensionObject`) objects with `@type` and their fields, decoded with the server's own type definitions; one that cannot be decoded keeps its encoding id and raw body. |
| `ReadingStore.java` | The latest reading per sensor plus a bounded history, used by `/history`, the sparklines and the charts. |
| `RingBuffer.java` | A fixed-size buffer that overwrites its oldest entry, so memory stays bounded however long the client runs. |
| `SensorReadingEvent.java` | "A new value arrived". It is published on the client's own `opcua-data` thread, never on a Milo thread. |

### `device/`: devices and their variables

| File | Purpose |
|---|---|
| `DeviceClassifier.java` | **The device rules** (docs/DEVICE-DETECTION.md, rules 0 to 6), strongest first: configured paths and types, DI device types, children of DI `DeviceSet` or Machinery `Machines` (or an Object named so), nameplate interfaces, an Identification group, nameplate properties, vendor types. Records the rule and its finding for each device. |
| `DeviceIndex.java` | **Which device each variable belongs to**, on the inventory alone. Standard mode: the nearest device of `DeviceClassifier` above it over all its parents, with folders, sub-groups and plain Objects on the way as its parts, and the structure rule as fallback; sub-devices get their parent. Structure mode: the nearest Object above it that is not a folder, ParameterSet or MethodSet (the rule used first). Metadata, alarms, conditions, state machines and excluded paths belong to no device. Splits members into properties (nameplate marked), values and methods. |
| `FolderClassifier.java` | **Which folders hold device values**, for the list VDMS onboards from: DEVICE, SYSTEM (test data, memory, alarms), METADATA (a nameplate) or UNKNOWN, each with the rule and the reason (docs/DEVICE-DETECTION.md, section 8). Sorts that list only. |
| `DeviceService.java` | Builds the index from `NodeRegistry` in the mode of `opcua.devices.detection` (again after each discovery run) and tells folders, alarms and device types apart with the server's ObjectTypeTree (by type name while disconnected or while the tree is still being read); adds unit, range, access level and monitoring state from `SensorRegistry`, and fresh values from one batched Read. |
| `DeviceNotFoundException.java` | No device has the requested NodeId (404). |
| `DeviceLiveService.java` | **The Devices page's live stream**: `GET /api/devices/live` opens a session per page (registered with `HandlerDispatcher`), `PUT /api/devices/live/{session}` sets the devices it shows; their data variables that discovery did not choose are monitored on demand (`SensorRegistry.acquire`) until the page stops showing them or closes. Events go through the `devices-live` thread with a bounded queue. At most 20 sessions and 2000 variables each. |
| `DeviceLiveSession.java` | One open page as a `SensorHandler`: matches the watched variables and queues their readings for its stream. |
| `LiveSessionNotFoundException.java`, `LiveSessionLimitException.java` | A closed session (404), too many pages open (503). |

### `handler/`: per-sensor handlers

| File | Purpose |
|---|---|
| `SensorHandler.java` | The interface for logic attached to particular sensors: `name`, `matches(SensorDefinition)`, `offer(ForwardedReading)` (called on the `opcua-data` thread, must never block), `status`, `start`, `stop`. Any Spring bean implementing it is attached too. |
| `HandlerDispatcher.java` | Creates an `HttpForwardHandler` per entry of `opcua.handlers`, takes handlers at runtime too (`register`, `unregister`: the Devices pages), keeps the map sensor → handlers (rebuilt on `SensorsChangedEvent` on the `opcua-handlers` thread, with each sensor's device from `DeviceService` every 30 s), hands every `SensorReadingEvent` to the handlers of its sensor, and passes the current value on to a handler that newly matches a sensor. |
| `HttpForwardHandler.java` | Forwards readings to another application: a bounded buffer (oldest dropped when full), one sender thread `handler-<name>` that POSTs JSON batches by size or time, retries a failed batch with back-off, sends the latest value of every matched sensor ahead of the buffer after an outage, and flushes for at most 2 s on stop. |
| `ForwardedReading.java` | What is sent for one reading: server, NodeId, path (the one below the device when there is one) and all paths, name, device, value, data type, unit, quality, StatusCode and timestamps. |
| `HandlerStatus.java` | One handler's state for `GET /api/handlers`: target, header names, matched sensors, sent, batches, dropped, buffered, failed attempts, last success and error. |

### `web/` and `api/`: what the browser talks to

| File | Purpose |
|---|---|
| `web/SseBroadcaster.java` | Pushes events to every open browser tab via **Server-Sent Events**: `snapshot`, `reading`, `connection` (also after a failed connection attempt), `sensors`, `log` and `keepalive`. Each client has a bounded queue, so a slow browser never slows down data collection. |
| `web/WebServerConfig.java` | Lets URL-encoded NodeIds, which contain `/` and `;`, pass through Tomcat in `/api/sensors/{nodeId}` and `/api/nodes/{nodeId}`. |
| `api/NodeController.java` | `GET /api/nodes` (the inventory, filtered by NodeClass, text and monitored), `/{nodeId}` (all attributes), `/{nodeId}/references` and `/{nodeId}/value`. Works for any node. |
| `api/DeviceController.java` | `GET /api/devices` (every device with counts), `/{nodeId}` (attributes, properties and values of one device, read fresh) and `/{nodeId}/values` (one batched Read). |
| `api/SensorController.java` | `GET /api/sensors`, `/{nodeId}`, `/{nodeId}/value` (a fresh Read from the server) and `/{nodeId}/history`, for the monitored variables. |
| `api/DiscoveryController.java` | `GET /api/discovery` (last run, sensor source, change detection) and `POST /api/discovery/run`. |
| `api/ConnectionController.java` | `GET /api/connection` (target, session, security, NamespaceArray, subscription), `GET /api/endpoints` (also of another server, `?url=`), and the Connect dialog's `POST /api/connection/connect`, `/disconnect` and `/reset`. |
| `api/CertificateController.java` | The Certificates dialog's API: `GET /api/certificates`, `GET /api/certificates/client` (DER download), `POST /api/certificates/trust` (JSON body only, so other web sites cannot send it without a CORS preflight), `DELETE /api/certificates/trusted/{thumbprint}` and `/rejected/{thumbprint}`. |
| `api/BrowseController.java` | `GET /api/browse?nodeId=...`: one level of the address space. |
| `api/StreamController.java` | `GET /api/stream`: opens the SSE connection. |
| `api/ClientLogController.java` | `GET /api/client-log`: the client's recent log lines. |
| `api/HandlerController.java` | `GET /api/handlers`: the state of every per-sensor handler. |
| `api/ApiExceptionHandler.java`, `api/ApiError.java`, `api/SensorNotFoundException.java` | One error format for every endpoint, including the OPC UA StatusCode when there is one. Unknown sensors, nodes and devices give 404. |

### `model/`: the data shapes

These are plain Java records with no logic, serialised as the API's JSON. They are kept apart from
the services so the API stays stable when the internals change.

| File | Describes |
|---|---|
| `SensorDefinition` | What a sensor is: NodeId, paths, DataType, value kind, type, units, range, access, detection rule and reason. |
| `SensorReading` | One received value: value, quality, StatusCode, source and server timestamps. |
| `SensorView` | A sensor as `/api/sensors` returns it: definition, latest reading and monitoring state. |
| `MonitoringInfo` | The state of one MonitoredItem: monitored, failed or not created because of `max-monitored-items` (`LIMIT_REACHED`), revised sampling interval and queue size, filter. |
| `NodeSummary` | One node of the inventory: NodeId, BrowseName, DisplayName, NodeClass, shortest browse path, parent, the reference that led to it and its TypeDefinition. |
| `NodeDetails`, `AttributeInfo` | `/api/nodes/{nodeId}`: every attribute of the node with its id, DataType, raw value, display text and StatusCode when it is not Good, plus the value, the inventory entry and the monitoring state. |
| `ReferenceInfo` | One reference of a node: type (name and id), direction, target NodeId, names, NodeClass and TypeDefinition. |
| `ConnectionInfo`, `SubscriptionInfo`, `EndpointInfo` | `/api/connection` and `/api/endpoints`, including the monitored-items limit and how many variables are beyond it, and the rejected server certificate. They never contain passwords. |
| `CertificateInfo`, `ServerCertificateRejection`, `CertificateOverview` | A certificate as OPC UA tools show it (SHA-1 thumbprint, names, validity, Application URI, host names, key); a server certificate this client rejected (reason, hint, `canTrust`); `/api/certificates`. `CertificateInfo` also computes thumbprints. |
| `DiscoverySummary` | Statistics of one discovery run, including the number of nodes found per NodeClass. |
| `DataValueDto` | The result of a fresh Read (`/value`). |
| `BrowseEntry` | One row of the address-space browser. |
| `StatusCodeInfo`, `EngineeringUnitsInfo`, `EuRange` | Building blocks of the records above. |
| `Quality`, `ConnectionState`, `DetectionRule`, `ValueKind` | Small enums. `ValueKind` decides whether a deadband filter is requested. |

### `health/` and `activity/`

| File | Purpose |
|---|---|
| `health/OpcUaHealthIndicator.java` | The `opcua` component of `/actuator/health`: DOWN without a session, OUT_OF_SERVICE while the subscription is stale, UP otherwise. Used by Docker and by monitoring. |
| `health/OpcUaMetrics.java` | Micrometer metrics at `/actuator/metrics`: notifications received, readings per quality, reconnects, sensors discovered. |
| `activity/ActivityLogAppender.java`, `activity/LogEntry.java` | A Logback appender that keeps the last 500 log lines in memory and streams new ones to the UI's "Client log" panel. |

### `src/main/resources/`

| File | Purpose |
|---|---|
| `application.yml` | All defaults, with comments: endpoint, security, discovery, subscription, actuator, logging. Every property can be overridden with an environment variable (e.g. `OPCUA_ENDPOINT_URL`). |
| `application-local.yml` | Profile `local`: no security, anonymous, DEBUG logging. This is the Docker default. |
| `application-secure.yml` | Profile `secure`: Basic256Sha256 + SignAndEncrypt + username and password. |
| `logback-spring.xml` | Console logging plus the in-memory appender for the UI's log panel. |
| `static/index.html` | **The client workbench**, laid out like a desktop OPC UA client:<br>• menu bar, toolbar and status bar;<br>• Project panel and the lazy Address Space tree from Root (an icon per NodeClass);<br>• Data Access View: monitored items with value, DataType, both timestamps and StatusCode, live from SSE (sortable, filterable, resizable columns);<br>• Node Inventory (`/api/nodes`) and Server Diagnostics tabs;<br>• Attributes and References of the selected node;<br>• the Connect and Certificates dialogs, and the Certificate validation prompt when the client rejects a server certificate;<br>• the log window.<br>Light and dark theme; panel and column sizes are kept in `localStorage`. |
| `static/devices.html` | The **Devices** page: only the devices (`/api/devices`), as a tree: top-level devices with their parts (`parentDevice`) inside, at every level, with path, type, the rule that found each ("found by") and counts; the filter also finds parts and opens their parents. Opening a device shows an info bar (name, type, found by, path, properties with nameplate marked, Online/Offline, Read now), its object's attributes on request, its values as round tiles (ring colour by kind and quality; icon, value and unit, name, quality, data type, age) and its methods. All values of the open devices stream live over the page's own stream (`/api/devices/live`, a per-sensor handler; values discovery did not choose are monitored while shown); only values that cannot be monitored are read every 5 s. A tile opens to all its attributes. Light and dark follow the system. |
| `static/client.html` | The "Client view" page, with these panels:<br>• the session;<br>• the subscription, requested vs. revised;<br>• traffic and quality charts;<br>• monitored items with sparklines;<br>• a detail chart with Read-now;<br>• endpoints and namespaces;<br>• discovery and change detection;<br>• the client log. |

The three pages are plain HTML and JavaScript served by Spring Boot, so there is no separate
front-end build. They load data from `/api/*`. `index.html` and `client.html` stay current through
the SSE stream `/api/stream`; `devices.html` has a stream of its own, `/api/devices/live`, with
only the readings of the devices it shows ([LIVE-STREAM.md](LIVE-STREAM.md)).

### `src/test/`

| File | Kind | Purpose |
|---|---|---|
| `discovery/SensorDetectorTest` | unit | The detection rules, including vendor subtypes and decoys such as Setpoint. |
| `discovery/LiveValueFilterTest` | unit | Live vs. static values, generic DataTypes, arrays, slow and late values. |
| `discovery/BrowsePathPatternTest` | unit | The `exclude-paths` glob semantics. |
| `discovery/SensorRegistryTest` | unit | The added / removed / changed diff, and no event for an unchanged rescan. On-demand variables: kept while an owner needs them and across rescans, first for the item limit, discovery's definition wins. |
| `discovery/NodeRegistryTest` | unit | Every NodeClass kept and counted; a node reached twice listed once. |
| `device/DeviceIndexTest` | unit | The structure rule: nearest non-folder Object over all parents, ParameterSet and folders passed through, properties, alarms and excluded paths, cycles. |
| `device/DeviceClassifierTest` | unit | Every standard rule on synthetic address spaces (Prosys-like, DI, Machinery, gateway folders), absorbed parts, sub-devices, rules switched off, the demo layout giving the same devices as the structure rule, and a gateway's alike folders found by their repeated layout (never over another rule). |
| `device/FolderClassifierTest` | unit | Every folder rule on synthetic address spaces, and the exact result for each folder of the OPC Foundation sample server (`src/test/resources/sample-server-nodes.json`, its node inventory of 2026-12-17). |
| `discovery/TypeRefsTest`, `config/DeviceSettingsBindingTest` | unit | Types in settings with and without the type tree; the defaults and the settings that bring the old behaviour back. |
| `device/DeviceServiceTest` | unit | Folders, alarms and state machines by type name while the ObjectTypeTree is not read yet. |
| `discovery/AddressSpaceCrawlerTest` | unit | A PropertyType variable counts as a property whichever reference reached it (never monitored). |
| `discovery/NodeAttributeReaderTest` | unit | Attributes per NodeClass, bit-mask flags, ValueRank names, attribute DataTypes, compact value text. |
| `discovery/TypeTreesTest` | unit | A type tree is waited for at most the limit, read once meanwhile, retried after a failure only after 30 s, read again for a new client. |
| `discovery/ObjectTypeTreeReaderTest`, `connection/BatchingOpcUaClientTest` | unit | The ObjectTypes are read in batches, one at a time when the server refuses a batch, and not at all across two sessions; a server that reports no limits gets our batch sizes, reported limits are kept. |
| `connection/NodeIdMapperTest` | unit | NodeId text round trips and namespace changes. |
| `connection/ConnectionTargetTest` | unit | Parsing and validation of what the Connect dialog sends, the masked password, same-server comparison, and the remembered file without password. |
| `subscription/DataValueMapperTest`, `subscription/RingBufferTest` | unit | Value and quality mapping, structures, undecodable structures, matrices; the bounded buffer. |
| `subscription/DynamicCodecsTest` | unit | The dynamic structure codecs are built once in the background and never waited for; a failed build is not retried at once. |
| `it/AnonymousConnectionIT` | integration | Starts the demo server in-process and tests the whole client: discovery, values, bad quality, REST, the node API (inventory, attributes, references, 404), the device API, sensors added at runtime, server restart. |
| `it/ServerRestartIT` | integration | A server restart that shifts the namespace index and renumbers a node: NodeIds still resolve, and the rescan after the reconnect picks up the new identifier (periodic rescans off). |
| `it/DeviceDetectionIT` | integration | The demo server with `demo.di-devices`: devices found by DI_TYPE, ENTRY_POINT, NAMEPLATE_INTERFACE and STRUCTURE, nameplate property marked. |
| `it/ConnectionSwitchIT` | integration | Two demo servers: the Connect dialog's API switches from A to B with a user name, disconnects, and returns to A; sensors follow the server, and the password is neither stored, returned nor logged. |
| `connection/ServerTrustStoreTest`, `connection/CertificateServiceTest`, `model/CertificateInfoTest` | unit | The trust list with Milo's validator: quarantine, trust (also with a CA), remove trust, delete; thumbprint validation; certificate details. `connection/TestCertificates` builds self-signed and CA-issued test certificates. |
| `it/SecureUsernameConnectionIT` | integration | Certificate trust through the REST API (connected before the next scheduled retry), the client certificate download, removing and restoring trust, invalid requests; the encrypted connection and username login; checks the password never appears. |
| `handler/HttpForwardHandlerTest`, `handler/HandlerDispatcherTest`, `config/HandlerSettingsTest` | unit | Forwarding against a JDK HttpServer: matching, batches by size and time, headers, retry in order, the snapshot after an outage (ahead of the buffer), dropping the oldest, the stop flush; routing to the matching handlers with the device; a handler registered at runtime gets current values, then readings until unregistered; the handler settings and their validation. `handler/TestReceiver` is the HTTP receiver. |
| `it/HandlerIT` | integration | A handler for `**/AHU1/**` against a local HTTP receiver: AHU1's sensors arrive with their device and nothing else does; `/api/handlers` shows them sent. |
| `it/DeviceLiveIT` | integration | A Devices page stream watching AHU1: only AHU1's readings arrive, including its Setpoint, which is monitored only while the page shows it; released when the page stops showing it or closes; shared by two pages. |
| `it/DemoServerFixture` | helper | Starts and stops the demo server on a free port with its own temporary folders. |

Unit tests run with `./mvnw test`. `./mvnw verify` also runs the `*IT` integration tests.

### Threads

Milo's own threads must never block, so each kind of work runs on a named thread of the client's
own:

| Thread | Work |
|---|---|
| `opcua-connection` | Connecting, reconnect handling, connection events. |
| `opcua-discovery` | Crawls, periodic rescans, live-value checks. |
| `opcua-subscription-control` | Creating, deleting and re-creating the subscription and its MonitoredItems. |
| `opcua-data` | Turning notifications into readings and publishing them. |
| `sse-broadcast` | Writing events to the browsers. |
| `opcua-handlers` | Matching sensors to handlers, and their devices every 30 s. |
| `devices-live` | Writing events to the Devices pages' live streams. |
| `handler-<name>` | One per forwarding handler: batching, sending, retrying. |

---

## 3. The demo server: `demo-server/`

| File | Purpose |
|---|---|
| `DemoServerApplication.java` | Entry point (a plain Spring Boot application with no web server). |
| `DemoServerSettings.java`, `resources/demo-server.yml` | Port, advertised host names, update and communication-error intervals, extra namespaces, the optional DI devices. |
| `DemoOpcUaServer.java` | The Milo server setup: endpoints (None and Basic256Sha256), the certificate, users, start and stop. |
| `SensorNamespace.java` | The simulated address space: BACnet devices and a Plant boiler as sensors, Favorites with a reference cycle, and decoys (Setpoint, PollRate, SiteName). Also provides `addRuntimeSensor` and `removeRuntimeNodes`, with model change events, for the tests. |
| `DiNamespace.java` | Optional (`demo.di-devices: true`): devices modelled after the OPC UA Devices specification in the DI namespace, with its official NodeIds: a DeviceSet with a DeviceType subtype instance and a plain child, and an Object with a nameplate interface. Off by default. |
| `AutoTrustCertificateValidator.java` | Trusts every client certificate and logs a warning that this is not for production. |
