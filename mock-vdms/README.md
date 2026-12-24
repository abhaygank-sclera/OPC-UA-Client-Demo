# Mock VDMS (OPC UA)

A small stand-in for the VDMS edge server, to test the OPC UA client end to end. It stores the OPC UA
edge schema's three tables in MySQL (and one of its own), onboards devices of the client's server, and shows their live values:

```
opcua_configuration      one device of an OPC UA server, with the connection settings
  opcua_asset            the device, and one row per part of it (parent_asset_id: the part it is in)
    opcua_asset_attributes   one variable of that part: value, status_code, source_timestamp, node_info
opcua_folder_override    the user's "Show as device" or "Hide" for one device or folder of a server (not in the edge schema)
```

Changes from `opcua-edge-schema-full-reference.html`:
- `node_key = SHA-256(node_id)`, where `node_id` is the client's `nsu=<namespace URI>;s=<id>` NodeId.
- `opcua_asset_attributes` also has `opcua_configuration_id`, and its unique key is
  `(opcua_configuration_id, node_key)`, so a reading finds its row directly.
- **No unique key on `opcua_configuration (vdms_id, endpoint_url)`.** A configuration here is one
  device, so several configurations share a server. The real schema needs the same change for this
  flow.
- **`opcua_asset.parent_asset_id`** (nullable): a part (`Boiler #1/DrumX001/LIX001`) points to the
  part it is in, the device itself has none. The configuration's device is its asset without a
  parent. Rows made before parts existed have none either, so each is a device with one part.

Kept simple:
- HTTP both ways instead of RabbitMQ.
- A configuration names its server (its endpoint URL). The OPC UA client holds one connection:
  the configurations on its server are served at once, over one session; those on another server
  are Offline until the client is back there. Onboarding an asset of another server moves the client.
- Saving a configuration stores its device's parts and their variables as a catalogue, inactive.
  Onboarding a variable makes it active: only active variables are monitored and send readings.
- Passwords are stored as typed. The real VDMS encrypts them with `MqttSecretConverter`.

## Run

This folder is a module of the repository's `pom.xml`, so `./mvnw verify` at the root builds it
too. It does not inherit from that pom: its parent is Spring Boot 3.2.2, whose libraries are in
the local Maven cache, so it builds offline. Use the JDK 21 at
`C:\Users\AbhayganK\.jdks\corretto-21.0.12`.

```bash
cd "C:/OPC UA Demo/mock-vdms"
docker compose up -d                              # MySQL on 3306 (database vdms, root / vdms), phpMyAdmin on 8081
export JAVA_HOME="/c/Users/AbhayganK/.jdks/corretto-21.0.12"
../mvnw -o -f pom.xml package -DskipTests         # or, at the root: ./mvnw -o -pl mock-vdms package -DskipTests
"$JAVA_HOME/bin/java" -Xmx384m -jar target/mock-vdms-1.0.0-SNAPSHOT.jar
```

On Windows, stop the running jar before building again, including a build of the whole
repository: it locks the file. The Docker image build does not compile this module; it only
reads its `pom.xml`.

One page, http://127.0.0.1:9090, laid out like the VDMS design (`opcua-onboarding.html`): navigation on
the left, the breadcrumb and the OPC UA client's state on top. In VDMS one configuration is one asset:
a device of an OPC UA server, with all its parts, the server's endpoint and the credentials.

- **Assets** (the main page): one card per configuration: Asset Name, Browse Path, Configuration and
  server, how many of its variables are onboarded, and its status (Online, Connecting or Offline; hover
  for the reason). A search filters them; when the configurations use more than one server, a
  filter by server URL is next to it. The **⋮** menu has **Add Variables** and **Remove Asset**
  (which deletes the configuration, after a confirmation). **Click an asset** to open its own page.
- **An asset's page** (`#/asset/<configuration id>`, so Back and a reload keep it): the configuration
  (status, variables, credentials, server, the device's path and parts), the device's details as far as
  the server provides them (type, the larger device it is part of, nameplate), **Onboard Variables**,
  **Edit Configuration** and **Delete**.
  - **Dials:** one per onboarded variable, labelled with its part (`LIX001`) and below that the variable
    (`Output`), with the value VDMS stored from the client's readings, refreshed every 2 s. The ring is
    red outside the EU range or for a Bad status (the dot turns red, the range or status is written in
    the dial), green for a Boolean, amber for a writable number, blue for a read-only one. A state the
    server has a label for shows it, with the raw value below: "Running" for `true`.
  - **Click a dial** for its part: the part's details in columns (Type, Part of, Manufacturer, Model,
    Serial number, Asset id, Hardware, Software; only what the server gives) and one tile per onboarded
    variable of that part only, its name and unit as a small header and the live value below,
    refreshed every 2 s. Click a tile for its metadata (the path last), **Write Value** (writable
    variables) and **Remove from Onboarding**.
- **Onboard Asset**, three steps:
  1. *Configuration*: a name and the server's endpoint URL (`opc.tcp://host:port/path`). The
     endpoint, security and sign-in start as the OPC UA client's. **Connect & find assets** connects
     the client only when the server, the security or the user differ (a blank password keeps the
     client's sign-in on the same server), waits until it is connected (one failed try is not the end:
     the client tries again by itself), has browsed the server and has read its types, which takes a few
     minutes on a slow server. Until then the parts of an asset are not final, and saving is refused.
     Another server moves the client: the page says first how many configurations of its current
     server go Offline (their onboarded variables are kept).
  2. *Asset*: every device the client found that is not part of another one, with its type, number of
     parts and variables and the first names of its parts (`Boiler #1`: 8 parts, `CCX001`, `LIX001`,
     …). Folders of values that belong to no device are listed on their own, so every variable can be
     onboarded. An asset belongs to one configuration: one already onboarded on this server is marked
     "Onboarded" with its configuration, cannot be chosen, and **Open** goes to its page (to onboard
     more of its variables there). Three groups, from the client's `category`:
     - **Devices** is always open.
     - **Unclassified** (the server does not say) and **Other** (test data, memory, server internals,
       nameplates) start closed; a click opens and closes them. Closed, they still show the chosen
       entry and those in use, a search looks into them, and their entries can be chosen too. On a
       server without any device, Unclassified starts open.
     - **Show as device** and **Hide** overrule the client for that entry of that server, whichever
       configurations exist, until **Reset**. They only move it in this list: what is onboarded stays.

     **Save & Next** stores the configuration, one asset per part and their variables (inactive),
     pushes the configuration to the client and opens the asset's page.
  3. *Variables*: the asset's variables grouped by part, with their current values read from the
     server, unit, EU range, data type and access. Properties that only describe the device
     (Manufacturer, SerialNumber, …) are marked "Nameplate" and listed last in their part. The chosen
     ones become active and the client monitors them. Parts the server added since are stored; parts it
     removed, and their onboarded variables, are kept. **Onboard Variables** on an asset's page, and
     **Add Variables** in its menu, open this step alone.
- **Onboard Configurations**: a table of the configurations (name, server endpoint, asset, security,
  authentication, status), with the same filter by server URL, **Edit** (steps 1 and 2; choosing
  another asset, or another server, replaces the old asset's rows; a blank password keeps the stored
  one on the same server) and
  **Delete** (the client stops serving it, then the rows are deleted); **Add Configuration** starts
  Onboard Asset.
- A configuration made from a folder, before devices were listed, still works: the folder is its only
  part. Choosing an asset in **Edit** replaces it.

The history endpoints return the last 300 numeric readings of each point. They are kept in
memory, so they start empty when the mock VDMS starts: MySQL stores only the latest value, as in
the schema.

`src/main/resources/application.yml` holds the settings:
- `vdms.client-url`: the client's API, `http://127.0.0.1:8080`.
- `vdms.public-url`: how the client reaches this application. It is
  `http://host.docker.internal:9090` because the client runs in Docker; use
  `http://127.0.0.1:9090` when the client runs as a plain jar.

## How the two talk

```
VDMS ── GET  /api/connection ─────────► client   (step 1) the client's server, security and user, to fill in the form
VDMS ── POST /api/connection/connect ─► client   (step 1) only if the security or the user differ: the client reconnects
VDMS ── GET  /api/vdms/devices ───────► client   (step 2) the devices with their parts, and folders of values outside devices
VDMS ── GET  /api/vdms/device?nodeId= ► client   (save, picker) the device: each part with its variables, node_info, and their values
VDMS ── POST /api/vdms/connection ────► client   configuration + dataUrl; the client serves it over its connection
VDMS ── PUT  /api/vdms/points ────────► client   NodeIds of the configuration's onboarded variables; the client monitors them
VDMS ◄─ POST /api/opcua/data ───────── client   batches of readings (handler vdms:<configuration id>) → UPDATE value, status_code, …
VDMS ── POST /api/vdms/write ─────────► client   (Write new value) the client writes the onboarded variable, answers the StatusCode
VDMS ── DELETE /api/vdms/connection ──► client   (Delete) the client stops serving the configuration; its connection stays
VDMS ── GET  /api/vdms/connection ────► client   every 15 s: is_connected per configuration; after a client restart, push again
```

The health check compares the server the client reports with each configuration's `endpoint_url`.
A configuration on the client's server that the client does not serve (after a client restart) is
pushed again. A configuration on another server stays Offline, with the reason on its card: VDMS
does not move the client. A push never changes the security or the sign-in of the client's session;
only step 1 of the form does, for every configuration on that server.

A reading finds its row like this:
- The configuration comes from the `X-Configuration-Id` header.
- `node_key` is SHA-256 of the reading's `nodeId`.

The ingest runs one JDBC batch `UPDATE … WHERE opcua_configuration_id = ? AND node_key = ? AND is_active = 1`
per batch. If a point appears several times in one batch, only its last reading is written.

## Mock VDMS API

| Method | Path | |
|---|---|---|
| GET | `/api/opcua/client` | the client's connection for step 1: `reachable`, `state`, `connected`, `endpoint_url` (the configured one), `security_policy_uri`, `security_policy`, `message_security_mode`, `user_token_type`, `username`, `error`. Never a password |
| POST | `/api/opcua/client/connect` | step 1: `{endpoint_url, security_policy_uri, message_security_mode, user_token_type, username, password, configuration_id}`. The client connects to that server when the server, security or user differ (`configuration_id`, from Edit: a blank password is the stored one, on that configuration's server). 400 if the endpoint is not `opc.tcp://…` or a password is needed. Answers `{reconnecting, server_changed, message}` |
| GET | `/api/opcua/devices` | step 2: `{endpoint_url, discovering, devices[]}` (`discovering` until the client has browsed the server and read its types), each with `node_id`, `path`, `display_name`, `type_definition`, `device` (false for a folder of values outside devices), `detected_by`, `parts`, `variables`, `names` (up to 4: its parts, or its variables), `category` (`DEVICE`, `SYSTEM`, `METADATA`, `UNKNOWN`; the user's when `overridden`), `auto_category` (the client's), `rule`, `reason`, `evidence`, `configured_by` (`[{id, name}]`) |
| PUT | `/api/opcua/devices/category` | `{endpoint_url, node_id, category}`: `DEVICE` (Show as device), `SYSTEM` (Hide) or `null` (Reset). 400 for anything else. Answers 204 |
| GET | `/api/opcua/configurations` | `configurations` (each with `status`, `status_reason`, `other_server`, `root` (the device's asset: `node_id`, `browse_path`, `name`, `parts`, and its `device`: `name`, `type`, `path`, `part_of`, `manufacturer`, `model`, `serial_number`, `hardware_revision`, `software_revision`, `asset_id`; null without one), `variables_total`, `variables_active`, `has_password`; never the password), `current` (the first Online one) and `client` (the last health check: `endpoint_url`, `state`, `connected`, `reachable`, `served`) |
| POST | `/api/opcua/configurations` | `{name, endpoint_url, security_policy_uri, message_security_mode, user_token_type, username, password, node_id}` (`folder_node_id` is still accepted for `node_id`): save the configuration, one asset per part of the device (active, each with its `parent_asset_id`) and their variables (inactive), then push. 409 if the device, or one of its parts, is already an asset of another configuration of that server |
| PUT | `/api/opcua/configurations/{id}` | the same body: a blank password keeps the stored one; another device replaces the old device's rows (409 as for POST); another server needs another device |
| POST | `/api/opcua/configurations/{id}/push` | push the configuration and its onboarded variables again |
| DELETE | `/api/opcua/configurations/{id}` | tell the client to stop serving it, then delete its rows |
| GET | `/api/opcua/configurations/{id}/variables` | the picker: the device's variables, the device's own first and then by part, each with `asset_id`, `part`, `part_path`, `is_active`, `access`, `writable`, `eu_low`, `eu_high`, `state_labels`, `definition`, `nameplate`, and the current value read through the client (`live: true`); parts and variables the server added since are stored (inactive). Without the client: the stored values, with `error` saying why |
| POST | `/api/opcua/configurations/{id}/variables/onboard` | `{"attribute_ids": [...]}`: make them active, then push |
| GET | `/api/opcua/configurations/{id}/assets` | the device and its parts, the device first, each with `parent_asset_id` and its variables (named columns with `node_id`; `value` cut to 240 characters, `value_length` has the full length; `description`, `eu_low`, `eu_high`, `state_labels`, `definition`, `writable` from `node_info`) |
| GET | `/api/opcua/attributes/{id}` | one variable, with its whole value, `node_info` and `monitoring_options` |
| GET | `/api/opcua/attributes/{id}/history?limit=300` | the variable's recent numeric readings, `[[epochMillis, value], ...]`, oldest first (in memory) |
| GET | `/api/opcua/assets/{id}/history?limit=60` | the same for every variable of one part, by variable id |
| PUT | `/api/opcua/attributes/{id}/active` | `{"is_active": false}` (Remove from onboarding), then push |
| POST | `/api/opcua/attributes/{id}/write` | `{"value": "52.5"}`: write an onboarded variable through the client; answers the client's `{nodeId, dataType, value, statusCode, good}`. 400 for a variable that is not onboarded or a value that does not fit its type |
| POST | `/api/opcua/data` | readings from the client |

Errors are `{"error": "..."}`. When the client refuses (400, 404, 409, 503) its message and status
are passed on; when it does not answer, 502.

## Looking at the data

In phpMyAdmin, http://127.0.0.1:8081 (root / vdms), database `vdms`. Or in the console:

```bash
docker exec -it mock-vdms-mysql mysql --default-character-set=utf8mb4 -uroot -pvdms vdms
```

```sql
SELECT c.name, a.browse_path FROM opcua_configuration c JOIN opcua_asset a ON a.opcua_configuration_id = c.id;
SELECT name, is_active, value, unit, status_code, source_timestamp, timestamp FROM opcua_asset_attributes LIMIT 20;
```

`--default-character-set=utf8mb4` makes the console show `°C` correctly; the data itself is
UTF-8 either way.

## Reset

```bash
docker compose down -v      # removes MySQL, phpMyAdmin and the data
```

A database created before configurations became folders still has the unique key on
`(vdms_id, endpoint_url)`, which `ddl-auto: update` does not drop. Drop it once (the foreign key on
`vdms_id` needs an index of its own first):

```bash
docker exec mock-vdms-mysql mysql -uroot -pvdms vdms \
  -e "ALTER TABLE opcua_configuration ADD INDEX idx_opcua_config_vdms (vdms_id), DROP INDEX uk_opcua_config;"
```
