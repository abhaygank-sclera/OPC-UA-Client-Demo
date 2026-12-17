# Mock VDMS (OPC UA)

A small stand-in for the VDMS edge server, to test the OPC UA client end to end. It stores the OPC UA
edge schema's three tables in MySQL (and one of its own), onboards folders of the client's server, and shows their live values:

```
opcua_configuration      one folder of an OPC UA server, with the connection settings
  opcua_asset            the folder: an Object with variables directly under it
    opcua_asset_attributes   one variable: value, status_code, source_timestamp, node_info
opcua_folder_override    the user's "Show as device" or "Hide" for one folder of a server (not in the edge schema)
```

Changes from `opcua-edge-schema-full-reference.html`:
- `node_key = SHA-256(node_id)`, where `node_id` is the client's `nsu=<namespace URI>;s=<id>` NodeId.
- `opcua_asset_attributes` also has `opcua_configuration_id`, and its unique key is
  `(opcua_configuration_id, node_key)`, so a reading finds its row directly.
- **No unique key on `opcua_configuration (vdms_id, endpoint_url)`.** A configuration here is one
  folder, so several configurations share a server. The real schema needs the same change for this
  flow.

Kept simple:
- HTTP both ways instead of RabbitMQ.
- A configuration uses the server the OPC UA client is connected to. The client holds one
  connection, so the configurations on that server are served at once, over one session; a
  configuration on another server is Offline until the client is back there.
- Saving a configuration stores its folder's variables as a catalogue, inactive. Onboarding a
  variable makes it active: only active variables are monitored and send readings.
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

One page:

- **Configurations**, http://127.0.0.1:9090 (the home page).
  - **List:** one card per configuration with its status (Online, Connecting or Offline, with the
    reason), how many of its folder's variables are onboarded, the folder, the credentials and the
    server.
  - **Add configuration**, step 1 *Server & credentials*: the endpoint is the OPC UA client's, read
    from the client and not editable; security and sign-in are filled in from the client's session.
    **Connect & find folders** reconnects the client only when the security or the user differ (a
    blank password keeps the client's sign-in), waits until it is connected and has browsed the
    server.
  - Step 2 *Folder with values*: every Object with variables directly under it, however deep,
    with the number of variables and their first names; "Configured" marks a folder another
    configuration uses. The list has three groups, from the client's `category` of each folder:
    - **Devices** and **Unclassified** (the server does not say) are open.
    - **Other folders** (test data, memory, server internals, nameplates) is closed. It still shows
      the chosen folder and those in use, a search looks into it, and its folders can be chosen too.
    - **Show as device** and **Hide** overrule the client for that folder of that server, whichever
      configurations exist, until **Reset**. They only move it in this list: what is onboarded stays.

    **Save configuration** stores the configuration, the folder and its variables (inactive) and
    pushes the configuration to the client, then opens the picker.
  - **Onboard variables:** the folder's variables with their current values read from the server,
    unit, EU range, data type and access. Properties that only describe the device (Manufacturer,
    SerialNumber, …) are marked "Nameplate" and listed last. The chosen ones become active and the
    client monitors them.
  - **Dials:** one per onboarded variable, with the value VDMS stored from the client's readings,
    refreshed every 2 s. The ring is red (with "Out of range" or the status written in the dial)
    outside the EU range or for a Bad status, green for a Boolean, amber for a writable number,
    blue for a read-only one. A state the server has a label for shows it, with the raw value below:
    "Running" for `true`. Click a dial for its metadata, **Write new value** (writable variables)
    and **Remove from onboarding**.
  - **Edit configuration** (a new folder replaces the old folder's rows) and **Delete** (the
    client stops serving it, then the rows are deleted).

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
VDMS ── GET  /api/vdms/folders ───────► client   (step 2) Objects with variables directly under them
VDMS ── GET  /api/vdms/folder?nodeId= ► client   (save, picker) the folder and its variables with node_info, and their values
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
| POST | `/api/opcua/client/connect` | step 1: `{endpoint_url, security_policy_uri, message_security_mode, user_token_type, username, password}`. 400 if the endpoint is not the client's server, or a password is needed (another user). Answers `{reconnecting, message}` |
| GET | `/api/opcua/folders` | step 2: `{endpoint_url, discovering, folders[]}`, each with `node_id`, `path`, `display_name`, `type_definition`, `device`, `variables`, `names` (up to 4), `category` (`DEVICE`, `SYSTEM`, `METADATA`, `UNKNOWN`; the user's when `overridden`), `auto_category` (the client's), `rule`, `reason`, `evidence`, `configured_by` (`[{id, name}]`) |
| PUT | `/api/opcua/folders/category` | `{endpoint_url, node_id, category}`: `DEVICE` (Show as device), `SYSTEM` (Hide) or `null` (Reset). 400 for anything else. Answers 204 |
| GET | `/api/opcua/configurations` | `configurations` (each with `status`, `status_reason`, `other_server`, `folder`, `variables_total`, `variables_active`, `has_password`; never the password), `current` (the first Online one) and `client` (the last health check: `endpoint_url`, `state`, `connected`, `reachable`, `served`) |
| POST | `/api/opcua/configurations` | `{name, endpoint_url, security_policy_uri, message_security_mode, user_token_type, username, password, folder_node_id}`: save the configuration, its folder (active) and the folder's variables (inactive), then push |
| PUT | `/api/opcua/configurations/{id}` | the same body: a blank password keeps the stored one; a new folder replaces the old folder's rows |
| POST | `/api/opcua/configurations/{id}/push` | push the configuration and its onboarded variables again |
| DELETE | `/api/opcua/configurations/{id}` | tell the client to stop serving it, then delete its rows |
| GET | `/api/opcua/configurations/{id}/variables` | the picker: the folder's variables with `is_active`, `access`, `writable`, `eu_low`, `eu_high`, `state_labels`, `definition`, `nameplate`, and the current value read through the client (`live: true`); variables the server added since are stored (inactive). Without the client: the stored values, with `error` saying why |
| POST | `/api/opcua/configurations/{id}/variables/onboard` | `{"attribute_ids": [...]}`: make them active, then push |
| GET | `/api/opcua/configurations/{id}/assets` | the folder with its variables (named columns with `node_id`; `value` cut to 240 characters, `value_length` has the full length; `description`, `eu_low`, `eu_high`, `state_labels`, `definition`, `writable` from `node_info`) |
| GET | `/api/opcua/attributes/{id}` | one variable, with its whole value, `node_info` and `monitoring_options` |
| GET | `/api/opcua/attributes/{id}/history?limit=300` | the variable's recent numeric readings, `[[epochMillis, value], ...]`, oldest first (in memory) |
| GET | `/api/opcua/assets/{id}/history?limit=60` | the same for every variable of a folder, by variable id |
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
