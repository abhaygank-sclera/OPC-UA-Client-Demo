package io.sclera.mockvdms.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.sclera.mockvdms.models.OpcuaAsset;
import io.sclera.mockvdms.models.OpcuaAssetAttributes;
import io.sclera.mockvdms.models.OpcuaConfiguration;
import io.sclera.mockvdms.models.Vdms;
import io.sclera.mockvdms.repositories.OpcuaAssetAttributesRepository;
import io.sclera.mockvdms.repositories.OpcuaAssetRepository;
import io.sclera.mockvdms.repositories.OpcuaConfigurationRepository;
import io.sclera.mockvdms.repositories.VdmsRepository;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;

/**
 * The OPC UA integration of the mock VDMS: configurations, onboarding, the active point list and
 * the health loop. The client holds one connection, so one configuration is "current": the one last
 * created, pushed or onboarded (after a VDMS restart, the first one).
 */
@Service
public class OpcuaService {

  private static final Logger log = LoggerFactory.getLogger(OpcuaService.class);

  /** Body of {@code POST /api/opcua/configurations}, written by the operator. */
  public record CreateConfiguration(
      String name, String endpoint_url, String security_policy_uri, String message_security_mode,
      String user_token_type, String username, String password) {}

  /** What a push or an onboarding did, for the page. */
  public record Result(String configuration_id, String message, JsonNode client) {}

  private final VdmsRepository vdmsRepository;
  private final OpcuaConfigurationRepository configurations;
  private final OpcuaAssetRepository assets;
  private final OpcuaAssetAttributesRepository attributes;
  private final OpcuaClientGateway client;
  private final ObjectMapper json;
  private final String vdmsId;

  private volatile String current;

  public OpcuaService(
      VdmsRepository vdmsRepository, OpcuaConfigurationRepository configurations, OpcuaAssetRepository assets,
      OpcuaAssetAttributesRepository attributes, OpcuaClientGateway client, ObjectMapper json,
      @Value("${vdms.id}") String vdmsId) {
    this.vdmsRepository = vdmsRepository;
    this.configurations = configurations;
    this.assets = assets;
    this.attributes = attributes;
    this.client = client;
    this.json = json;
    this.vdmsId = vdmsId;
  }

  /** Creates the one vdms row, and picks the current configuration after a restart. */
  @EventListener(ApplicationReadyEvent.class)
  public void init() {
    if (!vdmsRepository.existsById(vdmsId)) {
      Vdms vdms = new Vdms(vdmsId);
      vdms.setProperty_name("Mock VDMS");
      vdms.setActivation_status("active");
      vdms.setStatus(1);
      vdms.setTimezone("Asia/Kolkata");
      vdms.setCreation_timestamp(NodeKeys.now());
      vdmsRepository.save(vdms);
      log.info("Created vdms row {}", vdmsId);
    }
    configurations.findByVdms(vdmsId).stream().findFirst().ifPresent(c -> current = c.getId());
    log.info("Readings are expected at {} (vdms.public-url)", client.dataUrl());
  }

  public List<OpcuaConfiguration> list() {
    return configurations.findByVdms(vdmsId);
  }

  public String current() {
    return current;
  }

  /** Saves the configuration, then pushes it. If the client is down, the row is still saved. */
  @Transactional
  public Result create(CreateConfiguration request) {
    String endpoint = required(request.endpoint_url(), "endpoint_url").trim();
    if (configurations.existsByEndpoint(vdmsId, endpoint)) {
      throw new IllegalArgumentException("This server is already configured: " + endpoint);
    }
    OpcuaConfiguration c = new OpcuaConfiguration();
    c.setId(UUID.randomUUID().toString());
    c.setVdms(vdmsRepository.getReferenceById(vdmsId));
    c.setName(request.name() == null || request.name().isBlank() ? endpoint : request.name().trim());
    c.setEndpoint_url(endpoint);
    c.setSecurity_policy_uri(orDefault(request.security_policy_uri(), "http://opcfoundation.org/UA/SecurityPolicy#None"));
    c.setMessage_security_mode(orDefault(request.message_security_mode(), "None"));
    c.setUser_token_type(orDefault(request.user_token_type(), "Anonymous"));
    c.setUsername(blankToNull(request.username()));
    c.setPassword(blankToNull(request.password()));
    c.setConnection_options("{\"endpointSubstitution\": true}");
    configurations.save(c);
    current = c.getId();
    return push(c);
  }

  /** Sends the configuration and its active points to the client (best effort). */
  public Result push(String configurationId) {
    OpcuaConfiguration c = find(configurationId);
    current = c.getId();
    return push(c);
  }

  private Result push(OpcuaConfiguration c) {
    try {
      JsonNode status = client.connect(c);
      List<String> nodeIds = attributes.activeNodeIds(c.getId());
      JsonNode points = nodeIds.isEmpty() ? null : client.points(c.getId(), nodeIds);
      String message = "Pushed to the client" + (points == null ? "" : ", " + nodeIds.size() + " active points");
      log.info("Configuration {}: {}", c.getName(), message);
      return new Result(c.getId(), message, points != null ? points : status);
    } catch (RestClientException e) {
      log.warn("Configuration {} saved but not pushed: {}", c.getName(), e.getMessage());
      return new Result(c.getId(), "Saved; the client did not answer (" + e.getMessage()
          + "). The health loop pushes it when the client is back.", null);
    }
  }

  /**
   * Reads the client's assets and points and writes them: new ones are added, known ones (by
   * node_key) get the server's current names and node_info, and keep what the operator set
   * (user_data_name, display_name, category, is_active). Rows the client no longer reports stay.
   */
  @Transactional
  public Result onboard(String configurationId) {
    OpcuaConfiguration c = find(configurationId);
    current = c.getId();
    client.connect(c);
    JsonNode data = client.assets();
    int pointCount = data.path("points").asInt();
    if (pointCount == 0) {
      return new Result(c.getId(), "The client has found no points yet (discovery still running?). Try again shortly.",
          null);
    }
    Map<String, OpcuaAsset> knownAssets = assets.findByConfiguration(c.getId()).stream()
        .collect(Collectors.toMap(OpcuaAsset::getNode_key, Function.identity()));
    Map<String, OpcuaAssetAttributes> knownPoints = attributes.findByConfiguration(c.getId()).stream()
        .collect(Collectors.toMap(OpcuaAssetAttributes::getNode_key, Function.identity()));
    int newAssets = 0;
    int newPoints = 0;
    for (JsonNode a : data.path("assets")) {
      String assetNodeId = text(a, "nodeId");
      String assetKey = NodeKeys.of(assetNodeId != null ? assetNodeId : "path:" + text(a, "browsePath"));
      OpcuaAsset asset = knownAssets.get(assetKey);
      if (asset == null) {
        asset = new OpcuaAsset();
        asset.setId(UUID.randomUUID().toString());
        asset.setOpcua_configuration(c);
        asset.setNode_key(assetKey);
        asset.setCategory("device".equals(text(a, "kind")) ? "device" : "generic");
        knownAssets.put(assetKey, asset);
        newAssets++;
      }
      asset.setNode_id(assetNodeId);
      asset.setNamespace_uri(Objects.requireNonNullElse(text(a, "namespaceUri"), ""));
      asset.setBrowse_path(text(a, "browsePath"));
      asset.setName(text(a, "name"));
      asset.setNode_info(toJson(a.path("nodeInfo")));
      asset.setTimestamp(NodeKeys.now());
      assets.save(asset);

      for (JsonNode p : a.path("points")) {
        String nodeId = text(p, "nodeId");
        String key = NodeKeys.of(nodeId);
        OpcuaAssetAttributes point = knownPoints.get(key);
        if (point == null) {
          point = new OpcuaAssetAttributes();
          point.setId(UUID.randomUUID().toString());
          point.setOpcua_configuration(c);
          point.setNode_key(key);
          point.setDisplay_name(text(p, "displayName"));
          knownPoints.put(key, point);
          newPoints++;
        }
        point.setOpcua_asset(asset);
        point.setNode_id(nodeId);
        point.setNamespace_uri(Objects.requireNonNullElse(text(p, "namespaceUri"), ""));
        point.setBrowse_path(text(p, "browsePath"));
        point.setName(text(p, "name"));
        point.setData_type(text(p, "dataType"));
        point.setUnit(text(p, "unit"));
        point.setNode_info(toJson(p.path("nodeInfo")));
        attributes.save(point);
      }
    }
    attributes.flush();
    Result pushed = push(c);
    String message = "Onboarded " + knownAssets.size() + " assets (" + newAssets + " new) and " + knownPoints.size()
        + " points (" + newPoints + " new). " + pushed.message();
    log.info("Configuration {}: {}", c.getName(), message);
    return new Result(c.getId(), message, pushed.client());
  }

  /** Switches a point on or off; the client is told at once. */
  @Transactional
  public Result setPointActive(String attributeId, boolean active) {
    OpcuaAssetAttributes point = attributes.findById(attributeId)
        .orElseThrow(() -> new NoSuchElementException("No point " + attributeId));
    point.setIs_active(active);
    attributes.saveAndFlush(point);
    return push(point.getOpcua_configuration());
  }

  /** Switches an asset (all its points) on or off; the client is told at once. */
  @Transactional
  public Result setAssetActive(String assetId, boolean active) {
    OpcuaAsset asset = assets.findById(assetId).orElseThrow(() -> new NoSuchElementException("No asset " + assetId));
    asset.setIs_active(active);
    assets.saveAndFlush(asset);
    return push(asset.getOpcua_configuration());
  }

  /** Tells the client to disconnect (best effort), then deletes the configuration with its rows. */
  @Transactional
  public void delete(String configurationId) {
    OpcuaConfiguration c = find(configurationId);
    try {
      client.disconnect(c.getId());
    } catch (RestClientException e) {
      log.warn("Client not told to disconnect: {}", e.getMessage());
    }
    attributes.deleteByConfiguration(c.getId());
    assets.deleteByConfiguration(c.getId());
    configurations.delete(c);
    if (c.getId().equals(current)) {
      current = null;
    }
  }

  /**
   * Health, edge asks and client answers: writes is_connected. A client that reports no
   * configuration (it restarted) or another one gets the current configuration and points again.
   * An unreachable client turns every lamp off.
   */
  @Scheduled(fixedDelayString = "${vdms.health-interval-ms}", initialDelay = 5000)
  @Transactional
  public void healthLoop() {
    List<OpcuaConfiguration> all = configurations.findByVdms(vdmsId);
    if (all.isEmpty()) {
      return;
    }
    String linked = null;
    boolean connected = false;
    try {
      JsonNode status = client.status();
      linked = text(status, "configurationId");
      connected = status.path("connected").asBoolean(false);
    } catch (RestClientException e) {
      log.debug("Client unreachable: {}", e.getMessage());
    }
    for (OpcuaConfiguration c : all) {
      boolean up = c.getId().equals(linked) && connected;
      if (!Objects.equals(c.getIs_connected(), up)) {
        c.setIs_connected(up);
        configurations.save(c);
      }
    }
    String wanted = current;
    String served = linked;
    if (wanted != null && !wanted.equals(served)) {
      configurations.findById(wanted).ifPresent(c -> {
        log.info("Client serves {} instead of {}: pushing again", served, c.getName());
        push(c);
      });
    }
  }

  private OpcuaConfiguration find(String configurationId) {
    return configurations.findById(configurationId)
        .orElseThrow(() -> new NoSuchElementException("No configuration " + configurationId));
  }

  private String toJson(JsonNode node) {
    if (node == null || node.isMissingNode() || node.isNull()) {
      return null;
    }
    try {
      return json.writeValueAsString(node);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  static String text(JsonNode node, String field) {
    JsonNode v = node.path(field);
    return v.isMissingNode() || v.isNull() ? null : v.asText();
  }

  private static String required(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
    return value;
  }

  private static String orDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value.trim();
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
