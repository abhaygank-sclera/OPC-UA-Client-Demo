package io.sclera.mockvdms.controllers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.sclera.mockvdms.models.OpcuaConfiguration;
import io.sclera.mockvdms.service.OpcuaDataIngest;
import io.sclera.mockvdms.service.OpcuaDataIngest.Ingested;
import io.sclera.mockvdms.service.OpcuaService;
import io.sclera.mockvdms.service.OpcuaService.CreateConfiguration;
import io.sclera.mockvdms.service.OpcuaService.Result;
import io.sclera.mockvdms.service.ReadingHistory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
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

/** The mock VDMS's OPC UA API: what the page uses, and where the client sends its readings. */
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

  // region configurations

  @GetMapping("/configurations")
  public Map<String, Object> configurations() {
    List<OpcuaConfiguration> list = service.list();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("current", service.current());
    body.put("configurations", list);
    return body;
  }

  @PostMapping("/configurations")
  public Result create(@RequestBody CreateConfiguration request) {
    return service.create(request);
  }

  @PostMapping("/configurations/{id}/push")
  public Result push(@PathVariable String id) {
    return service.push(id);
  }

  @PostMapping("/configurations/{id}/onboard")
  public Result onboard(@PathVariable String id) {
    return service.onboard(id);
  }

  @DeleteMapping("/configurations/{id}")
  public ResponseEntity<Void> delete(@PathVariable String id) {
    service.delete(id);
    return ResponseEntity.noContent().build();
  }

  /**
   * The assets of a configuration with their points, for the page. Named columns only: the points'
   * JSON columns stay out of the list (GET /attributes/{id} has them).
   */
  @GetMapping("/configurations/{id}/assets")
  public List<Map<String, Object>> assets(@PathVariable String id) {
    Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
    jdbc.query("SELECT id, name, user_data_name, browse_path, category, is_active, node_info "
            + "FROM opcua_asset WHERE opcua_configuration_id = ? ORDER BY browse_path",
        rs -> {
          Map<String, Object> a = new LinkedHashMap<>();
          a.put("id", rs.getString("id"));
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
    jdbc.query("SELECT id, opcua_asset_id, name, display_name, browse_path, data_type, unit, "
            + "LEFT(value, " + VALUE_PREVIEW + ") AS value, CHAR_LENGTH(value) AS value_length, status_code, "
            + "source_timestamp, timestamp, is_active, "
            + "JSON_VALUE(node_info, '$.description') AS description, "
            + "JSON_VALUE(node_info, '$.euRange.low' RETURNING DOUBLE) AS eu_low, "
            + "JSON_VALUE(node_info, '$.euRange.high' RETURNING DOUBLE) AS eu_high "
            + "FROM opcua_asset_attributes WHERE opcua_configuration_id = ? ORDER BY browse_path",
        rs -> {
          Map<String, Object> p = new LinkedHashMap<>();
          p.put("id", rs.getString("id"));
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
          p.put("eu_low", rs.getObject("eu_low"));
          p.put("eu_high", rs.getObject("eu_high"));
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

  @PutMapping("/assets/{id}/active")
  public Result setAssetActive(@PathVariable String id, @RequestBody Map<String, Boolean> body) {
    return service.setAssetActive(id, Boolean.TRUE.equals(body.get("is_active")));
  }

  // endregion

  /** Readings from the OPC UA client (its "vdms" handler): batches of JSON. */
  @PostMapping("/data")
  public Ingested data(@RequestHeader("X-Configuration-Id") String configurationId, @RequestBody JsonNode batch) {
    return ingest.ingest(configurationId, batch);
  }

  // region errors

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(NoSuchElementException.class)
  ResponseEntity<Map<String, String>> notFound(NoSuchElementException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(RestClientException.class)
  ResponseEntity<Map<String, String>> clientFailed(RestClientException e) {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", "OPC UA client: " + e.getMessage()));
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
