package io.sclera.mockvdms.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The hot path: readings from the client land in value, status_code and source_timestamp. Each
 * batch from the client becomes one JDBC batch of UPDATEs on the unique key (configuration,
 * node_key); a point read several times in one batch is written once, with its last reading. The
 * JSON columns are never touched here.
 *
 * <p>The batch is one transaction: MySQL flushes its logs to disk at every commit, so committing
 * each row on its own limited the mock to about 50 points a second.
 */
@Service
public class OpcuaDataIngest {

  /** What one batch did. */
  public record Ingested(int received, int points, int updated) {}

  private static final String UPDATE = "UPDATE opcua_asset_attributes "
      + "SET value = ?, status_code = ?, source_timestamp = ?, timestamp = ? "
      + "WHERE opcua_configuration_id = ? AND node_key = ? AND is_active = 1";

  private final JdbcTemplate jdbc;
  private final ReadingHistory history;

  public OpcuaDataIngest(JdbcTemplate jdbc, ReadingHistory history) {
    this.jdbc = jdbc;
    this.history = history;
  }

  /**
   * @param configurationId from the client's {@code X-Configuration-Id} header
   * @param batch the client's body: {@code {handler, source, sentAt, readings: [...]}}
   */
  @Transactional
  public Ingested ingest(String configurationId, JsonNode batch) {
    JsonNode readings = batch.path("readings");
    Map<String, JsonNode> latest = new LinkedHashMap<>();
    for (JsonNode r : readings) {
      String nodeId = OpcuaService.text(r, "nodeId");
      if (nodeId != null) {
        latest.put(nodeId, r);
      }
    }
    BigInteger now = NodeKeys.now();
    List<Object[]> rows = new ArrayList<>(latest.size());
    latest.forEach((nodeId, r) -> rows.add(new Object[] {
        valueText(r.path("value")),
        OpcuaService.text(r.path("statusCode"), "name"),
        NodeKeys.epochMillis(OpcuaService.text(r, "sourceTimestamp")),
        now,
        configurationId,
        NodeKeys.of(nodeId)
    }));
    int updated = 0;
    if (!rows.isEmpty()) {
      int[] counts = jdbc.batchUpdate(UPDATE, rows);
      List<JsonNode> written = new ArrayList<>(latest.values());
      for (int i = 0; i < counts.length; i++) {
        if (counts[i] > 0) {
          updated += counts[i];
          remember(configurationId, (String) rows.get(i)[5], (BigInteger) rows.get(i)[2], now, written.get(i));
        }
      }
    }
    return new Ingested(readings.size(), rows.size(), updated);
  }

  /** Numbers and Booleans go to the trend history; other values have no line to draw. */
  private void remember(String configurationId, String nodeKey, BigInteger sourceTime, BigInteger now, JsonNode r) {
    JsonNode value = r.path("value");
    double v;
    if (value.isNumber()) {
      v = value.doubleValue();
    } else if (value.isBoolean()) {
      v = value.booleanValue() ? 1 : 0;
    } else {
      return;
    }
    if (Double.isFinite(v)) {
      history.add(configurationId, nodeKey, (sourceTime != null ? sourceTime : now).longValue(), v);
    }
  }

  /** The reading as text, like every other protocol here: numbers and text as they are, the rest as JSON. */
  static String valueText(JsonNode value) {
    if (value == null || value.isMissingNode() || value.isNull()) {
      return null;
    }
    return value.isValueNode() ? value.asText() : value.toString();
  }
}
