# The Devices page's live stream

This document explains how the Devices page (`devices.html`) gets its values in real time: what
happens when you open the page, open a device, and close either; what travels over the wire; which
values stream and which are read; and what happens when something goes wrong. For the client as a
whole see [HOW-IT-WORKS.md](HOW-IT-WORKS.md); for configuring handlers see the
[README](../README.md), section 12.

Java files are named relative to `opcua-client/src/main/java/com/example/opcuademo/client/`.

* [1. In short](#1-in-short)
* [2. The pieces](#2-the-pieces)
* [3. Step by step](#3-step-by-step)
* [4. What travels over the wire](#4-what-travels-over-the-wire)
* [5. Which values stream and which are read](#5-which-values-stream-and-which-are-read)
* [6. On-demand monitoring](#6-on-demand-monitoring)
* [7. Threads and back-pressure](#7-threads-and-back-pressure)
* [8. When something goes wrong](#8-when-something-goes-wrong)
* [9. Seeing it work](#9-seeing-it-work)
* [10. Limits](#10-limits)
* [11. Where it is in the code](#11-where-it-is-in-the-code)

---

## 1. In short

* Every open Devices page has **its own stream** (`GET /api/devices/live`, Server-Sent Events).
  Behind it, the client registers a **per-sensor handler** for that page: the same mechanism as the
  forwarding handlers of `opcua.handlers`, but created at runtime and removed when the page goes.
* The page tells the client **which devices it shows** (`PUT /api/devices/live/{session}`). The
  page's handler then matches exactly those devices' data variables, so the stream carries their
  readings and nothing else.
* A device value that is not already monitored (with `opcua.subscription.monitor: claimed`, the
  default, none is unless it is onboarded in VDMS) is **monitored on
  demand**: it is added to the subscription while some page shows its device, and removed when
  none does.
* Values come from the OPC UA subscription, the moment the server reports them. The page reads
  from the server every 5 s only what cannot stream: values the server will not let the client
  monitor, and everything while the stream is down.

```mermaid
flowchart LR
  SRV[("OPC UA server")] -- "notifications" --> SUB["SensorSubscriptionService<br/>(opcua-data thread)"]
  SUB -- "SensorReadingEvent" --> D["HandlerDispatcher<br/>sensor → handlers"]
  D -- "offer: watched by page A?" --> A["page A's handler<br/>(DeviceLiveSession)"]
  D -- "offer: watched by page B?" --> B["page B's handler"]
  D -- "offer" --> F["forwarding handlers<br/>(opcua.handlers)"]
  A -- "queue → devices-live thread" --> PA["devices.html (tab A)<br/>SSE /api/devices/live"]
  B -- "queue → devices-live thread" --> PB["devices.html (tab B)"]
```

---

## 2. The pieces

| Piece | Where | Job |
|---|---|---|
| The page | `resources/static/devices.html` | Opens the stream, sends the devices it shows, paints readings on the tiles, reads what does not stream |
| `DeviceController` | `api/DeviceController.java` | `GET /api/devices/live`, `PUT /api/devices/live/{session}` |
| `DeviceLiveService` | `device/DeviceLiveService.java` | Opens and closes sessions; works out a device's variables; asks for on-demand monitoring; sends events to the pages |
| `DeviceLiveSession` | `device/DeviceLiveSession.java` | One open page, as a `SensorHandler`: `matches` = "is it one of the watched variables", `offer` = queue it for the page |
| `HandlerDispatcher` | `handler/HandlerDispatcher.java` | Keeps the map sensor → handlers; `register` / `unregister` at runtime; hands each reading to its handlers |
| `SensorRegistry` | `discovery/SensorRegistry.java` | The monitored variables: discovery's, plus the on-demand ones with their owners (`acquire`, `release`, `releaseAll`) |
| `SensorSubscriptionService` | `subscription/SensorSubscriptionService.java` | Adds and removes MonitoredItems when the registry changes |
| `DeviceService` | `device/DeviceService.java` | Which variables belong to a device (`dataVariables`) |

---

## 3. Step by step

### 3.1 Opening the page

1. The page opens `GET /api/devices/live` with the browser's `EventSource`.
2. `DeviceLiveService.open` creates a session with a short random id (8 hex digits), registers it
   with `HandlerDispatcher` (watching nothing yet) and sends the event `hello` with the id and the
   connection state.
3. The page keeps the id and loads the device list (`GET /api/devices`) as before.

### 3.2 Opening a device

```mermaid
sequenceDiagram
  participant P as devices.html
  participant L as DeviceLiveService
  participant DS as DeviceService
  participant R as SensorRegistry
  participant S as SensorSubscriptionService
  participant D as HandlerDispatcher
  P->>P: click: the device opens (details via GET /api/devices/{nodeId})
  P->>L: PUT /api/devices/live/{session} {"devices": [every open, visible device]}
  L->>DS: dataVariables(device) for each
  L->>L: session.watch(variables): the route first
  L->>L: one batched Read of those discovery did not choose
  L->>R: acquire(session, readable ones)
  R-->>S: SensorsChangedEvent "on demand": create MonitoredItems
  R-->>D: SensorsChangedEvent: rebuild the routes
  L->>D: refresh(): rebuild the routes
  L-->>P: {devices, variables, monitoredOnDemand, notMonitored}
  D-->>P: the current value of each watched variable (from ReadingStore)
  S-->>D: new readings as the server reports them
  D-->>P: reading, reading, …
```

* **What is sent:** the page sends the whole set every time, never a difference: every device
  that is open **and can be seen**. A device inside a closed parent, or hidden by the filter,
  stays open but is not sent, so its values stop streaming until it is shown again. Clicks within
  200 ms are grouped into one request, and nothing is sent when the set has not changed.
* **Which variables:** a device's data variables (the tiles), not its properties or methods
  (section 5).
* **The route comes first:** `session.watch` is set before the MonitoredItems are asked for, so
  the first notification of a new item already finds its way to the page.
* **Current values at once:** when the routes are rebuilt, every handler newly attached to a
  sensor gets that sensor's latest reading from `ReadingStore`. The page does not wait for a value
  that rarely changes (a setpoint may not change for hours).
* **The answer** says what could not be monitored (`notMonitored`); the page marks those tiles
  `read 5 s` and every other tile `live`.

### 3.3 Readings arriving

Each notification of the subscription becomes a `SensorReadingEvent` on the `opcua-data` thread.
`HandlerDispatcher.onReading` looks up the handlers of that sensor (one map lookup) and calls
`offer` on each. The page's handler puts the reading on the `devices-live` queue and returns at
once; that thread writes it to the page as event `reading`. The page finds the tile with that
NodeId, ignores it if it is older than what is shown, and repaints it (it flashes when the value
changed).

### 3.4 Closing a device

The page sends the new, smaller set. The variables no longer shown leave the session's route at
once, and their on-demand monitoring is released (section 6). Values that discovery chose stay
monitored: they are only no longer sent to this page.

### 3.5 Closing the page

SSE has no "goodbye" from the browser: the client notices that a page is gone when writing to it
fails, at the next reading or at the keep-alive every 15 s. Then the session is unregistered from
the dispatcher and all its on-demand variables are released.

---

## 4. What travels over the wire

### 4.1 Events on `GET /api/devices/live`

| Event | When | Data |
|---|---|---|
| `hello` | Once, when the stream opens | `{"session": "bd81c1a1", "connection": {…as GET /api/connection…}}` |
| `reading` | A watched variable has a new value (and once, its current value, when it is first watched) | One reading, below |
| `connection` | Connection state changes, the target server changes, a connection attempt fails | As `GET /api/connection` |
| `sensors` | Discovery changed the sensor list (not for on-demand changes) | `{"trigger": "rescan", "count": 455}`; the page reloads its devices and sends its set again |
| `keepalive` | Every 15 s | `{"time": "…", "state": "CONNECTED"}`; keeps proxies from closing the stream, and finds closed pages |

A `reading` (from Prosys, Water Pump's power):

```json
{
  "server": "opc.tcp://host:53530/OPCUA/SimulationServer",
  "nodeId": "nsu=http://www.prosysopc.com/OPCUA/SimulationNodes/;i=1018",
  "path": "Objects/DeviceSet/Water Pump/ParameterSet/Power",
  "paths": ["Objects/DeviceSet/Water Pump/ParameterSet/Power"],
  "displayName": "Power",
  "device": {"nodeId": "nsu=http://www.prosysopc.com/OPCUA/SimulationNodes/;i=1017",
             "displayName": "Water Pump", "path": "Objects/DeviceSet/Water Pump"},
  "value": 0.7988137, "dataType": "Number", "unit": "KW",
  "quality": "GOOD", "statusCode": {"name": "Good", "hex": "0x00000000"},
  "sourceTimestamp": "2026-12-10T11:34:10Z",
  "serverTimestamp": "2026-12-10T11:34:10.664Z",
  "receivedAt": "2026-12-10T11:34:10.666601478Z"
}
```

It is the same JSON a forwarding handler sends for one reading (README section 12).

### 4.2 `PUT /api/devices/live/{session}`

Request: the NodeIds of the devices the page shows, as `GET /api/devices` gives them. An empty
list (or no `devices` at all) stops everything for this page.

```json
{"devices": ["nsu=http://www.prosysopc.com/OPCUA/SimulationNodes/;s=Chiller-1",
             "nsu=http://www.prosysopc.com/OPCUA/SimulationNodes/;i=1017"]}
```

Answer:

```json
{"session": "bd81c1a1",
 "devices": ["nsu=…;s=Chiller-1", "nsu=…;i=1017"],
 "unknownDevices": [],
 "variables": 15,
 "monitoredOnDemand": 0,
 "notMonitored": {}}
```

| Field | Meaning |
|---|---|
| `devices` | The devices found; their data variables are now watched |
| `unknownDevices` | NodeIds that are no device (any more, e.g. after a rescan); ignored |
| `variables` | How many data variables the page now watches |
| `monitoredOnDemand` | How many of them discovery did not choose, so are monitored for this page (and any other page showing them) |
| `notMonitored` | NodeId → reason, for values that cannot stream: `Bad_NotReadable`, `Bad_UserAccessDenied`, `Bad_NodeIdUnknown`, `Bad_AttributeIdInvalid`, `not read: …` (the read failed, e.g. not connected), `more than 2000 values on one page` |

Errors: 404 when the session does not exist (the page then opens a new stream).

---

## 5. Which values stream and which are read

| Value | How the page gets it | Tile says |
|---|---|---|
| Data variable that discovery chose | The subscription, through the page's handler | `live` |
| Data variable that discovery did not choose | Monitored on demand while shown, then as above | `live` |
| Value the server will not let the client monitor (`notMonitored`) | `GET /api/devices/{nodeId}/values` every 5 s | `read 5 s`, reason in the tooltip |
| Any value while the stream is down | Read every 5 s until the stream is back | `read 5 s` |
| Property (nameplate: Manufacturer, SerialNumber, AssetId …) | Read when the device is opened, and with **Read now** | (info bar, no tile) |
| Method | Listed, never called | — |

* **Read now** reads every value of the device at once, live or not.
* The count above the tiles and the count in the device's header say how many values are live
  on this page ("14 data variables · 14 live").
* The tile detail (click a tile) says `live on this page`, `not monitored: <reason>` or
  `read every 5 s`.

---

## 6. On-demand monitoring

The registry keeps two kinds of entries:

* **discovered**: what discovery chose; replaced as a whole by each discovery run (`replaceAll`);
* **on demand**: variables that an *owner* (a page's session) asked for, each with the set of
  owners that need it.

The monitored set is both together. Rules:

* **Reference counting.** Two pages showing the same device share its on-demand variables. A
  variable leaves the subscription only when its last owner lets go (`release` when a page stops
  showing its device, `releaseAll` when the page closes).
* **Rescans keep them.** A discovery run replaces only the discovered part; what pages need stays.
* **Discovery's definition wins.** If discovery later chooses a variable that is on demand, it
  keeps discovery's definition (rule, unit, range); it stays monitored either way.
* **First for the item limit.** The subscription takes `SensorRegistry.prioritized()`: on-demand
  variables first, then the discovered ones in browse-path order. `max-monitored-items` cuts the
  end of that list, so what a user is looking at is never the part that is left out.
* **How they are described.** An on-demand variable gets rule `ON_DEMAND` and the reason
  "Not chosen by discovery; monitored while its device is open on the Devices page". Its data
  type comes from one Read; unit and range are not read. `GET /api/sensors` lists it while it is
  monitored.
* **Events.** Changes publish `SensorsChangedEvent` with the trigger `on demand`. The subscription
  adds or removes the MonitoredItems, the dispatcher rebuilds its routes; the pages are not told
  (that would make every page reload its list each time a device is opened).
* **Server switch.** All sessions' on-demand variables are released and their watched sets
  cleared; each page sends its set again once the new session is connected.

**When does it matter?** With `opcua.subscription.monitor: claimed` (the default in
`application.yml`) always: the page claims every value of the devices it shows, and only claimed
variables (these and the variables onboarded in VDMS) are monitored, so
`monitoredOnDemand` counts the values discovery itself did not choose. With `monitor: all` the
client monitors every readable variable
(`opcua.discovery.include-all-variables: true`), so on most servers every device value is already
in the subscription and `monitoredOnDemand` is 0, as on Prosys. It matters when that setting is
`false` (only detected sensors are monitored; a setpoint or a status variable is not), and on
servers with more variables than `max-monitored-items`.

---

## 7. Threads and back-pressure

| Thread | Does | Can it be held up by a page? |
|---|---|---|
| `opcua-data` | Turns notifications into readings; `HandlerDispatcher.onReading` → `offer` | No: `offer` only queues |
| `devices-live` | Writes events to the pages (one thread, one bounded queue of 20,000 for all pages) | A slow page slows this thread, so delivery to the other pages too, never the data path |
| `opcua-handlers` | Rebuilds the routes after a change of sensors or handlers | No |
| `opcua-subscription-control` | Adds and removes MonitoredItems | No |
| Web request threads | `open`, `watch` (including its one Read) | — |

When the `devices-live` queue is full, a reading for a page is dropped and counted in that page's
`dropped` (`GET /api/handlers`); the page shows the next one. Delivery to a page is therefore at
most once, in order, never blocking the data path. Nothing is stored for a page that is not
connected.

---

## 8. When something goes wrong

| Situation | What happens | The page |
|---|---|---|
| The stream drops (network, sleep, proxy) | The browser's `EventSource` reconnects by itself and gets a new session; the old one is released at its next failed write | Marks tiles `read 5 s` while down; on the new `hello` sends its set again |
| The client restarts | The session is unknown: `PUT` returns 404 | Opens a new stream, sends its set again |
| The OPC UA session is lost | Milo reconnects; the subscription and its items (on-demand ones too) are transferred or recreated | Shows **Offline** in the info bar; tiles resume when values flow |
| The server is switched (Connect dialog) | All pages' on-demand variables are released and their sets cleared | When connected again: reloads the list and details, sends its set again |
| Discovery changes the sensors | Routes rebuilt; event `sensors` | Reloads the list, sends its set again (a device's variables may have changed) |
| A value cannot be monitored | Listed in `notMonitored` | Reads it every 5 s |
| 20 pages are open | `GET /api/devices/live` answers 503 | The browser gives up on an error answer, so the page itself tries a new stream every 10 s; values are read every 5 s meanwhile |
| A page closes without a word | Noticed at the next write (≤ 15 s) | — |

---

## 9. Seeing it work

**In the page:** open a device. The tiles say `live`, the count reads "N data variables · N live",
and values change while the browser's network tab shows no `/values` requests: only the one open
`/api/devices/live`, the `PUT` when you open or close a device, and the device list every 30 s.

**From the command line** (Git Bash; `127.0.0.1` rather than `localhost`):

```bash
# 1. open a stream in the background and note the session id from the hello event
curl -s -N http://127.0.0.1:8080/api/devices/live > live.txt &
grep -o '"session":"[^"]*"' live.txt

# 2. watch a device (NodeId as GET /api/devices lists it)
curl -s -X PUT -H 'Content-Type: application/json' \
  --data '{"devices":["nsu=http://www.prosysopc.com/OPCUA/SimulationNodes/;s=Chiller-1"]}' \
  http://127.0.0.1:8080/api/devices/live/<session>

# 3. readings arrive in live.txt as "event:reading" + "data:{…}"
grep -c '^event:reading' live.txt
```

**What the client reports:**

* `GET /api/handlers`: every open page as `devices-page-<session>`, with `matchedSensors` (the
  values it watches), `sent` and `dropped`.
* `GET /api/sensors`: on-demand variables have `"detectionRule": "ON_DEMAND"`.
* Metric `opcua.sensors.on-demand`: how many variables are monitored only because a page shows
  them.

---

## 10. Limits

* At most **20 pages** with a stream at once (503 for more), and **2000 values per page**; values
  beyond that are read every 5 s.
* Properties are not live; they are read when a device is opened.
* No history: a page shows the latest value of each tile. The client keeps a short in-memory
  history per sensor for the other pages (`GET /api/sensors/{nodeId}/history`).
* A page that misses readings (queue full, stream down) does not get them later; it gets the
  next one, and the current value again when the stream comes back.
* No login: anyone who can open the web page can open a stream and make the client monitor a
  device's values (within the limits above).
* A value monitored **only** on demand that the server renumbers or deletes is noticed late. A
  rescan has nothing to announce for a variable discovery did not choose, so the page keeps the
  old MonitoredItem until it sends its set again: on the next `sensors` event, a new stream, or
  when a device is opened or closed. The 30 s list reload does not resend an unchanged set. With
  `include-all-variables: true` (the default) this does not happen, because discovery monitors
  every readable variable itself ([HOW-IT-WORKS.md §4.4](HOW-IT-WORKS.md#44-what-each-kind-of-change-does)).

---

## 11. Where it is in the code

| If you want to change … | Look at |
|---|---|
| The endpoints | `api/DeviceController.java` (`liveStream`, `watch`) |
| Sessions, limits, the events sent | `device/DeviceLiveService.java` (`open`, `watch`, `close`, `MAX_SESSIONS`, `MAX_VARIABLES`) |
| Which readings a page gets | `device/DeviceLiveSession.java` (`matches`, `offer`) |
| Which statuses count as "cannot be monitored" | `DeviceLiveService.NOT_MONITORABLE` |
| On-demand monitoring, owners, the item order | `discovery/SensorRegistry.java` (`acquire`, `release`, `releaseAll`, `prioritized`) |
| Handlers at runtime, current values for new handlers | `handler/HandlerDispatcher.java` (`register`, `unregister`, `rebuild`) |
| What the page sends and how it paints | `resources/static/devices.html` (`connectStream`, `scheduleWatch`, `sendWatch`, `refreshLive`, `poll`) |
| Tests | `discovery/SensorRegistryTest`, `handler/HandlerDispatcherTest`, `it/DeviceLiveIT` |
