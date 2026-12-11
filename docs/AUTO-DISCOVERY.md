# Automatic discovery of added and removed nodes

This document explains how the client keeps its sensor list in step with the OPC UA server while
it runs. A variable with a **sensor value** that is added anywhere in the address space appears in
the UI and starts delivering values without a restart, whatever its depth, name, type or DataType.
A deleted variable disappears the same way. Static values (configuration, set points, test data)
are left out.

* [1. The problem](#1-the-problem)
* [2. What was changed](#2-what-was-changed)
* [3. How it works](#3-how-it-works)
* [4. Configuration](#4-configuration)
* [5. Try it](#5-try-it)
* [6. Result against the Prosys Simulation Server](#6-result-against-the-prosys-simulation-server)
* [7. Files changed](#7-files-changed)
* [8. Limitations and trade-offs](#8-limitations-and-trade-offs)

---

## 1. The problem

A variable `Test` was added to the Prosys OPC UA Simulation Server while the client was running:

| | |
|---|---|
| NodeId | `nsu=http://www.prosysopc.com/OPCUA/SimulationNodes/;i=1008` (`ns=3;i=1008`) |
| Path | `Objects/Simulation/Test` |
| TypeDefinition | `BaseDataVariableType` |
| Value / DataType when created | `null` / `null` |

It never showed up in the UI. There were two reasons, and either one alone was enough to hide it.

1. **Discovery ran only at startup or on request.** The crawl ran when the first session became
   active and on `POST /api/discovery/run`, and at no other time. A running client never looked at
   the address space again, so a node added later stayed invisible until a restart or a manual
   run.
2. **The selection rules could not match it.** A variable became a sensor only through one of
   these rules:
   * its TypeDefinition is `AnalogItemType`, `DataItemType` or a related type;
   * it has an `EngineeringUnits` or `EURange` property;
   * its name matches the fallback pattern. For Prosys this was
     `(?i)counter|random|sawtooth|sinusoid|square|triangle|constant`.

   `Test` is a plain `BaseDataVariableType` with no properties, and its name matches nothing. A
   restart or a manual run would therefore still have skipped it. In addition, the browse root
   was limited to the `Simulation` folder, so a variable anywhere else would have been missed
   whatever its name.

A first fix monitored every readable variable below Objects. `Test` appeared, but so did 400
static nodes: Prosys' test data, server control flags and alarm settings. The goal was then
refined: **every variable that has a sensor value, wherever it is, and nothing else.** Section
3.3 shows how a sensor value is told apart from a static one.

## 2. What was changed

| Goal | How |
|---|---|
| Notice that the address space changed | Two independent triggers:<br>(a) a **periodic rescan** every `rescan-interval` (30 s by default, 10 s in `.env`);<br>(b) an **event subscription to model change events** on the Server object. A `GeneralModelChangeEvent` triggers a rescan about 1 s later.<br>Added later: (c) a rescan about 1 s after every **reconnect**, for changes (or a server restart with renumbered nodes) while the client was away. |
| Find variables regardless of path, name, type or DataType | Crawl from `i=85` (the Objects folder) and set **`include-all-variables: true`**, which adds a 4th detection rule, `ANY_VARIABLE`: every readable variable qualifies. |
| …but only the ones with sensor values | **`live-values-only: true`** keeps a variable only if it is a numeric or boolean scalar **whose value is updating** (value, status or source timestamp changes). Static configuration and test data are dropped, wherever they are and whatever their type. |
| Keep unwanted subtrees out, if needed | **`exclude-paths`**: browse-path globs such as `Objects/ComplianceNodes` or `**/Alarms`. Matching subtrees are not browsed at all.<br>Added later: **`exclude-types`** skips server infrastructure by its type, subtypes included (by default ServerType, AliasNameCategoryType, BaseEventType and StateMachineType: events, alarms and state machines are not monitored). `[]` turns it off. |
| Change only what changed | The registry computes a **diff** (added, removed, changed). If the diff is empty, nothing happens. Otherwise the subscription **creates and deletes only the affected MonitoredItems**, and re-creates any item whose filter must change, e.g. when a DataType goes from `null` to `Double`. |
| Show it live | The SSE `sensors` event now carries `added`, `removed` and `changed`. The client view tags new rows with **new**, and the discovery panel shows the rescan schedule and the model change event status. |

## 3. How it works

### 3.1 The two triggers

```mermaid
sequenceDiagram
  autonumber
  participant S as OPC UA server
  participant SUB as SensorSubscriptionService
  participant D as SensorDiscoveryService<br/>(thread opcua-discovery)
  participant R as SensorRegistry
  participant UI as Browser (SSE)

  Note over S: a variable is added or deleted
  alt the server sends model change events
    S-->>SUB: GeneralModelChangeEvent (event item on the Server object)
    SUB->>D: AddressSpaceChangedEvent
    D->>D: wait 1 s, merge bursts into one rescan
  else the server sends nothing
    D->>D: periodic timer (rescan-interval)
  end
  D->>S: Browse / BrowseNext / Read (full crawl from browse-roots)
  opt live-values-only
    D->>S: Read Value again (keep only values that are updating)
  end
  D->>R: replaceAll(sensors)
  R->>R: diff: added / removed / changed
  alt nothing changed
    Note over R,D: no event, no cache write, DEBUG log only
  else something changed
    R->>SUB: SensorsChangedEvent
    SUB->>S: CreateMonitoredItems / DeleteMonitoredItems (only the difference)
    R->>UI: SSE "sensors" {added, removed, changed}
    UI->>UI: reload /api/sensors, tag the new rows
    S-->>SUB: first value of the new MonitoredItem
    SUB->>UI: SSE "reading"
  end
```

**Model change events** (OPC UA Part 3, *ModelChangeEvents*). Servers that support them fire a
`BaseModelChangeEventType`, or its subtype `GeneralModelChangeEventType`, from the Server object
(`i=2253`) when nodes or references are added or deleted. The client watches for them with
an **event MonitoredItem** on the Server object, created in the same subscription as the data
items:

* *select clause*: `EventType`, `Time` and `Changes`. `Changes` is an array of
  `ModelChangeStructureDataType` (affected node, its type, and a verb mask: NodeAdded,
  NodeDeleted, ReferenceAdded, ReferenceDeleted, DataTypeChanged);
* *where clause*: `OfType(BaseModelChangeEventType)`, so alarms and other events are filtered out
  on the server.

The event only says *that* something changed. The client then does a full rescan instead of
trusting the change list. That way it also handles servers that send `BaseModelChangeEventType`
with no details, and changes that the event does not describe, such as a new variable inside a
new folder. A burst of events (Prosys adding a folder with ten variables, say) results in **one**
rescan: requests are merged for 1 s, and a rescan requested while one is running is run again
afterwards.

If the server rejects the event item, the client logs it once, removes the item, and relies on
the periodic rescan. `/api/discovery` then reports
`changeDetection.modelChangeEvents = "not supported by the server (...)"`.

**The periodic rescan** is the safety net for servers that do not send model change events. Many
gateways and simulators do not. It runs every `rescan-interval`, only while connected, on the
discovery thread. Rescans use the same crawler as the startup run.

### 3.2 Generic selection: rule 4

The detector applies its rules in order; the first match wins and is recorded as
`detectionRule` / `detectionReason` in `/api/sensors`:

| # | Rule | Enabled by |
|---|---|---|
| 1 | `TYPE_DEFINITION`: TypeDefinition is, or derives from, `AnalogItemType`, `TwoStateDiscreteType`, `DataItemType`, ... | always |
| 2 | `ENGINEERING_PROPERTY`: has an `EngineeringUnits` or `EURange` property | always |
| 3 | `NAME_HEURISTIC`: numeric or boolean, readable, name matches `fallback.name-pattern` | `fallback.enabled` |
| 4 | `ANY_VARIABLE`: **any readable variable** (AccessLevel has CurrentRead), whatever its name, TypeDefinition, DataType or value kind | **`include-all-variables`** |

Rule 4 is last on purpose. A variable that matches a more specific rule keeps its informative
reason, such as "TypeDefinition is AnalogItemType". Only the rest are labelled
`Readable variable (numeric|boolean|string|other), include-all-variables`.

Added later: `detectionRule` can also be `ON_DEMAND`. That is not a detector rule: it marks a
variable none of the rules chose that is monitored while a Devices page shows its device
([LIVE-STREAM.md §6](LIVE-STREAM.md#6-on-demand-monitoring)).

Rule 4 also takes variables with a `null` DataType or value, such as `Test` right after it was
created, and strings or arrays. Their values are shown as text. A numeric variable gets the
configured deadband filter; others get a plain data change filter.

Variables that are **HasProperty** children (EngineeringUnits, EURange, ...) are still never
sensors; they are metadata of their parent. The same holds for a variable of **PropertyType** that
is reached through another reference: a DI-style `Identification` folder Organizes the nameplate
properties (Manufacturer, SerialNumber, ...) of its device. It is listed in the inventory, but not
browsed further or monitored.

### 3.3 Only sensor values: the live-value filter

Rule 4 on its own selects every readable variable. On Prosys that is 410 nodes, almost all of
them static: the `ComplianceNodes` test data (every DataType, array and value rank), the
`ServerControl` flags, and the alarm settings of `MyDevice`. Their metadata does not tell them
apart from sensors. The `ComplianceNodes/AnalogItems` are even of type `AnalogItemType`, so rule 1
would select them too.

What distinguishes a sensor value is that **it is updating**. With `live-values-only: true`, the
variables chosen by rules 1–4 pass through `LiveValueFilter` and are kept only if:

1. the value is a **number or boolean, as a single value or a 1-D array**:
   * if the declared DataType is numeric or Boolean, that is enough;
   * if the declaration doesn't say (a generic `BaseDataType`, no DataType at all, or an array
     ValueRank), the **value actually read** decides.

   Text, dates, structures, multi-dimensional arrays and `null` values are not sensor readings;
2. the **value, StatusCode or SourceTimestamp changes**. The SourceTimestamp counts as well, so a
   sensor that reports a steady 21.5 °C with fresh timestamps is live too. Arrays are compared
   **by content**. A static array therefore stays out, although every Read returns a new array
   object.

The second half of point 1 matters for variables added by hand in Prosys:

| Prosys variable | Declared | Value read | Result |
|---|---|---|---|
| `Simulation/Trial` | no specific DataType | 0.27 → 0.80 → … | kept: `live value (number, generic DataType)` |
| `Simulation/Constant/T3` | ValueRank OneDimension (an array of 4) | `[1.73, 1.73, 1.73, 1.73]` → … | kept as **one sensor showing the whole array**: `live value (array of numbers)` |
| `Simulation/Test` | AnalogUnitType, no DataType | `null` | left out: nothing to read; picked up at the next rescan once it gets a number |

A Prosys simulation writes the same signal value into every element of an array variable, which
is why T3's four numbers are equal. Variables like these keep `valueKind: OTHER`, so their
MonitoredItem has **no deadband**. Servers usually reject a deadband on a generic DataType or an
array.

How the change is observed (Read of the Value attribute with `maxAge = 0`, i.e. fresh from the
source):

| Situation | What happens |
|---|---|
| Variable not seen before (startup, or newly added) | read, then read again every second for up to `live-value-window` (5 s); kept as soon as one read differs |
| Seen before and static so far | read once per rescan and compared with the previous rescan's read, so values that change only every few minutes are picked up by a later rescan |
| Already found live | kept without further reads for as long as discovery reports it. A sensor whose value pauses does not vanish |
| Deleted from the server | forgotten; if it comes back, it is checked from scratch |

Kept sensors get `; live value` appended to their `detectionReason`. When the value decided, the
note says which kind: `(number, generic DataType)`, `(boolean, generic DataType)`,
`(array of numbers)` or `(array of booleans)`. The summary reports the
left-out count as `notLive`; the UI shows it as "Without live value". The filter runs on the
discovery thread; with the 5 s window the startup run takes about 5 s longer, and rescans stay
around 160 ms.

### 3.4 Excluding subtrees

`exclude-paths` takes globs over the browse path. A browse path is the chain of BrowseNames
from the Objects folder, as shown under the item name in the UI:

| Pattern | Matches |
|---|---|
| `Objects/ComplianceNodes` | exactly that node, and so its whole subtree, because the crawler stops there |
| `Objects/*Control` | `*` = any characters within **one** segment: `Objects/ServerControl` |
| `**/Alarms` | `**` = any number of segments: an `Alarms` node at any depth |
| `Objects/Line?` | `?` = one character: `Objects/Line3`, not `Objects/Line10` |

An excluded node is not browsed, so its subtree costs no Browse or Read calls. Excluded nodes are
counted in the summary (`excludedNodes`). A node reachable via a second, non-excluded path is
still found through that path. Invalid patterns stop the application at startup with a
validation message.

### 3.5 Diff and incremental subscription update

`SensorRegistry.replaceAll` compares the new result with the current set by NodeId:

* **added**: NodeId not known before;
* **removed**: known before, not found now;
* **changed**: same NodeId, but a different definition (DataType, paths, engineering units,
  detection rule, ...).

If all three are empty, which is the normal case for a rescan, **no event is published**: the
subscription, the cache file and the browsers are not touched, and only a DEBUG line is logged.
Otherwise a `SensorsChangedEvent` goes to:

* `SensorSubscriptionService.synchronizeItems`: `CreateMonitoredItems` for added sensors,
  `DeleteMonitoredItems` for removed ones, and delete plus create for sensors whose filter
  changed (a DataType change from `null` to `Double` turns on the deadband). **All other items
  keep running untouched**: no gap in their data and no new initial values.
* `SseBroadcaster`: the SSE `sensors` event.
* The cache file `data/discovered-sensors.json` is rewritten.

### 3.6 Threads and locking

The original spec says no blocking on Milo threads, and this design keeps to it:

| Step | Thread |
|---|---|
| The model change event arrives | Milo's subscription callback: the fields are copied and handed over at once |
| `AddressSpaceChangedEvent` is published | `opcua-data` (the client's own data executor) |
| Debounce, periodic timer and the crawl itself | `opcua-discovery` (a single-thread `ScheduledThreadPoolExecutor`) |
| `CreateMonitoredItems` / `DeleteMonitoredItems` | `opcua-subscription-control` |

Only one discovery runs at a time. A rescan that finds discovery already running is skipped
(periodic) or queued again (model change). `POST /api/discovery/run` waits up to 60 s for a
running rescan to finish and then runs its own crawl.

### 3.7 Live UI

The SSE `sensors` event, sent only when something changed:

```json
{ "trigger": "rescan", "count": 8,
  "added": ["nsu=http://www.prosysopc.com/OPCUA/SimulationNodes/;i=1009"],
  "removed": [], "changed": [] }
```

`trigger` is `startup`, `api`, `rescan` (periodic), `model change` or `reconnect` (after every
session re-activation; counted in `changeDetection.reconnectRescans`).

* **Client view** (`/client.html`):
  * reloads `/api/sensors` and marks added rows with a **new** tag and changed rows with
    **updated**, for 60 s;
  * the Discovery panel refreshes every 5 s and shows *Periodic rescan* (interval, count, last
    and next run), *Model change events* (subscribed or not, events received), *Last model
    change* (time and the change list) and *Last sensor change*.
* **Overview** (`/`): reloads the table and shows `last change: rescan (+1 / −0 / ~0 changed)`.

`GET /api/discovery` has a new `changeDetection` block:

```json
"changeDetection": {
  "modelChangeEvents": "subscribed",
  "details": {
    "rescanIntervalSeconds": 10, "lastRescanAt": "2026-12-07T11:18:17.41Z",
    "nextRescanAt": "2026-12-07T11:18:27.41Z", "rescans": 3, "watchModelChanges": true,
    "modelChangeEventsReceived": 0, "lastModelChangeAt": null, "lastModelChanges": []
  }
}
```

## 4. Configuration

New properties under `opcua.discovery` (defaults from `application.yml`):

```yaml
opcua:
  discovery:
    browse-roots: ["i=85"]         # start of the crawl; i=85 = the whole Objects folder
    include-all-variables: true    # every readable variable is monitored (rule 4); false: rules 1-3 only
    exclude-paths: []              # browse-path globs to skip, e.g. ["Objects/ComplianceNodes", "**/Alarms"]
    exclude-types: ["i=2004", "i=23456", "i=2041", "i=2299"]  # infrastructure types with subtypes; [] = off
    rescan-interval: 30s           # 0 = off; otherwise at least 1s
    watch-model-changes: true      # subscribe to model change events on the Server object
    live-values-only: false        # true: keep only numeric/boolean variables whose value is updating
    live-value-window: 5s          # how long a newly found variable is watched for a change (0–60 s)
```

As environment variables, e.g. in `.env` for Docker Compose:

| Property | Environment variable |
|---|---|
| `browse-roots` | `OPCUA_DISCOVERY_BROWSE_ROOTS` (comma-separated) |
| `include-all-variables` | `OPCUA_DISCOVERY_INCLUDE_ALL_VARIABLES` |
| `exclude-paths` | `OPCUA_DISCOVERY_EXCLUDE_PATHS` (comma-separated) |
| `exclude-types` | `OPCUA_DISCOVERY_EXCLUDE_TYPES` (comma-separated; empty = off) |
| `rescan-interval` | `OPCUA_DISCOVERY_RESCAN_INTERVAL` (`10s`, `1m`, `0`) |
| `watch-model-changes` | `OPCUA_DISCOVERY_WATCH_MODEL_CHANGES` |
| `live-values-only` | `OPCUA_DISCOVERY_LIVE_VALUES_ONLY` |
| `live-value-window` | `OPCUA_DISCOVERY_LIVE_VALUE_WINDOW` (`5s`) |

The `.env` used for the Prosys Simulation Server is generic: no folder and no name pattern. It
looks everywhere and keeps what has a sensor value.

```properties
OPCUA_ENDPOINT_URL=opc.tcp://ABHAYGAN-K:53530/OPCUA/SimulationServer
OPCUA_SERVER_HOST=ABHAYGAN-K
OPCUA_DISCOVERY_BROWSE_ROOTS=i=85
OPCUA_DISCOVERY_INCLUDE_ALL_VARIABLES=true
OPCUA_DISCOVERY_LIVE_VALUES_ONLY=true
OPCUA_DISCOVERY_RESCAN_INTERVAL=10s
```

Since the generic node discovery was added, `include-all-variables` defaults to `true`: every
readable variable is monitored, up to `subscription.max-monitored-items` (10000).
`live-values-only` stays `false`. Set `include-all-variables: false` to show only the sensors
their metadata describes (what the integration tests do). Whatever is monitored, every node the
crawl reaches is listed in `GET /api/nodes`. The rescan and model change watch are on by default.

## 5. Try it

**With Prosys:**

1. Start the Prosys Simulation Server, then `docker compose up -d --build opcua-client` and open
   <http://localhost:8080/client.html>.
2. In Prosys, add a signal with a changing value (e.g. a new Sinusoid or Random in the
   Simulation tab), anywhere under Objects, with any name.
3. Within `rescan-interval` (10 s), plus up to `live-value-window` (5 s) to see the value change,
   the client log shows:

   ```text
   Discovery (rescan) finished in 1180 ms: 8 sensors among 414 variables (406 without a live value left out); ... 1 added, 0 removed, 0 changed
     added [Objects/Simulation/MyVar] nsu=http://www.prosysopc.com/OPCUA/SimulationNodes/;i=1009 [Readable variable (numeric), include-all-variables; live value]
   Monitoring Objects/Simulation/MyVar (...): sampling interval 500.0 ms ...
   Subscription ...: 8 MonitoredItems (1 added, 0 removed, 0 re-created, 0 failed) - sensors changed (rescan)
   ```

   A variable whose value does not change, such as `Test` with its `null` value, is not added.
   It appears at the next rescan after its value starts changing.

   If the server sent a model change event, the log first shows
   `Model change event from the server (GeneralModelChangeEventType): [NodeAdded ...]` and the
   trigger is `model change` instead of `rescan`.
4. The row appears with a **new** tag (filter by `Simulation/` to find it) and gets values.
5. Delete the variable in Prosys: the row disappears, and the log shows `removed ...` and
   `Deleted the MonitoredItems of 1 sensors no longer reported by discovery`.

**Automated:** `AnonymousConnectionIT` test 9 (`./mvnw verify`) does the same against the
in-process demo server. The demo server gained `SensorNamespace.addRuntimeSensor(...)` and
`removeRuntimeNodes(...)` for this. The test:

1. adds `Plant/Line3/Mixer/PT-201` **and fires a GeneralModelChangeEvent**: the sensor is
   discovered, monitored and delivers a value; `modelChangeEvents` is `subscribed` and the
   received count went up;
2. adds `FT-202` **without an event**: the periodic rescan (3 s in the test) finds it;
3. removes both, again with an event: the client is back to the 6 original sensors and 6 items.

Unit tests:
* `BrowsePathPatternTest`: glob semantics.
* `SensorDetectorTest$AnyVariableRule`.
* `SensorRegistryTest`: the diff, and no event for an unchanged rescan.
* `LiveValueFilterTest`:
  * changing values are kept and static ones dropped; a new timestamp or status alone counts;
  * a generically typed number (Trial) and a number array (T3) are judged by their value, and a
    static array is dropped although every read returns a new array object;
  * declared text is never read; text, dates and matrices never count;
  * a slow value, or one that gets a number only later (Test), is promoted by a later rescan and
    then stays; deleted nodes are forgotten.

## 6. Result against the Prosys Simulation Server

Measured on 2026-12-07 with the `.env` above (`include-all-variables` + `live-values-only`):

| | |
|---|---|
| Variables found | 413 readable variables under Objects |
| **Sensors kept: 7** | `Simulation/Counter`, `Random`, `Sawtooth`, `Sinusoid`, `Square`, `Triangle` and `MyObjects/MyDevice/MyLevel`, all with values updating |
| Left out: 403 | static values: 381 `ComplianceNodes` test variables, 8 `ServerControl` flags, `MyDevice` alarm settings and texts, and two static variables in `Simulation`: `Constant` (fixed value) and `Test` (value `null`) |
| MonitoredItems | 7, 0 failed |
| Startup run | 6.6 s (crawl about 1.1 s + the 5 s window), 565 nodes, 22 Browse calls |
| Each rescan | about 160 ms; "no change" is logged at DEBUG only |
| Model change events | the event item was accepted (`subscribed`). Whether Prosys fires events for nodes added in its GUI was not observed in this session; the 10 s rescan covers both cases. |

Without `live-values-only`, the same `.env` gave 410 sensors, `Test` and `Constant` included.

Measured again on 2026-12-08 after the generic node discovery, with the current `.env`
(`live-values-only=false`): **1126 nodes** recorded (Object 154, Variable 963, Method 9), 413 of
416 variables monitored, 0 failed; startup run about 0.7–1.2 s, rescans about 70–110 ms.

**2026-12-08, after variables were added by hand in Prosys:** 10 sensors among 415 variables
(402 left out), all updating, 0 failed MonitoredItems, rescans about 150 ms with "no change".
The three new ones:
* `Simulation/Random/test1`: Data Type set to Double; it follows the Random signal;
* `Simulation/Trial`: no specific DataType; judged by its number value;
* `Simulation/Constant/T3`: an array of 4 numbers; shown as one row with the whole array.

No `ComplianceNodes` array slipped in. `Test` (value `null`) is still left out.

## 7. Files changed

**Client (`opcua-client`)**

| File | Change |
|---|---|
| `config/OpcUaClientProperties.java` | `include-all-variables`, `exclude-paths`, `rescan-interval`, `watch-model-changes`, `live-values-only`, `live-value-window`, with validation |
| `discovery/LiveValueFilter.java` | **new**: keeps only numeric/boolean variables whose value is updating |
| `discovery/BrowsePathPattern.java` | **new**: glob → regex for browse paths |
| `discovery/AddressSpaceCrawler.java` | does not follow nodes whose browse path is excluded; counts them |
| `discovery/SensorDetector.java`, `model/DetectionRule.java` | rule 4, `ANY_VARIABLE` |
| `discovery/SensorRegistry.java` | `Diff` (added / removed / changed); publishes only when not empty |
| `discovery/SensorsChangedEvent.java` | carries `changed` |
| `discovery/AddressSpaceChangedEvent.java` | **new**: a model change event received from the server |
| `discovery/SensorDiscoveryService.java` | scheduler thread, periodic rescan, debounced rescan on model change, quiet runs, `ChangeDetection` status, live-value filtering (fresh Reads of the Value attribute) |
| `model/DiscoverySummary.java` | `excludedNodes`, `notLive`, `sensorsChanged` |
| `model/SensorDefinition.java` | `withDetectionReason` (to add "; live value") |
| `subscription/ModelChangeEvents.java` | **new**: event filter and decoding of `GeneralModelChangeEventType.Changes` |
| `subscription/SensorSubscriptionService.java` | event MonitoredItem on the Server object; re-creates items whose filter changed |
| `api/DiscoveryController.java` | `changeDetection` in `GET /api/discovery` |
| `web/SseBroadcaster.java` | `changed` in the SSE `sensors` event |
| `resources/application.yml` | defaults and comments for the new properties |
| `static/client.html`, `static/index.html` | new/updated tags, change detection rows, last change |

**Demo server (`demo-server`)**: `SensorNamespace.java` has `addRuntimeSensor` / `removeRuntimeNodes`,
fires `GeneralModelChangeEvent`s, and the Server object is now an event notifier.

**Tests**: `BrowsePathPatternTest`, `SensorRegistryTest`, `LiveValueFilterTest` (new);
`SensorDetectorTest`, `AnonymousConnectionIT` (extended).

**Runtime config**: `.env` (generic Prosys settings; `live-values-only` was on for the
measurement above and is now off, so every readable variable is monitored).

## 8. Limitations and trade-offs

* **Latency.** If the server sends model change events, a new node appears after about 1–2 s
  (publishing interval + 1 s debounce + crawl). If not, it can take up to `rescan-interval`.
* **Cost of a rescan.** Each rescan is a full crawl: Browse calls plus attribute Reads for every
  variable found. On Prosys that is 22 Browse calls and about 175 ms. For large servers (tens of
  thousands of tags), raise `rescan-interval`, narrow `browse-roots` or use `exclude-paths`. Or
  set `rescan-interval: 0` and rely on model change events, if the server sends them.
* **`include-all-variables` alone takes everything readable**, including configuration values,
  strings and arrays (most of the 381 Prosys `ComplianceNodes`). Combine it with
  `live-values-only`, or trim with `exclude-paths`.
* **What `live-values-only` cannot know.**
  * A sensor that is genuinely constant and never refreshes its source timestamp looks like
    configuration. Prosys `Constant` is such a case: it is left out until its value changes.
  * The opposite also happens: a server that stamps every Read with the current time as
    SourceTimestamp makes every numeric value look live. The filter then only removes text, dates
    and structures; use `exclude-paths` for the rest.
  * An array is one sensor. The UI shows the whole array (the first 8 elements, then
    "… N values") without a trend chart, and its MonitoredItem has no deadband. Individual
    elements are not split into rows.
  * Values that change less often than `live-value-window` are picked up by a later rescan, not
    the first one.
  * The first run after startup takes `live-value-window` longer. When switching it on, the
    cached sensor list from before is replaced once.
* **What counts as a change.** Added and deleted nodes, new paths and attribute changes picked up
  by the crawl (DataType, engineering units, ...). A value change is not a model change; values
  arrive through the data MonitoredItems as before.
* **Server limits.** Some servers cap the number of MonitoredItems per subscription or session.
  Items the server rejects are listed as *Failed* with their StatusCode; they are not retried
  until the next change.
* **`max-depth`** (15) still applies: Prosys has one node deeper than that in `ComplianceNodes`,
  and it is reported as "1 nodes not followed: max depth".
* The **periodic rescan runs only while connected**. After a reconnect, the subscription is
  restored from the current sensor set and the next rescan catches anything changed in the
  meantime.
