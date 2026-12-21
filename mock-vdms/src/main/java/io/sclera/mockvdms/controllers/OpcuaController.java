package io.sclera.mockvdms.controllers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.sclera.mockvdms.service.OpcuaDataIngest;
import io.sclera.mockvdms.service.OpcuaDataIngest.Ingested;
import io.sclera.mockvdms.service.OpcuaService;
import io.sclera.mockvdms.service.OpcuaService.AlreadyOnboardedException;
import io.sclera.mockvdms.service.OpcuaService.ClientConnection;
import io.sclera.mockvdms.service.OpcuaService.ClientSettings;
import io.sclera.mockvdms.service.OpcuaService.ConfigurationRequest;
import io.sclera.mockvdms.service.OpcuaService.ConfigurationView;
import io.sclera.mockvdms.service.OpcuaService.DeviceCategory;
import io.sclera.mockvdms.service.OpcuaService.DeviceOptions;
import io.sclera.mockvdms.service.OpcuaService.Result;
import io.sclera.mockvdms.service.OpcuaService.Variables;
import io.sclera.mockvdms.service.ReadingHistory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * The mock VDMS's OPC UA API: the onboarding page ({@code index.html}) uses it, and
 * the client sends its readings to {@code POST /data}.
 */
@RestController
@RequestMapping("/api/opcua")
public class OpcuaController {

  /** How much of a value the asset list carries; the point's own endpoint has all of it. */
  private static final int VALUE_PREVIEW = 240;

  private final OpcuaService service;
  private final OpcuaDataIngest ingest;
  private final ReadingHistory history;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;

  public OpcuaController(
      OpcuaService service, OpcuaDataIngest ingest, ReadingHistory history, JdbcTemplate jdbc, ObjectMapper json) {
    this.service = service;
    this.ingest = ingest;
    this.history = history;
    this.jdbc = jdbc;
    this.json = json;
  }

  // region client

  /** The client's own connection, to fill in step 1 of "Add configuration". */
  @GetMapping("/client")
  public ClientConnection client() {
    return service.clientConnection();
  }

  /** Step 1, "Connect & find assets": the client connects only when the server, the security or the user differ. */
  @PostMapping("/client/connect")
  public Map<String, Object> connectClient(@RequestBody ClientSettings settings) {
    return service.connectClient(settings);
  }

  /**
   * Step 2: the devices of the client's server with their parts, and the folders of values outside
   * devices, each with its category.
   */
  @GetMapping("/devices")
  public DeviceOptions devices() {
    return service.devices();
  }

  /** The user's category for one device or folder: {@code {"endpoint_url", "node_id", "category": "DEVICE" | "SYSTEM" | null}}. */
  @PutMapping("/devices/category")
  public ResponseEntity<Void> deviceCategory(@RequestBody DeviceCategory request) {
    service.setDeviceCategory(request);
    return ResponseEntity.noContent().build();
  }

  // endregion

  // region configurations

  /**
   * The configurations with status, device and counts. {@code current} is the first Online one,
   * {@code client} what the client reported at the last health check.
   */
  @GetMapping("/configurations")
  public Map<String, Object> configurations() {
    List<ConfigurationView> list = service.list();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("current", list.stream().filter(c -> "Online".equals(c.status())).map(ConfigurationView::id)
        .findFirst().orElse(null));
    body.put("client", service.lastClient());
    body.put("configurations", list);
    return body;
  }

  @PostMapping("/configurations")
  public ConfigurationView create(@RequestBody ConfigurationRequest request) {
    return service.create(request);
  }

  @PutMapping("/configurations/{id}")
  public ConfigurationView update(@PathVariable String id, @RequestBody ConfigurationRequest request) {
    return service.update(id, request);
  }

  @PostMapping("/configurations/{id}/push")
  public Result push(@PathVariable String id) {
    return service.push(id);
  }

  @DeleteMapping("/configurations/{id}")
  public ResponseEntity<Void> delete(@PathVariable String id) {
    service.delete(id);
    return ResponseEntity.noContent().build();
  }

  /** The device's variables, with current values read through the client (else the stored ones). */
  @GetMapping("/configurations/{id}/variables")
  public Variables variables(@PathVariable String id) {
    return service.variables(id);
  }

  /** "Onboard N variables": {@code {"attribute_ids": [...]}}. */
  @PostMapping("/configurations/{id}/variables/onboard")
  public Result onboard(@PathVariable String id, @RequestBody Map<String, List<String>> body) {
    return service.onboard(id, body.get("attribute_ids"));
  }

  /**
   * The assets of a configuration with their points, for the page. Named columns only: the points'
   * JSON columns stay out of the list (GET /attributes/{id} has them).
   */
  @GetMapping("/configurations/{id}/assets")
  public List<Map<String, Object>> assets(@PathVariable String id) {
    Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
    jdbc.query("SELECT id, parent_asset_id, node_id, name, user_data_name, browse_path, category, is_active, node_info "
            + "FROM opcua_asset WHERE opcua_configuration_id = ? ORDER BY parent_asset_id IS NOT NULL, browse_path",
        rs -> {
          Map<String, Object> a = new LinkedHashMap<>();
          a.put("id", rs.getString("id"));
          a.put("parent_asset_id", rs.getString("parent_asset_id"));
          a.put("node_id", rs.getString("node_id"));
          a.put("name", rs.getString("name"));
          a.put("user_data_name", rs.getString("user_data_name"));
          a.put("browse_path", rs.getString("browse_path"));
          a.put("category", rs.getString("category"));
          a.put("is_active", rs.getBoolean("is_active"));
          a.put("node_info", parse(rs.getString("node_info")));
          a.put("points", new ArrayList<Map<String, Object>>());
          byId.put(rs.getString("id"), a);
        }, id);
    // value is cut to VALUE_PREVIEW characters (an array can be hundreds of KB); value_length says
    // whether it was. GET /attributes/{id} has the whole value.
    jdbc.query("SELECT id, opcua_asset_id, node_id, name, display_name, browse_path, data_type, unit, "
            + "LEFT(value, " + VALUE_PREVIEW + ") AS value, CHAR_LENGTH(value) AS value_length, status_code, "
            + "source_timestamp, timestamp, is_active, "
            + "JSON_VALUE(node_info, '$.description') AS description, "
            + "JSON_EXTRACT(node_info, '$.stateLabels') AS state_labels, "
            + "JSON_VALUE(node_info, '$.definition') AS definition, "
            + "JSON_VALUE(node_info, '$.euRange.low' RETURNING DOUBLE) AS eu_low, "
            + "JSON_VALUE(node_info, '$.euRange.high' RETURNING DOUBLE) AS eu_high, "
            + "COALESCE(JSON_VALUE(node_info, '$.userAccessLevel' RETURNING SIGNED), "
            + "JSON_VALUE(node_info, '$.accessLevel' RETURNING SIGNED)) AS access_level "
            + "FROM opcua_asset_attributes WHERE opcua_configuration_id = ? ORDER BY browse_path",
        rs -> {
          Map<String, Object> p = new LinkedHashMap<>();
          p.put("id", rs.getString("id"));
          p.put("node_id", rs.getString("node_id"));
          p.put("name", rs.getString("name"));
          p.put("display_name", rs.getString("display_name"));
          p.put("browse_path", rs.getString("browse_path"));
          p.put("data_type", rs.getString("data_type"));
          p.put("unit", rs.getString("unit"));
          p.put("value", rs.getString("value"));
          p.put("value_length", rs.getObject("value_length"));
          p.put("status_code", rs.getString("status_code"));
          p.put("source_timestamp", rs.getObject("source_timestamp"));
          p.put("timestamp", rs.getObject("timestamp"));
          p.put("is_active", rs.getBoolean("is_active"));
          p.put("description", rs.getString("description"));
          p.put("state_labels", parse(rs.getString("state_labels")));
          p.put("definition", rs.getString("definition"));
          p.put("eu_low", rs.getObject("eu_low"));
          p.put("eu_high", rs.getObject("eu_high"));
          // CurrentWrite (bit 1) of UserAccessLevel, else of AccessLevel
          p.put("writable", (rs.getInt("access_level") & 2) != 0);
          Map<String, Object> asset = byId.get(rs.getString("opcua_asset_id"));
          if (asset != null) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> points = (List<Map<String, Object>>) asset.get("points");
            points.add(p);
          }
        }, id);
    return new ArrayList<>(byId.values());
  }

  // endregion

  // region points and assets

  /** One point with everything, node_info and monitoring_options included. */
  @GetMapping("/attributes/{id}")
  public Map<String, Object> attribute(@PathVariable String id) {
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, opcua_asset_id, opcua_configuration_id, node_key, "
        + "node_id, namespace_uri, browse_path, cached_node_id, item_type, attribute_id, data_type, value, status_code, "
        + "source_timestamp, node_info, monitoring_options, name, display_name, unit, category, sub_category, is_active, "
        + "timestamp FROM opcua_asset_attributes WHERE id = ?", id);
    if (rows.isEmpty()) {
      throw new NoSuchElementException("No point " + id);
    }
    Map<String, Object> row = new LinkedHashMap<>(rows.get(0));
    row.put("node_info", parse((String) row.get("node_info")));
    row.put("monitoring_options", parse((String) row.get("monitoring_options")));
    return row;
  }

  /** The readings kept in memory for one point, oldest first: {@code [[epochMillis, value], ...]}. */
  @GetMapping("/attributes/{id}/history")
  public List<Object[]> attributeHistory(@PathVariable String id, @RequestParam(defaultValue = "300") int limit) {
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT opcua_configuration_id, node_key FROM opcua_asset_attributes WHERE id = ?", id);
    if (rows.isEmpty()) {
      throw new NoSuchElementException("No point " + id);
    }
    return pairs(history.get((String) rows.get(0).get("opcua_configuration_id"), (String) rows.get(0).get("node_key"),
        clamp(limit)));
  }

  /** The readings kept in memory for every point of one asset, by point id; points without any are left out. */
  @GetMapping("/assets/{id}/history")
  public Map<String, List<Object[]>> assetHistory(
      @PathVariable String id, @RequestParam(defaultValue = "60") int limit) {
    Map<String, List<Object[]>> byPoint = new LinkedHashMap<>();
    jdbc.query("SELECT id, opcua_configuration_id, node_key FROM opcua_asset_attributes WHERE opcua_asset_id = ?",
        rs -> {
          List<ReadingHistory.Sample> samples = history.get(rs.getString("opcua_configuration_id"),
              rs.getString("node_key"), clamp(limit));
          if (!samples.isEmpty()) {
            byPoint.put(rs.getString("id"), pairs(samples));
          }
        }, id);
    return byPoint;
  }

  /** Each reading as {@code [epochMillis, value]}, so the JSON stays small; a Boolean is 1 or 0. */
  private static List<Object[]> pairs(List<ReadingHistory.Sample> samples) {
    return samples.stream().map(s -> new Object[] {s.t(), s.v()}).toList();
  }

  private static int clamp(int limit) {
    return Math.max(1, Math.min(limit, 300));
  }

  @PutMapping("/attributes/{id}/active")
  public Result setPointActive(@PathVariable String id, @RequestBody Map<String, Boolean> body) {
    return service.setPointActive(id, Boolean.TRUE.equals(body.get("is_active")));
  }

  /** "Write new value" of an onboarded variable: {@code {"value": "52.5"}}; answers the server's StatusCode. */
  @PostMapping("/attributes/{id}/write")
  public JsonNode write(@PathVariable String id, @RequestBody Map<String, String> body) {
    return service.write(id, body.get("value"));
  }

  // endregion

  /** Readings from the OPC UA client (its handler "vdms:<configuration id>"): batches of JSON. */
  @PostMapping("/data")
  public Ingested data(@RequestHeader("X-Configuration-Id") String configurationId, @RequestBody JsonNode batch) {
    return ingest.ingest(configurationId, batch);
  }

  // region errors

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
  }

  /** An asset that another configuration of the server already onboards. */
  @ExceptionHandler(AlreadyOnboardedException.class)
  ResponseEntity<Map<String, String>> conflict(AlreadyOnboardedException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(NoSuchElementException.class)
  ResponseEntity<Map<String, String>> notFound(NoSuchElementException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  /** The client is unreachable. */
  @ExceptionHandler(IllegalStateException.class)
  ResponseEntity<Map<String, String>> unavailable(IllegalStateException e) {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", e.getMessage()));
  }

  /**
   * The client refused or failed: its own message goes to the page, with its status when it is the
   * caller's doing (400, 404, 409) or the server's (503: not connected), else 502.
   */
  @ExceptionHandler(RestClientException.class)
  ResponseEntity<Map<String, String>> clientFailed(RestClientException e) {
    if (e instanceof RestClientResponseException r) {
      JsonNode body = parse(r.getResponseBodyAsString());
      String message = body == null || body.path("message").isMissingNode() ? r.getStatusText()
          : body.path("message").asText();
      HttpStatusCode status = r.getStatusCode();
      boolean passOn = status.value() == 400 || status.value() == 403 || status.value() == 404
          || status.value() == 409 || status.value() == 503;
      return ResponseEntity.status(passOn ? status : HttpStatus.BAD_GATEWAY)
          .body(Map.of("error", "OPC UA client: " + message));
    }
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
        .body(Map.of("error", "The OPC UA client does not answer: " + e.getMessage()));
  }

  // endregion

  private JsonNode parse(String text) {
    if (text == null) {
      return null;
    }
    try {
      return json.readTree(text);
    } catch (Exception e) {
      return null;
    }
  }
}
