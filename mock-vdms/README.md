# Mock VDMS (OPC UA)

A small stand-in for the VDMS edge server, to test the OPC UA client end to end. It stores the OPC UA
edge schema's three tables in MySQL and shows them on a dashboard:

```
opcua_configuration      one OPC UA server connection
  opcua_asset            one onboarded Object (a device, or the parent node of points without one)
    opcua_asset_attributes   one point: value, status_code, source_timestamp, node_info
```

Two changes from `opcua-edge-schema-full-reference.html`:
- `node_key = SHA-256(node_id)`, where `node_id` is the client's `nsu=<namespace URI>;s=<id>` NodeId.
- `opcua_asset_attributes` also has `opcua_configuration_id`, and its unique key is
  `(opcua_configuration_id, node_key)`, so a reading finds its row directly.

Kept simple:
- HTTP both ways instead of RabbitMQ.
- One configuration at a time, because the client holds one connection.
- Onboarding adds every point the client found, all active.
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
"$JAVA_HOME/bin/java" -jar target/mock-vdms-1.0.0-SNAPSHOT.jar
```

On Windows, stop the running jar before building again, including a build of the whole
repository: it locks the file. The Docker image build does not compile this module; it only
reads its `pom.xml`.

Two pages:

- **Dashboard**, http://127.0.0.1:9090. It shows the data; it changes nothing.
  - **Top:** connection state, number of devices and points, share of points with Good quality,
    and the time of the last reading.
  - **Overview:** a card per device with its nameplate and key readings. "All assets" adds the
    folders.
  - **Device or folder view:** its nameplate, then each point as a tile: value, unit, quality,
    trend line and position in its engineering range. "Table" lists the same points as rows.
  - **Point details:** click a point. A chart of its recent readings (hover, or use the arrow
    keys, to read values) and its `node_info`.
  - Search, a quality filter, and light and dark themes. The address bar keeps the open device
    and point, so a link reopens the same view.
- **Setup**, http://127.0.0.1:9090/setup.html.
  1. Add the server; the form is filled in for Prosys. VDMS saves the row and pushes it to the
     client.
  2. Wait for the lamp to turn green (`is_connected`, checked every 15 s), then press **Onboard**.
  3. The checkboxes switch a point, or a whole asset, on or off.

The trend lines and charts use the last 300 numeric readings of each point. They are kept in
memory, so they start empty when the mock VDMS starts: MySQL stores only the latest value, as in
the schema.

`src/main/resources/application.yml` holds the settings:
- `vdms.client-url`: the client's API, `http://127.0.0.1:8080`.
- `vdms.public-url`: how the client reaches this application. It is
  `http://host.docker.internal:9090` because the client runs in Docker; use
  `http://127.0.0.1:9090` when the client runs as a plain jar.

## How the two talk

```
VDMS ── POST /api/vdms/connection ─► client   configuration + dataUrl; the client connects
VDMS ── GET  /api/vdms/assets ─────► client   assets and points with node_info → INSERT/UPDATE rows
VDMS ── PUT  /api/vdms/points ─────► client   NodeIds of the active points
VDMS ◄─ POST /api/opcua/data ─────── client   batches of readings → UPDATE value, status_code, source_timestamp, timestamp
VDMS ── GET  /api/vdms/connection ─► client   every 15 s: is_connected; after a client restart, push again
```

A reading finds its row like this:
- The configuration comes from the `X-Configuration-Id` header.
- `node_key` is SHA-256 of the reading's `nodeId`.

The ingest runs one JDBC batch `UPDATE … WHERE opcua_configuration_id = ? AND node_key = ? AND is_active = 1`
per batch. If a point appears several times in one batch, only its last reading is written.

## Mock VDMS API

| Method | Path | |
|---|---|---|
| GET | `/api/opcua/configurations` | the configurations and the current one |
| POST | `/api/opcua/configurations` | `{name, endpoint_url, security_policy_uri, message_security_mode, user_token_type, username, password}`: save, then push |
| POST | `/api/opcua/configurations/{id}/push` | push the configuration and active points again |
| POST | `/api/opcua/configurations/{id}/onboard` | read the client's assets and points and write them (keeps `user_data_name`, `display_name`, `category`, `is_active`) |
| DELETE | `/api/opcua/configurations/{id}` | tell the client to disconnect, then delete the rows |
| GET | `/api/opcua/configurations/{id}/assets` | assets with points (named columns; `value` cut to 240 characters, `value_length` has the full length; `description`, `eu_low`, `eu_high` from `node_info`) |
| GET | `/api/opcua/attributes/{id}` | one point, with its whole value, `node_info` and `monitoring_options` |
| GET | `/api/opcua/attributes/{id}/history?limit=300` | the point's recent numeric readings, `[[epochMillis, value], ...]`, oldest first (in memory) |
| GET | `/api/opcua/assets/{id}/history?limit=60` | the same for every point of an asset, by point id |
| PUT | `/api/opcua/attributes/{id}/active` | `{"is_active": false}` |
| PUT | `/api/opcua/assets/{id}/active` | `{"is_active": false}`: all of the asset's points |
| POST | `/api/opcua/data` | readings from the client |

## Looking at the data

In phpMyAdmin, http://127.0.0.1:8081 (root / vdms), database `vdms`. Or in the console:

```bash
docker exec -it mock-vdms-mysql mysql --default-character-set=utf8mb4 -uroot -pvdms vdms
```

```sql
SELECT name, value, unit, status_code, source_timestamp, timestamp FROM opcua_asset_attributes LIMIT 20;
SELECT name, JSON_PRETTY(node_info) FROM opcua_asset WHERE name = 'AirCompressor-1';
```

`--default-character-set=utf8mb4` makes the console show `°C` correctly; the data itself is
UTF-8 either way.

## Reset

```bash
docker compose down -v      # removes MySQL, phpMyAdmin and the data
```
