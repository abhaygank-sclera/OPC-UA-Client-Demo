# How the client works

This document explains the runtime logic of the client (`opcua-client`): how it connects, discovers
the address space, copes with changed NodeIds, decides which data it collects, and hands it to
per-sensor handlers (forwarding to other applications, and the Devices page's live stream). It describes
what the code does, not how to set it up. For setup, usage, configuration and the REST API see the
[README](../README.md). For change detection in detail (rescans, model change events, the
live-value filter) see [AUTO-DISCOVERY.md](AUTO-DISCOVERY.md). For the OPC UA standards behind
device detection see [DEVICE-DETECTION.md](DEVICE-DETECTION.md), for the Devices page's live stream
see [LIVE-STREAM.md](LIVE-STREAM.md), and for a map of every file see
[PROJECT-STRUCTURE.md](PROJECT-STRUCTURE.md).

Java files are named relative to `opcua-client/src/main/java/com/example/opcuademo/client/`.
Settings are `opcua.*` keys; the defaults quoted are those of `application.yml`.

* [1. Overview](#1-overview)
* [2. Connection establishment](#2-connection-establishment)
* [3. Discovery](#3-discovery)
* [4. NodeId change handling](#4-nodeid-change-handling)
* [5. Which data is collected and how it is filtered](#5-which-data-is-collected-and-how-it-is-filtered)
* [6. Device detection and device data](#6-device-detection-and-device-data)
* [7. Per-sensor handlers](#7-per-sensor-handlers)
* [8. Where to look in the code](#8-where-to-look-in-the-code)

---

## 1. Overview

The client is a chain of Spring services that talk through application events. Each step reacts
to the one before it without reaching into its internals.

```mermaid
flowchart LR
  SRV[("OPC UA server")]
  CON["connection<br/>OpcUaConnectionManager"]
  DIS["discovery<br/>SensorDiscoveryService<br/>+ AddressSpaceCrawler"]
  NODES["NodeRegistry<br/>every node"]
  SENS["SensorRegistry<br/>monitored variables"]
  CACHE[("data/discovered-sensors.json")]
  SUB["subscription<br/>SensorSubscriptionService"]
  STORE["ReadingStore<br/>latest + history"]
  DEV["device<br/>DeviceService"]
  API["api<br/>REST controllers"]
  SSE["web<br/>SseBroadcaster"]
  HD["handler<br/>HandlerDispatcher"]
  LIVE["device<br/>DeviceLiveService"]
  UI["index.html, client.html"]
  DUI["devices.html"]

  CON -- "secure channel + session" --- SRV
  CON -- "OpcUaSessionActivatedEvent" --> DIS
  CON -- "OpcUaSessionActivatedEvent" --> SUB
  DIS -- "Browse, Read" --> SRV
  DIS --> NODES & SENS
  CACHE -- "at startup" --> SENS
  DIS -- "after a change" --> CACHE
  SENS -- "SensorsChangedEvent" --> SUB
  SUB -- "CreateMonitoredItems, Publish" --> SRV
  SUB -- "AddressSpaceChangedEvent<br/>(model change event)" --> DIS
  SUB --> STORE
  SUB -- "SensorReadingEvent" --> SSE
  SUB -- "SensorReadingEvent" --> HD
  HD -- "readings of the devices<br/>a page shows" --> LIVE
  LIVE -- "acquire / release<br/>(on demand)" --> SENS
  NODES --> DEV
  DEV --> LIVE
  NODES & SENS & STORE & DEV --> API
  API -- "JSON /api/*" --> UI
  API -- "JSON /api/*" --> DUI
  SSE -- "SSE /api/stream" --> UI
  LIVE -- "SSE /api/devices/live" --> DUI
```

| # | Step | What happens | Code |
|---|---|---|---|
| 1 | Connect | GetEndpoints, choose an endpoint, secure channel, session, NamespaceArray | `connection/OpcUaConnectionManager.java` |
| 2 | Subscribe early | One Subscription is created as soon as the session is active, from the sensors already known (cache) | `subscription/SensorSubscriptionService.java` |
| 3 | Discover | Breadth-first crawl: every node goes into the inventory, the variables chosen for monitoring into the sensor list | `discovery/SensorDiscoveryService.java`, `discovery/AddressSpaceCrawler.java` |
| 4 | Apply the difference | The sensor list computes added, removed and changed; only those MonitoredItems are created or deleted | `discovery/SensorRegistry.java`, `SensorSubscriptionService.synchronizeItems` |
| 5 | Receive | Each notification becomes a `SensorReading`: latest value plus a bounded history | `subscription/DataValueMapper.java`, `subscription/ReadingStore.java` |
| 6 | Serve | REST for state and fresh reads. SSE `/api/stream` pushes every reading and change to the main and client pages; each Devices page gets only the readings of the devices it shows, over a stream of its own (7.4) | `api/*Controller.java`, `web/SseBroadcaster.java`, `device/DeviceLiveService.java` |
| 7 | Keep up | Rescans, model change events and reconnects repeat steps 3 and 4 | [3.1](#31-when-discovery-runs) |

Milo's callback threads must not block, so every callback only hands work to a named client
thread: `opcua-connection`, `opcua-discovery`, `opcua-subscription-control`, `opcua-data`,
`opcua-subscription-watchdog`, `opcua-type-trees`, `opcua-dynamic-codecs`, `sse-broadcast`,
`opcua-handlers`, one `handler-<name>` per forwarding handler, and `devices-live`.

---

## 2. Connection establishment

### 2.1 Where the settings come from

The server and the way to reach it form one `ConnectionTarget` (`connection/ConnectionTarget.java`):
endpoint URL, security policy and mode, identity type, user name and password.

| Source | Notes |
|---|---|
| `application.yml` | Defaults for every `opcua.*` key, bound to `config/OpcUaClientProperties.java` and validated at startup. A wrong combination stops the application, e.g. `security-mode: None` with another policy, or `identity.type: username` without user name and password. |
| Profiles `application-local.yml`, `application-secure.yml` | Override the defaults. Docker Compose uses `local` unless `CLIENT_PROFILE` is set. |
| Environment variables | Any key, e.g. `OPCUA_ENDPOINT_URL`. Docker Compose passes every variable of `.env` to the client. |
| `opcua.connection-file` (`./data/connection.json`) | The server chosen in the Connect dialog: URL, policy, mode, identity type, user name. Written by `ConnectionTargetStore`, **never with the password**. Read at startup only when `allow-endpoint-change: true`, and then it replaces the configured target. |

A remembered user-name target has no password. If the configured identity uses the same user name,
the configured password is used; otherwise the client stays `DISCONNECTED` and `lastError` asks
for the password. **Use configured default** (`POST /api/connection/reset`) deletes the file.

### 2.2 The connection sequence

`OpcUaConnectionManager.attemptConnect` runs on the `opcua-connection` thread; startup never waits
for it.

1. **Client PKI**, once: `ClientSecurity.initialize` loads or creates the client certificate and
   trust list (2.4). On failure: `DISCONNECTED`, no retry.
2. **GetEndpoints** on the target URL, unsecured (TCP connect timeout 5 s, answer within
   `request-timeout-ms`). The endpoints are logged and kept for `GET /api/endpoints`.
3. **Endpoint selection** (`EndpointSelector.select`): `opc.tcp://` URL, exactly the target's
   SecurityPolicy and MessageSecurityMode, and the identity token type (`Anonymous` or `UserName`).
   If several match, the highest SecurityLevel wins. If none does, the error lists everything the
   server offers. The client never picks another policy or mode by itself.
4. **URL rewrite** (`maybeRewriteEndpointUrl`): with `rewrite-endpoint-url: true` the endpoint's
   host and port are replaced by those of the target URL, because servers often advertise a host
   name the client cannot resolve (Docker, NAT, gateways).
5. **A new Milo `OpcUaClient`** (`createClient`): application name and URI, session name
   `<application-name>@<hostname>`, client key pair and certificate, server certificate validator,
   identity provider, `request-timeout-ms` (10 s), `session-timeout-ms` (120 s).
6. **`connectAsync`**: Milo opens the secure channel, then CreateSession and ActivateSession. The
   client waits up to 3 × `request-timeout-ms`.
7. **Session active**: Milo's `SessionActivityListener` hands over to `handleSessionActive`, which
   reads the NamespaceArray and `ServerStatus.StartTime` (section 4), sets `CONNECTED` and
   publishes `OpcUaSessionActivatedEvent`.

**When an attempt fails**, the error becomes `lastError`, and a `HINT:` log line explains common
causes (`ConnectionFailureHints`). The failed `OpcUaClient` is disconnected so Milo stops retrying
it. The next attempt follows after `reconnect.initial-delay-ms` × 2^(attempt − 1), capped at
`reconnect.max-delay-ms` (1, 2, 4, 8, 16, 30, 30 s …); `nextRetryAt` says when. The state stays
`CONNECTING`, and a `ConnectionInfoChangedEvent` sends the SSE `connection` event so pages show the
new error. **No matching endpoint** is a configuration error: not retried, `DISCONNECTED`.

### 2.3 Certificates and trust

**Client certificate** (`connection/ClientSecurity.java`): `security-dir/client-keystore.pfx`
(PKCS12). If missing, a self-signed RSA 2048 certificate valid for 5 years is generated, with
`application-uri` and the local host names and IPv4 addresses in its SubjectAltName. A copy goes to
`client-certificate.der` (also `GET /api/certificates/client`). If its URI differs from
`application-uri`, an ERROR is logged: servers would refuse the session. The server must trust this
certificate; the client cannot do that for it, but its `HINT:` line says where.

**Server certificate check**: Milo's `DefaultClientCertificateValidator` over `ServerTrustStore`,
the watched folders `security-dir/pki/trusted`, `issuer` and `rejected/certs`, when Milo opens a
secure channel and again at CreateSession. `trust-all-server-certs: true` accepts everything (one
warning per certificate). When the check fails (`ClientSecurity.onServerCertificateRejected`), the
server's chain goes into `rejected/certs`, and the client keeps a *pending rejection*: certificate,
StatusCode, hint and `canTrust` (true only for a trust failure, such as `Bad_SecurityChecksFailed`,
whose issuer is known). It is shown as `rejectedServerCertificate` in `GET /api/connection` and
`pendingRejection` in `GET /api/certificates`, and `index.html` opens its Certificate validation
prompt from it. It is cleared when a session activates, the target changes, or it is trusted.

**Trusting** (Certificates dialog, `POST /api/certificates/trust`): `CertificateService.trust`
answers 403 when `allow-trust-list-change: false` and needs a 40-hex-digit thumbprint.
`ServerTrustStore.trust` moves the certificate to `trusted/certs` and its chain's CA certificates
to `issuer/certs`. `OpcUaConnectionManager.retryNow()` then runs the waiting attempt at once instead
of after the back-off (only while the first connection is still being retried). **Remove trust**
moves a certificate back to `rejected`; an open session stays.

### 2.4 User identity

`identityProvider` gives Milo an `AnonymousProvider` or a `UsernameProvider`; the password is
encrypted with the server certificate. The password lives in memory only (`ConnectionTarget`). It is
masked by `toString()` of `ConnectionTarget`, `OpcUaClientProperties.Identity` and the Connect
request, never written to `connection.json`, and the API returns only the user name. A rejected user
(`Bad_IdentityTokenRejected`, `Bad_UserAccessDenied`) gets a hint and the normal back-off.

### 2.5 Keep-alive and reconnect

| Mechanism | Owner | Default | Effect |
|---|---|---|---|
| Session keep-alive | Milo (defaults kept) | Read of `Server/ServerStatus/State` every 5 s, 5 s timeout | When keep-alives fail, Milo declares the session lost: `handleSessionInactive` sets `RECONNECTING`. |
| Subscription keep-alive | the server (`subscription.max-keep-alive-count`) | empty message after 10 quiet publishing intervals | Feeds the stale check ([5.4](#54-subscription-and-monitoreditem-settings)). |
| First-connection retries | this client (`opcua.reconnect.*`) | 1 s doubling to 30 s | 2.2 |
| Reconnect after a lost session | Milo's session state machine | Milo's own timing; `opcua.reconnect.*` does not apply | Same `OpcUaClient`. Milo re-activates the old session on a new secure channel if the server still has it (`session-timeout-ms`), else creates a new session and calls TransferSubscriptions. |

`handleSessionActive` then logs "existing session re-activated" or "a new session was created" and
counts the reconnect (`reconnects` in `GET /api/connection`, metric `opcua.reconnects`).

### 2.6 Connection states

| State (`model/ConnectionState.java`) | Meaning |
|---|---|
| `CONNECTING` | First attempts to the current target run or wait for `nextRetryAt`. Entered from any state when the Connect dialog picks a target. |
| `CONNECTED` | A session is active. `getClient()` returns the client only now; REST calls that need the server answer 503 otherwise. |
| `RECONNECTING` | The session was lost after it had been active; Milo is reconnecting. |
| `DISCONNECTED` | Not trying: stopped, no matching endpoint, PKI error, remembered user target without password, or **Disconnect** in the web UI. The subscription is dropped. |

Every change publishes `ConnectionStateChangedEvent` (SSE `connection`). Health is DOWN in every
state but `CONNECTED`.

### 2.7 Switching servers at runtime

`POST /api/connection/connect` (the Connect dialog) runs `switchTarget` on the connection thread. A
generation counter makes pending retries and late events of the old client void. The old session
is closed (the server deletes its subscription), the target is saved, and
`ConnectionTargetChangedEvent` is published: the subscription service drops its subscription
(`@Order(1)`). If the **endpoint URL** changed (ignoring the case of scheme and host and a trailing
slash), discovery drops sensors and inventory, or loads the cache if it belongs to the new URL
(`@Order(2)`), and the startup run repeats on the new server. If only security or the user
changed, the new session counts as a reconnect: sensors stay and a rescan checks for differences.
With `allow-endpoint-change: false` these endpoints answer 403.

---

## 3. Discovery

### 3.1 When discovery runs

| Trigger | When | `trigger` in summary and SSE |
|---|---|---|
| Startup | First session activation, if `discovery.run-on-startup: true` or no sensors are known; on `opcua-discovery`. A failed run is retried at the next session activation. | `startup` |
| Periodic rescan | Every `discovery.rescan-interval` (30 s; 0 = off), only while `CONNECTED` | `rescan` |
| Model change event | About 1 s after a `BaseModelChangeEventType` (or subtype) arrives on the Server object; bursts are merged. Needs `discovery.watch-model-changes: true` and a server that accepts the event item. | `model change` |
| Reconnect | About 1 s after every session re-activation, once the startup run has completed | `reconnect` |
| Manual | `POST /api/discovery/run` on the HTTP thread; waits up to 60 s for a running crawl, else 409 | `api` |

All of this is in `SensorDiscoveryService`. Only one crawl runs at a time: a periodic rescan that
meets a running crawl is skipped, a model change or reconnect rescan is queued again. A rescan that
changes nothing is quiet (DEBUG log, no event, no cache write). A result is discarded if the client
switched servers during the crawl.

### 3.2 The crawl

`AddressSpaceCrawler.run` does one run; `AddressSpaceBrowser` wraps Browse and BrowseNext.

1. Each of `discovery.browse-roots` (default `i=85`, Objects) is resolved against the current
   NamespaceArray; an unknown root is reported in the summary's `errors`.
2. Breadth-first, `discovery.browse-batch-size` (50) nodes per Browse request: **forward
   HierarchicalReferences with subtypes**, all NodeClasses, all result fields, at most
   `discovery.max-references-per-node` (1000) per node.
3. Continuation points are followed with BrowseNext until each list is complete. A node that gets
   `Bad_NoContinuationPoints` is browsed again on its own.
4. Each reference goes through `follow`:

| Reference target | What happens | Counted as |
|---|---|---|
| On another server, or in an unknown namespace | skipped | `skippedNodes` |
| Reached with **HasProperty** | recorded in the inventory as metadata of its parent; not browsed further | – |
| `Server` (`i=2253`), `Types` (`i=86`), `Views` (`i=87`) | never followed | `skippedNodes` |
| Other namespace 0 nodes except Objects | skipped while `discovery.skip-namespace-zero: true` | `skippedNodes` |
| Deeper than `discovery.max-depth` (15) | not recorded | `truncatedAtMaxDepth` |
| Browse path matches `discovery.exclude-paths` | not recorded; subtree not browsed unless reachable another way | `excludedNodes` |
| An Object whose type is in `discovery.exclude-types` or a subtype of one (default ServerType, AliasNameCategoryType, BaseEventType, StateMachineType) | not recorded; subtree not browsed. Subtypes need the server's ObjectTypeTree (3.6); without it only the listed types match. `[]` turns it off | `excludedNodes` |
| A **PropertyType** Variable reached through another reference | recorded, not browsed, never monitored | – |
| Already visited | only adds a parent (and, for a Variable, a path) | `duplicateReferences` |
| Anything else | recorded and queued | – |

The visited set means each node is browsed once, so cycles end. Breadth-first order makes the
first recorded path the shortest. A browse path is the chain of BrowseNames from the root, e.g.
`Objects/Simulation/Counter`.

Server and Aliases are therefore skipped twice over: by NodeId or namespace 0, and by type
(ServerType, AliasNameCategoryType), so the type check still catches a copy of them in another
namespace. A vendor's own infrastructure is neither a standard node nor of an excluded type, so it
passes every check: Prosys' `Objects/ServerControl` (type `SimulationControlType`) is discovered
and its 8 variables are monitored. `devices.exclude-paths` keeps it off the Devices page only
(6.3). To skip such an Object in discovery as well, list its path in `discovery.exclude-paths` or
its type name in `discovery.exclude-types`.

5. With the standard device rules on (`devices.detection: standard` and `NAMEPLATE_INTERFACE` in
   `devices.rules`), the crawl then reads **Interfaces**: one batched Browse of forward HasInterface
   references for every Object that owns a variable, and for each of their types and supertypes
   outside namespace 0 (each type once). The result is the `interfaces` field of the node in the
   inventory, used by the device rules (section 6). A failure is reported in `errors` and the run
   goes on without them.

### 3.3 Reading attributes and choosing variables

After the crawl, in Reads of `discovery.read-batch-size` (500):

1. every Variable's DisplayName, Description, DataType, ValueRank, AccessLevel and UserAccessLevel;
2. the values of its `EngineeringUnits` and `EURange` properties, if it has them;
3. classification by `SensorDetector` (section 5), with subtypes from Milo's VariableTypeTree and
   value kinds from its DataTypeTree. Discovery runs on its own thread, so it may wait for these
   trees; if one cannot be read, only exact type matches count and the summary says so;
4. names of reference types and TypeDefinitions: from `WellKnownNodes`, the rest in one Read.

Then `SensorDiscoveryService.run` applies the live-value filter if enabled, replaces both
registries, builds the `DiscoverySummary` and writes the cache.

### 3.4 Node inventory and sensor list

Discovery and monitoring are kept apart: what is discovered never depends on what is monitored.

| | `NodeRegistry` (inventory) | `SensorRegistry` (sensor list) |
|---|---|---|
| Holds | Every recorded node, any NodeClass: NodeId, names, NodeClass, shortest path, all parents, reference, TypeDefinition | The Variables chosen for monitoring (`SensorDefinition`): paths, DataType, value kind, type, units, range, access, detection rule and reason |
| Updated | Replaced by every run | Replaced by every run; `replaceAll` returns added / removed / changed and publishes `SensorsChangedEvent` only if one is not empty |
| On disk | No: empty until the first crawl after a start | Yes: the discovery cache |
| Used by | `GET /api/nodes`, `DeviceService` | The subscription, `GET /api/sensors`, SSE `sensors` |

Both are keyed by the NodeId with namespace URI and swapped atomically.

### 3.5 The discovery cache

`DiscoveryCacheStore` writes `discovery.cache-file` (`./data/discovered-sensors.json`): endpoint
URL, time, last summary and the sensor list. `SensorDiscoveryService` loads it at startup, so the
subscription starts on the first session before the first crawl finishes. It is ignored if written
for another endpoint URL or format version. It is rewritten after every startup or API run and
every rescan that changed something.

### 3.6 Type trees

A type tree is the server's whole type hierarchy, so reading it takes many requests:

* Milo sizes them by the server's OperationLimits, and asks for **one node at a time** when the
  server reports none or 0 ("no limit"). `connection/BatchingOpcUaClient.java` gives it
  `browse-batch-size` nodes per Browse and `read-batch-size` (at most 100) per Read instead. A limit
  the server reports is kept, and a server that refuses a batch is asked for single nodes.
* The ObjectTypeTree decides which Objects are devices, so the device list waits for it.
  `discovery/ObjectTypeTreeReader.java` reads it level by level, without Milo's extra Read for every
  type that has subtypes.

On the OPC Foundation sample server (remote, limits 0) the ObjectTypeTree took about 2 minutes with
one node per request and takes about 3 seconds now; the DataTypeTree took over 4 minutes and takes
about 30 seconds.

It can still take long on a slow server, and Milo makes every caller wait. `discovery/TypeTrees.java`
therefore reads the ObjectTypeTree, VariableTypeTree and DataTypeTree on `opcua-type-trees` threads,
once per `OpcUaClient`. Nothing waits for them without a limit:

* A web request waits at most 3 s (`TypeTrees.WAIT`), then falls back: `NodeAttributeReader`
  reads BrowseNames instead, `DeviceService` recognises folders, alarms and state machines by type
  name.
* A crawl starts all three reads at once and waits at most 15 s for them together
  (`SensorDiscoveryService.TYPE_TREE_WAIT`). Without a tree it runs anyway, with standard types
  only: `exclude-types` matches the listed types but not their subtypes (ObjectTypeTree), the
  detection rules match exact VariableTypes (VariableTypeTree), and value kinds come from the
  built-in DataTypes plus a few standard subtypes such as Duration (DataTypeTree). The log says
  which trees were missing, and the next run (a rescan) uses them once they are read.

Structures of the server's own DataTypes are decoded with Milo's dynamic codecs, which Milo builds
from the whole DataTypeTree and makes every caller wait for. `DataValueMapper.DynamicCodecs` builds
them on a background thread and nobody waits: until they are ready, such a value is passed on
undecoded (encoding id and raw body), and a later value is decoded.

A failed read is retried after 30 s; a new session starts over. Separately, `OpcUaConnectionManager` drops Milo's own cached trees after a
server restart or a NamespaceArray change (4.2).

---

## 4. NodeId change handling

### 4.1 NodeIds are kept with the namespace URI

A NodeId on the wire carries a namespace **index** (`ns=3;i=1008`). The index only means something
together with the server's NamespaceArray and can change when the server restarts; the namespace
**URI** does not. `connection/NodeIdMapper.java` therefore:

* stores every NodeId with the URI: `nsu=http://www.prosysopc.com/OPCUA/SimulationNodes/;i=1008`
  (namespace 0 stays short, `i=85`). This form is used in both registries, the cache file, the API,
  SSE and the pages;
* resolves the URI to the server's **current** index whenever it talks to the server (`toNodeId`):
  Browse, Read, CreateMonitoredItems;
* accepts `ns=` input too; `/api/sensors/{nodeId}` normalises it with the current table.

Give `discovery.browse-roots` as `nsu=` NodeIds where you can: an `ns=` root is resolved by index on
every run, so after an index move it points into another namespace.

### 4.2 On every session activation

`OpcUaConnectionManager.handleSessionActive` does this before publishing
`OpcUaSessionActivatedEvent`, so every listener sees the new numbering:

1. `readNamespaceTable()` reads the NamespaceArray and updates Milo's table (on failure the old
   table is kept, with a warning).
2. `readServerStartTime` reads `ServerStatus.StartTime`.
3. On a reconnect, the server counts as **restarted** when the StartTime changed, or when it is
   unknown and a new session was needed. `logNamespaceChanges` logs every URI that moved, appeared
   or disappeared.
4. Restarted or NamespaceArray changed: `resetTypeCaches` drops Milo's DataType tree (with its
   dynamic structure codecs), VariableType tree and ObjectType tree; they are read again on use.
5. The event carries `reconnect`, `sameSession` and `serverRestarted`. Listeners:
   `SensorSubscriptionService` (4.3; a new session also gets a new value decoder),
   `SensorDiscoveryService` (startup run, or a `reconnect` rescan about 1 s later) and `TypeTrees`
   (forgets its trees for a new session). `index.html` reloads its address space tree when the
   session id changes.

### 4.3 What happens to the subscription

| After the reconnect | Subscription (`SensorSubscriptionService.handleSessionActivated`, `Listener`) |
|---|---|
| Same session re-activated | Continues; the server republishes missed notifications. |
| New session, TransferSubscriptions succeeded | Continues (`transfers` in `GET /api/connection`). |
| Transfer failed (`onTransferFailed`), e.g. after a server restart | A new subscription with **all** items, NodeIds resolved against the new NamespaceArray (`recreations`). The log says which case happened. |
| Expired on the server (`Bad_Timeout`: no Publish for `lifetime-count` intervals) | Recreated the same way. |

A NodeId whose namespace URI is no longer listed is marked `FAILED` (`Bad_NodeIdUnknown`) without
a service call. One whose identifier the server no longer knows is rejected by the server, also
`FAILED`. Failed items are not retried on their own; the reconnect rescan replaces them.

```mermaid
sequenceDiagram
  autonumber
  participant S as OPC UA server
  participant CM as OpcUaConnectionManager
  participant SUB as SensorSubscriptionService
  participant D as SensorDiscoveryService
  participant R as SensorRegistry
  Note over S: restarts: namespace ns=2 becomes ns=3,<br/>node i=1001 becomes i=1050
  CM->>S: (Milo) new secure channel and new session
  CM->>S: Read NamespaceArray, ServerStatus.StartTime
  CM->>CM: StartTime changed: drop Milo's type caches
  CM->>SUB: OpcUaSessionActivatedEvent (new session, server restarted)
  CM->>D: OpcUaSessionActivatedEvent
  SUB->>S: transfer failed: CreateSubscription + all items (nsu= resolved to ns=3)
  S-->>SUB: Bad_NodeIdUnknown for i=1001 (FAILED)
  D->>S: about 1 s later: full crawl
  D->>R: replaceAll: i=1001 removed, i=1050 added
  R->>SUB: SensorsChangedEvent
  SUB->>S: CreateMonitoredItems for i=1050
```

### 4.4 What each kind of change does

| Change on the server | What the client notices | What it does |
|---|---|---|
| Namespace index moved, URI unchanged | NamespaceArray differs | Logs the move, drops Milo's type caches. NodeIds still resolve; the rescan is quiet. |
| Server restarted, same NodeIds | StartTime changed; transfer fails | Drops the type caches, recreates the subscription with all items. The rescan is quiet. |
| A node got a new identifier | Its item fails; the rescan finds the new NodeId | One **removed** plus one **added**: new item; the old reading history is not carried over. |
| A node was deleted | Missing from the next crawl | **removed**: item deleted, `ReadingStore` forgets its readings, SSE `sensors`. |
| A node was added | Found by the next rescan, model change event or reconnect | **added**: item created, SSE `sensors`. |
| A namespace URI disappeared | Its NodeIds cannot be resolved | Items `FAILED` locally; the next rescan removes the sensors. |
| A variable's attributes changed (DataType, unit, paths, …) | Its `SensorDefinition` differs | **changed**: the item is re-created only if its filter must change (e.g. a DataType that becomes numeric gets the deadband). |
| A variable that only a Devices page monitors (on demand, 7.4) got a new identifier or was deleted | Its item fails. Discovery chose neither the old nor the new NodeId, so the rescan has nothing to announce | The old item stays until the page sends its set again: on the next `sensors` event, a new stream, or when a device is opened or closed (the 30 s list reload does not resend an unchanged set). The device index is rebuilt from the new inventory before `sensors` is sent, so the new NodeId is then acquired and the old one released. With `include-all-variables: true` (the default) discovery monitors every readable variable itself, so this is the ordinary renumbering above. |

The diff compares NodeIds, so a renumbered node looks like a deleted node plus a new one. With
`live-values-only` it is also checked for a live value from scratch.

---

## 5. Which data is collected and how it is filtered

This section covers the variables that get a MonitoredItem ("sensors"). Grouping by device is
section 6.

### 5.1 From variable to MonitoredItem

```mermaid
flowchart TD
  V["Variable recorded by the crawl<br/>(not excluded, within max-depth)"] --> P{"HasProperty child<br/>or PropertyType?"}
  P -- yes --> INV["Inventory only<br/>(NodeRegistry)"]
  P -- no --> R{"Detection rule<br/>1-4 matches?"}
  R -- no --> INV
  R -- yes --> L{"live-values-only?"}
  L -- no --> S["SensorRegistry"]
  L -- yes --> LV{"number or boolean,<br/>and updating?"}
  LV -- "no (notLive)" --> INV
  LV -- yes --> S
  S --> M{"within<br/>max-monitored-items?<br/>(on-demand ones first)"}
  M -- yes --> MI["MonitoredItem"]
  M -- no --> LR["LIMIT_REACHED<br/>(listed, not monitored)"]
```

**Properties are never monitored.** HasProperty children (EngineeringUnits, EURange, a nameplate)
are metadata of their parent. So is a PropertyType variable reached another way, e.g. through a
DI-style `Identification` folder that Organizes the nameplate.

With `opcua.subscription.monitor: claimed` (the default in `application.yml`) a discovered variable
is listed but monitored only when claimed: by a VDMS configuration that onboarded it (its active
points, owner `vdms:<configuration id>`) or while a Devices page shows its device. With `all`, every chosen variable
is monitored. A variable discovery does not choose is still monitored **on demand** while a
Devices page shows its device (7.4).

### 5.2 Detection rules

`discovery/SensorDetector.java` applies the rules in order; the first match is stored as
`detectionRule` and `detectionReason`.

| # | `detectionRule` | Test | Enabled by |
|---|---|---|---|
| 1 | `TYPE_DEFINITION` | TypeDefinition is, or derives from, AnalogItemType, AnalogUnitType, TwoStateDiscreteType, MultiStateDiscreteType or DataItemType | always |
| 2 | `ENGINEERING_PROPERTY` | Has a property named `EngineeringUnits` or `EURange` | always |
| 3 | `NAME_HEURISTIC` | Numeric or boolean, readable, BrowseName matches `discovery.fallback.name-pattern` | `discovery.fallback.enabled` (false) |
| 4 | `ANY_VARIABLE` | Readable, whatever its name, type or DataType | `discovery.include-all-variables` (true) |

A fifth value, `ON_DEMAND`, is never set by the detector: it marks a variable discovery did not
choose that is monitored because a Devices page shows its device (7.4).

*Readable* means UserAccessLevel (or AccessLevel, if missing) has CurrentRead; rules 1 and 2 do not
check it. The *value kind* (`model/ValueKind.java`) comes from the DataType's built-in type:
`NUMERIC`, `BOOLEAN`, `STRING` (String, LocalizedText) or `OTHER`. An array ValueRank or an unknown
DataType gives `OTHER`. The value kind decides whether a deadband is requested.

### 5.3 Live values only

With `discovery.live-values-only: true` (default false), `discovery/LiveValueFilter.java` keeps a
selected variable only if its value is a number or boolean (single or 1-D array) **and** its value,
StatusCode or SourceTimestamp changes, judged by fresh Reads (maxAge 0). A new variable is read
every second for up to `discovery.live-value-window` (5 s); a static one is read again at every
rescan; a live one stays without further reads. The left-out count is `notLive`. Details:
[AUTO-DISCOVERY.md §3.3](AUTO-DISCOVERY.md#33-only-sensor-values-the-live-value-filter).

### 5.4 Subscription and MonitoredItem settings

`SensorSubscriptionService` keeps **one** Subscription with one data MonitoredItem per sensor, plus
an event item on the Server object for model change events. Keys under `opcua.subscription`:

| Key | Default | Used for |
|---|---|---|
| `publishing-interval-ms` | 1000 | CreateSubscription; requested and revised values are in `GET /api/connection` |
| `max-keep-alive-count`, `lifetime-count` | 10, 30 | Sent as configured (Milo's own calculation is off); lifetime ≥ 3 × keep-alive |
| `sampling-interval-ms`, `queue-size`, `discard-oldest` | 500, 1, true | Per item; revised sampling interval and queue size are shown per item |
| `trigger` | StatusValue | DataChangeFilter trigger of every data item |
| `deadband-type`, `deadband-value` | Absolute, 0.1 | `NUMERIC` sensors only; `Percent` only for sensors with an EURange |
| `batch-size` | 500 | Items per CreateMonitoredItems call |
| `max-monitored-items` | 10000 | Upper bound: variables monitored on demand first, then the discovered ones in browse-path order; the rest are `LIMIT_REACHED` (warning in the log) |
| `history-size` | 500 | Readings kept per sensor |
| `stale-check-interval-ms` | 2000 | How often the stale check runs |

* **Item changes** (`synchronizeItems`): create items for added sensors, delete those of removed
  ones, and delete and re-create an item only when its filter must change. All others keep running.
* **Rejected filter** (`Bad_MonitoredItemFilterUnsupported`, `Bad_MonitoredItemFilterInvalid`,
  `Bad_DeadbandFilterInvalid`, `Bad_FilterNotAllowed`): the item is created again without a filter.
  Other failures are stored as `FAILED` with the StatusCode and retried only at the next change of
  the sensor list.
* **Stale check** (`opcua-subscription-watchdog`): stale when neither data nor a keep-alive arrived
  for revised publishing interval × revised max keep-alive count × 2 (20 s by default). Health is
  then OUT_OF_SERVICE.

### 5.5 From notification to reading

1. Milo calls `Listener.onDataReceived`; the values are copied and handed to `opcua-data` (queue of
   100,000; on overflow notifications are dropped and counted).
2. `handleData` skips notifications of a replaced subscription and of sensors removed meanwhile.
3. `DataValueMapper.toReading` builds a `SensorReading`: value, DataType, StatusCode (name and hex),
   quality, source and server timestamps, time received, unit.
4. `ReadingStore.add` keeps the latest reading per NodeId and the last `history-size` readings in a
   `RingBuffer`, in memory only. Readings of removed sensors are dropped.
5. Quality changes are logged; a `SensorReadingEvent` goes to `SseBroadcaster`.

**Quality** comes from the StatusCode's severity bits: `GOOD`, `UNCERTAIN` or `BAD` (no StatusCode
means `GOOD`). A Bad value usually comes without a value, so `value` is null and the StatusCode says
why. **Values keep their type**: arrays become lists, matrices nested lists, structures
`{"@type": ..., field: ...}` (decoded with Milo's built-in codecs or the server's own type
definitions); an undecodable structure keeps `@encodingId`, `@encoding` and `@body`. **Fresh
reads** (`GET /api/sensors/{nodeId}/value`, `GET /api/nodes/{nodeId}/value`) bypass the
subscription with a Read at maxAge 0.

### 5.6 How values reach the pages

`web/SseBroadcaster.java` serves `GET /api/stream`. All events go through one `sse-broadcast` thread
with a bounded queue (10,000), so a slow browser never holds up the data path. `index.html` and
`client.html` use it; `devices.html` has a stream of its own with only the readings of the devices
it shows (7.4).

| Event | Sent when | Data | Pages |
|---|---|---|---|
| `snapshot` | A page opens the stream | connection info and the latest reading of every sensor | both fill their views |
| `reading` | Every notification | one `SensorReading` | update the row or chart |
| `connection` | State change, target change, failed connection attempt | `ConnectionInfo`, as `GET /api/connection` | status, session, certificate prompt |
| `sensors` | The sensor list changed | `trigger`, `count`, `added`, `removed`, `changed` | `index.html` reloads the Data Access View; `client.html` reloads and tags rows *new* or *updated* for 60 s |
| `log` | A client log line, INFO and above | `LogEntry` | log panels of `index.html` and `client.html` |
| `keepalive` | Every 15 s | time, state, stale flag, sensor count | keeps proxies from closing the stream; `index.html` re-reads `/api/connection` |

---

## 6. Device detection and device data

The Devices page (`devices.html`) and `/api/devices` show the discovered data grouped by device.
The code is in `device/`: `DeviceService` (cache, API records, fresh reads), `DeviceIndex` (which
device each variable belongs to) and `DeviceClassifier` (the rules). The OPC UA standards behind the
rules are explained in [DEVICE-DETECTION.md](DEVICE-DETECTION.md).

### 6.1 When devices are worked out

* From the **node inventory** of the last discovery run (3.4). Device detection browses nothing
  itself; the only extra server call is the HasInterface browse during discovery (3.2, step 5).
* On demand, when the API is called. The result is cached and rebuilt only when a discovery run
  has changed the inventory or the server's ObjectTypeTree has become available.
* Requests wait for the ObjectTypeTree (3.6) only during the first 3 s of its read. Until it is there, the list says
  `typeTreeLoaded: false`: folders, alarms and state machines are recognised by type name, and
  subtypes of DI's device types are not recognised yet. The page asks again every 5 s until the
  tree is in.

### 6.2 Two modes

| `devices.detection` | Which Objects are devices |
|---|---|
| `standard` (default) | The Objects the rules of 6.3 recognise. Variables that no such device claims fall back to the structure rule. |
| `structure` | Only the structure rule: the nearest Object above each variable that is not a folder, a ParameterSet or a MethodSet. This is the rule the client used before the standard rules; `devices.paths`, `types` and `rules` are ignored. |

### 6.3 Standard mode: which Objects are devices

`DeviceClassifier.classify` looks at every Object in the inventory and skips:

* Objects that are **excluded** or sit inside an excluded Object on their first path: events,
  conditions, alarms and state machines (subtypes of BaseEventType or StateMachineType; by type
  name while the type tree is not read), and `devices.exclude-paths` (default
  `Objects/ServerControl`, Prosys' simulation controls). Nothing below them belongs to a device.
  `devices.exclude-paths` affects device detection only: discovery still records those Objects
  and monitors their variables (3.2).
* Objects below a Variable (metadata of that variable).
* **Entry points**: DI's `DeviceSet`, Machinery's `Machines`, or an Object named `DeviceSet` or
  `Machines` directly below Objects. They only group devices.

The other Objects go through the rules, strongest first; the first that matches wins and is shown
as the device's `detectedBy`, with what it found as `detectedReason`:

| # | `detectedBy` | Test | Example `detectedReason` |
|---|---|---|---|
| 0 | `CONFIGURED` | The browse path matches `devices.paths`, or the type (or a supertype) is in `devices.types`. The only rule that also accepts folders. | `path matches opcua.devices.paths: Objects/Channel1/*` |
| – | | **Folders** (FolderType and subtypes, e.g. DI FunctionalGroupType) and **sub-groups** (ParameterSet, MethodSet, SignalSet, Identification) stop here: they are never devices otherwise. | |
| 1 | `DI_TYPE` | The type is DI ComponentType or a subtype (DeviceType, SoftwareType, vendor device types). | `type PumpType is DI ComponentType or a subtype of it` |
| 2 | `ENTRY_POINT` | A direct child of an entry point. | `child of DI DeviceSet`; on Prosys `child of Objects/DeviceSet (matched by name …)` |
| 3 | `NAMEPLATE_INTERFACE` | Its `interfaces` (own, type, supertypes) include DI IVendorNameplateType or ITagNameplateType, a subtype, or a Machinery nameplate interface. | `implements IVendorNameplateType (HasInterface)` |
| 4 | `IDENTIFICATION` | A child Object named `Identification` holds at least one Property. | `Identification group with 14 properties` |
| 5 | `NAMEPLATE_PROPERTIES` | It has Properties with nameplate names (Manufacturer, Model, SerialNumber, AssetId, …). | `nameplate properties AssetId` |
| 6 | `VENDOR_TYPE` | Its type is outside namespace 0, DI and Machinery, and it owns at least one variable itself, or devices are among its parts (HasComponent): an assembly such as a boiler, whose parts then show it as their parent. | `type MyDeviceType from namespace http://…`; `type BoilerType from namespace …, with the devices CC1001, DrumX001, FCX001 and 3 more as its parts` |
| 7 | `STRUCTURE` | Not a test on Objects: given to the fallback owner of variables no device claims (6.4). | `the nearest Object above its variables that is not a folder` |

Each rule can be switched off by leaving it out of `devices.rules`; the order is fixed.

### 6.4 Which device a variable belongs to

`DeviceIndex.build` walks up from every Variable (and, in standard mode, every Method),
breadth-first over all its parents, so a variable that a Favorites folder also organizes still
finds its device:

```mermaid
flowchart TD
  V["Variable or Method"] --> M{"Below another Variable?"}
  M -- yes --> X["Metadata: no device"]
  M -- no --> W["Next parent, breadth-first"]
  W --> D{"A device of 6.3?"}
  D -- yes --> OWN["Member of that device"]
  D -- no --> F{"Folder, sub-group<br/>or entry point?"}
  F -- yes --> W
  F -- no --> E{"Excluded, or inside<br/>an excluded Object?"}
  E -- yes --> X2["No device"]
  E -- no --> P["Plain Object: remember the nearest,<br/>it is a part of a device above"] --> W
  W -- "no parents left" --> S{"A plain Object was passed<br/>and STRUCTURE is on?"}
  S -- yes --> SD["Member of that Object,<br/>a STRUCTURE device"]
  S -- no --> O["Outside devices<br/>(counted in variablesOutsideDevices)"]
```

* A member's **name** is its path below the device: `ParameterSet/CHWFlowRate`, `Motor/RPM` (a
  folder), `Parameter/Power` (a plain Object that is a part).
* Only devices found by a rule claim variables through parts. A STRUCTURE device takes only the
  variables that have no device above them, so the result does not depend on discovery order.
* A Method never creates a STRUCTURE device on its own.
* **Sub-devices**: a device inside another one (a DI module in a device) is listed on its own,
  with `parentDevice` set to the nearest device above it. A device that has only sub-devices and
  no variables of its own is listed too, so the parent exists in the list.
* In `structure` mode the walk stops at the first Object that is not a folder, ParameterSet or
  MethodSet (or returns no device if that Object is excluded); methods are not listed.

### 6.5 Roles and the data the API returns

| Role | Test | Shown as |
|---|---|---|
| `PROPERTY` | Reached with HasProperty, or type PropertyType. `identification: true` when it has a nameplate name or sits in an Identification group. | **Properties** panel, nameplate ones marked |
| `VALUE` | Any other Variable | **Live data** table |
| `METHOD` | A Method (standard mode) | **Methods** list (not called) |

* `GET /api/devices`: every device with path, type, `detectedBy`, `detectedReason`,
  `parentDevice` and counts; plus `detection`, `variablesOutsideDevices`, `discoveredAt` and
  `typeTreeLoaded`.
* `GET /api/devices/{nodeId}`: the device Object's attributes and the current values of all its
  properties and data variables, read **fresh in one batched Read**. When the read fails (not
  connected), the last monitored values are returned with `readError` set.
* `GET /api/devices/{nodeId}/values`: the fresh values only. The page calls it for **Read now**,
  and every 5 s only for values that do not stream live (7.4), or for all of them while its live
  stream is down.

### 6.6 What the Devices page shows, and what it leaves out

The page lists only top-level devices; a device whose `parentDevice` is set is shown inside that
device, under **Parts**, at every level (Boiler #1 → Pipe1001 → FTX001). Opening a device shows an
info bar with its name, type, rule, path and properties, then its own values as round tiles (ring
colour by kind and quality), then its parts. A device without variables of its own (an assembly)
shows only its parts. The filter matches a device, its path, type or variable names; a part that
matches is shown inside its parents, which open on the way.


| Left out | Why | Where it still is |
|---|---|---|
| Server, Aliases, events, alarms, state machines | not discovered: Server and Aliases by NodeId and namespace 0, all of them by `discovery.exclude-types` (3.2); also the exclusion of 6.3 | Address-space tree on the main page (browsed live) |
| Objects on `devices.exclude-paths` (default `Objects/ServerControl`) | never devices (6.3) | still discovered and monitored: main page, `/api/sensors` |
| Variables below folders only, or below excluded Objects | no device above them | `variablesOutsideDevices`; main page and `/api/nodes` |
| Metadata of variables (EngineeringUnits, EURange, …) | below a Variable | shown with the variable (unit, range) |
| Properties as live values | properties are never monitored (5.1) | read fresh when a device is opened |

### 6.7 Going back to the old behaviour

No code change is needed:

* `opcua.devices.detection: structure` (environment: `OPCUA_DEVICES_DETECTION=structure`) gives
  the device grouping the client had before the standard rules.
* `opcua.discovery.exclude-types: []` (environment: `OPCUA_DISCOVERY_EXCLUDE_TYPES=` with an empty
  value) makes discovery record events, alarms and state machines again; the Server object, Types
  and Views stay skipped either way.

### 6.8 Devices for VDMS

A VDMS configuration is one device with all its parts (`vdms/VdmsDevices.java`):

* `GET /api/vdms/devices` lists every device with no device above it (`parentDevice` is null), with
  the devices below it as its parts: `Boiler #1` with `CCX001`, `FCX001`, `LIX001`, `FTX001`, … Folders
  whose variables belong to no device are listed on their own, so every variable can still be
  onboarded.
* Both answers say `typesPending: true` until the ObjectTypeTree is read (or could not be). Before
  that, `DrumX001` and `PipeX001`, whose types are subtypes of FolderType, count as parts. VDMS keeps
  waiting in step 2, refuses to save, and adds no parts to a configuration while it is true. Each
  answer is made from one `DeviceService.snapshot()`, so the tree arriving meanwhile cannot mix the
  devices from before and after it.
* `GET /api/vdms/device?nodeId=` gives the device and each part as an `opcua_asset` with its own
  variables (the device's members, properties included, methods not), `parentNodeId` linking each
  part to the part it is in, and the current values of all of them, read in one batch. Each part's
  `node_info` describes it as a device (its nameplate is read from the server, one read per part). An
  Object that is no device is read as one part with the Variables directly under it: the shape of a
  configuration made from a folder before devices were listed.

Device detection is too generous to sort that list (rule 6 takes test data for devices), so
`FolderClassifier` gives each folder (an Object with Variables directly under it) a `category` with
`rule`, `reason` and `evidence`: `DEVICE`, `SYSTEM` (test data, memory, alarms), `METADATA` (a
nameplate) or `UNKNOWN`. A device takes the category of its folders: `DEVICE` when one of them is,
else `UNKNOWN`, else `SYSTEM` or `METADATA`. The rules are in
[DEVICE-DETECTION.md, section 8](DEVICE-DETECTION.md#8-which-folders-hold-device-values).

The result is computed and cached with the device index (6.1), so it follows every discovery run. If it
fails, every folder is `UNKNOWN` and the devices are not affected; if the devices cannot be worked out,
every folder is listed on its own. Nothing else reads it: monitoring, forwarding and writing do not
depend on it.

---

## 7. Per-sensor handlers

A handler is logic attached to particular sensors. The configured ones forward readings to another
application over HTTP (`opcua.handlers`, README section 12). Each open Devices page also gets one,
at runtime, for the devices it shows (7.4). With no handler configured and no Devices page open,
none of this runs.

### 7.1 The pieces

| Piece | File | Job |
|---|---|---|
| `SensorHandler` | `handler/SensorHandler.java` | the interface: `name`, `matches(SensorDefinition)`, `offer(ForwardedReading)` (must never block), `status`, `start`, `stop` |
| `HttpForwardHandler` | `handler/HttpForwardHandler.java` | one per entry of `opcua.handlers`: buffer, batches, POST, retries |
| `HandlerDispatcher` | `handler/HandlerDispatcher.java` | starts the handlers, keeps the map sensor → handlers, hands each reading to its handlers |
| `ForwardedReading` | `handler/ForwardedReading.java` | what is sent: the reading plus server, paths, unit and device |
| Status | `api/HandlerController.java`, `handler/HandlerStatus.java` | `GET /api/handlers`, gauges `opcua.handler.*` |
| Devices page handler | `device/DeviceLiveService.java`, `device/DeviceLiveSession.java` | one per open page: the variables of the devices it shows, sent over its SSE stream (7.4) |

Handlers come from three places: the settings (one `HttpForwardHandler` each), any Spring bean
that implements `SensorHandler`, and `HandlerDispatcher.register` at runtime (the Devices pages;
`unregister` detaches them).

### 7.2 Which sensors a handler gets

```mermaid
sequenceDiagram
  participant REG as SensorRegistry
  participant D as HandlerDispatcher (opcua-handlers thread)
  participant DEV as DeviceService
  participant H as handler
  REG->>D: SensorsChangedEvent (after each discovery that changed the list)
  D->>D: for every sensor: the handlers whose matches() is true
  D->>DEV: devicesByVariable() (every 30 s as well)
  D->>D: publish the new map sensor → handlers (immutable)
  D->>H: offer(latest reading) for sensors that are new to it
```

* `matches` of a forwarding handler: one of the sensor's paths matches one of `paths` (the glob
  syntax of `exclude-paths`, `discovery/BrowsePathPattern.java`), or its NodeId is in `node-ids`.
  A sensor reachable on several paths matches if any of them does.
* The map is rebuilt on its own thread, so discovery and the data thread never wait for it. It is
  replaced as a whole; readings in between use the old one.
* The device of each sensor comes from `DeviceService.devicesByVariable()` (section 6.4). It is
  asked again every 30 s, because the grouping can change once the server's type trees are read.
* A handler newly attached to a sensor (a new sensor, a handler that matches it after a rescan,
  or a handler registered at runtime) gets the sensor's latest reading from `ReadingStore` at
  once, so it does not wait for the next change of a value that rarely changes. Handlers that
  already had the sensor do not get it again.

### 7.3 From reading to the other application

```mermaid
flowchart LR
  N["notification<br/>(opcua-data thread)"] --> E["SensorReadingEvent"]
  E --> D["HandlerDispatcher.onReading<br/>map lookup"]
  D -- "offer: queue.offer,<br/>drop the oldest if full" --> Q[("buffer<br/>buffer-capacity")]
  Q --> S["sender thread handler-&lt;name&gt;<br/>batch-size or flush-interval-ms"]
  S -- "POST JSON" --> T["target application"]
  T -- "2xx" --> S
  T -- "error / no answer" --> R["same batch again after<br/>1 s, 2 s, 4 s … max-backoff-ms"]
  R --> S
```

* `onReading` runs on the `opcua-data` thread (section 5.5). It looks up the sensor's handlers and
  calls `offer`, which only puts the reading into the handler's bounded queue. A slow or unreachable
  target never slows down the subscription.
* The sender thread waits up to `flush-interval-ms` for a first reading, then fills the batch until
  `batch-size` or the end of the interval, and POSTs it. All waits are cut into 200 ms slices, so a
  stop is noticed quickly.
* A failed request keeps its batch and retries it with growing back-off; nothing behind it is sent
  first, so the order stays. Meanwhile new readings queue up; a full queue drops its oldest reading
  (counted in `dropped`).
* The first success after a failure is followed at once by the **snapshot**: the latest reading of
  every matched sensor, sent in batches ahead of the queue (so a full queue cannot drop it). A
  target that was restarted gets the values that never change. The backlog that follows may be
  older than the snapshot: a target should compare `sourceTimestamp` before replacing a newer
  latest value.
* `stop` sends what is left for at most 2 s. The dispatcher's `SmartLifecycle` phase is below the
  subscription service's: it starts before the first reading and stops after the last one.

Delivery is therefore at most once, in order, with a bounded loss when the target is down longer
than the buffer lasts. Readings are not written to disk on the client side.

### 7.4 The Devices page's live stream

Every open Devices page is a handler of its own, registered at runtime
(`device/DeviceLiveService.java`, `device/DeviceLiveSession.java`). This section is the summary;
[LIVE-STREAM.md](LIVE-STREAM.md) has the details, examples of every message and the failure cases.

```mermaid
sequenceDiagram
  participant P as devices.html
  participant L as DeviceLiveService
  participant D as HandlerDispatcher
  participant R as SensorRegistry
  participant S as SensorSubscriptionService
  P->>L: GET /api/devices/live (SSE)
  L->>D: register(session)
  L-->>P: hello {session, connection}
  P->>L: PUT /api/devices/live/{session} {devices: [open, visible devices]}
  L->>L: the devices' data variables (DeviceService.dataVariables)
  L->>L: read those discovery did not choose once (DataType, can they be read?)
  L->>R: acquire(session, those variables): rule ON_DEMAND
  R->>S: SensorsChangedEvent "on demand": MonitoredItems added
  R->>D: SensorsChangedEvent: routes rebuilt, the session now matches its variables
  D-->>P: current value of each watched variable, then every new reading
  P->>L: PUT … {devices: []}, or the page closes
  L->>R: release / releaseAll(session): MonitoredItems removed if no page needs them
```

* The session's `matches` is "is this one of the watched variables", so the stream carries only
  those readings, as `ForwardedReading` JSON. Readings go through the `devices-live` thread with a
  bounded queue (20,000): a slow page never holds up the data path; a full queue drops and counts.
* **On demand**: the registry keeps, next to what discovery chose, the variables that owners
  (sessions) asked for, with the owners of each. `replaceAll` (discovery) leaves them alone; the
  last owner letting go removes one. They come first in `SensorRegistry.prioritized()`, which the
  subscription uses for `max-monitored-items`, because a user is looking at them. A variable
  discovery also chooses keeps discovery's definition. `GET /api/sensors` lists them with rule
  `ON_DEMAND`.
* Not asked for: variables whose read returned `Bad_NotReadable`, `Bad_UserAccessDenied`,
  `Bad_NodeIdUnknown` or `Bad_AttributeIdInvalid`. They are returned in `notMonitored`, and the
  page reads them every 5 s.
* The page sends the watched set again (at most every 200 ms) when a device is opened or closed,
  the filter changes, the device list reloads, the stream reconnects or the session comes back.
  `sensors` events with the trigger "on demand" are not passed to the pages, so opening a device
  does not make every page reload its list.
* A closed page is noticed at the next event sent to it (a reading, or the keep-alive every 15 s):
  the session is unregistered and its variables released. A server switch releases every
  session's variables; the pages send their devices again once connected.
* Limits: 20 sessions (503 for more; the page tries again every 10 s), 2000 variables per
  session (the rest are returned in `notMonitored` and read every 5 s). Properties are not watched:
  the page reads them when a device is opened and with **Read now**.

---

## 8. Where to look in the code

| If you want to change … | Look at |
|---|---|
| A default or a validation rule | `resources/application.yml`, `config/OpcUaClientProperties.java` |
| Which endpoint is chosen | `connection/EndpointSelector.java` |
| The connection sequence, back-off, URL rewrite | `OpcUaConnectionManager.attemptConnect`, `backoffMillis`, `maybeRewriteEndpointUrl` |
| What happens on session activation (NamespaceArray, restart detection) | `OpcUaConnectionManager.handleSessionActive`, `resetTypeCaches`, `logNamespaceChanges` |
| Switching servers, the remembered server | `OpcUaConnectionManager.switchTarget`, `connection/ConnectionTargetStore.java` |
| Certificates and trust | `connection/ClientSecurity.java`, `ServerTrustStore.java`, `CertificateService.java` |
| Error messages and hints | `connection/ConnectionFailureHints.java` |
| The NodeId text format | `connection/NodeIdMapper.java` |
| When discovery runs, debounce, quiet rescans | `discovery/SensorDiscoveryService.java` |
| What the crawl follows, skips and reads | `AddressSpaceCrawler.follow`, `isExcluded`, `readVariableAttributes`; `AddressSpaceBrowser` |
| Which variables are monitored | `discovery/SensorDetector.java`, `discovery/LiveValueFilter.java` |
| The diff, the inventory, the cache | `SensorRegistry.replaceAll`, `discovery/NodeRegistry.java`, `discovery/DiscoveryCacheStore.java` |
| How long web requests wait for type trees | `discovery/TypeTrees.java` |
| Subscription parameters, filters, item changes, reconnects | `SensorSubscriptionService.createSubscription`, `filterFor`, `synchronizeItems`, `handleSessionActivated` |
| Model change events | `subscription/ModelChangeEvents.java`, `SensorSubscriptionService.watchModelChanges` |
| Value, quality and structure conversion; history | `subscription/DataValueMapper.java`, `ReadingStore.java` |
| SSE events | `web/SseBroadcaster.java` |
| Which Objects are devices, the rules | `device/DeviceClassifier.java`; settings `devices.detection`, `paths`, `types`, `rules` |
| Which device a variable belongs to, sub-devices, roles | `device/DeviceIndex.java` (`build` for each mode) |
| Type checks for the device rules, the device API | `DeviceService.kinds`, `DeviceService.details` |
| Infrastructure skipped by type; type names in settings | `discovery.exclude-types`, `discovery/TypeRefs.java` |
| Interfaces read during discovery | `AddressSpaceCrawler.readInterfaces`, `AddressSpaceBrowser.interfacesOf` |
| Which sensors a handler gets, routing, the device per sensor | `handler/HandlerDispatcher.java` (`rebuild`, `onReading`); settings `handlers` |
| Batching, retries, buffer, snapshot | `handler/HttpForwardHandler.java` (`run`, `fill`, `send`, `sendSnapshot`) |
| The Devices page's live stream, on-demand monitoring | `device/DeviceLiveService.java` (`watch`), `SensorRegistry.acquire`, `release`, `prioritized` |
