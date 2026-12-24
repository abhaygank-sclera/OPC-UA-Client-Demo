package io.sclera.mockvdms.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.sclera.mockvdms.models.OpcuaAsset;
import io.sclera.mockvdms.models.OpcuaAssetAttributes;
import io.sclera.mockvdms.models.OpcuaConfiguration;
import io.sclera.mockvdms.models.OpcuaFolderOverride;
import io.sclera.mockvdms.models.Vdms;
import io.sclera.mockvdms.repositories.OpcuaAssetAttributesRepository;
import io.sclera.mockvdms.repositories.OpcuaAssetRepository;
import io.sclera.mockvdms.repositories.OpcuaConfigurationRepository;
import io.sclera.mockvdms.repositories.OpcuaFolderOverrideRepository;
import io.sclera.mockvdms.repositories.VdmsRepository;
import io.sclera.mockvdms.service.OpcuaClientGateway.ClientConnect;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;

/**
 * The OPC UA integration of the mock VDMS. A configuration is one device of an OPC UA server, with all
 * its parts, plus the credentials: its row in {@code opcua_configuration}, the device and each part as
 * an {@code opcua_asset} (a part linked to the part it is in by {@code parent_asset_id}), and their
 * variables as {@code opcua_asset_attributes} of their own part, active once onboarded. A configuration
 * made before devices were listed has one folder as its only asset, and keeps working. The client holds one connection, so the
 * configurations on the server it is connected to are all served at once; a configuration on
 * another server is Offline until the client is back there. The health loop pushes every
 * configuration on the client's server that the client does not serve (after a client restart).
 */
@Service
public class OpcuaService {

  private static final Logger log = LoggerFactory.getLogger(OpcuaService.class);
  private static final String POLICY_URI = "http://opcfoundation.org/UA/SecurityPolicy#";
  /** CurrentWrite in AccessLevel and UserAccessLevel. */
  private static final int CURRENT_WRITE = 2;

  /**
   * Body of {@code POST /api/opcua/configurations} and {@code PUT .../{id}}.
   *
   * @param password may be blank: the client keeps the password of its session (and an edit keeps
   *     the stored one)
   * @param node_id the device chosen in step 2 (or a folder of values outside devices)
   * @param folder_node_id the same, as pages sent it before devices were listed
   */
  public record ConfigurationRequest(
      String name, String endpoint_url, String security_policy_uri, String message_security_mode,
      String user_token_type, String username, String password, String node_id, String folder_node_id) {

    /** {@code node_id}, else {@code folder_node_id}. */
    String chosen() {
      return node_id != null && !node_id.isBlank() ? node_id : folder_node_id;
    }
  }

  /**
   * Body of {@code POST /api/opcua/client/connect}: step 1's server and credentials.
   *
   * @param configuration_id set by Edit: a blank password then means the configuration's stored one,
   *     for its own server and user
   */
  public record ClientSettings(
      String endpoint_url, String security_policy_uri, String message_security_mode, String user_token_type,
      String username, String password, String configuration_id) {}

  /** What a push or a change did, for the page. */
  public record Result(String configuration_id, String message, JsonNode client) {}

  /**
   * What the client reported at the last health check.
   *
   * @param served the configurations it serves
   * @param checked_at epoch ms of the check
   */
  public record ClientView(
      String endpoint_url, String state, boolean connected, boolean reachable, List<String> served, long checked_at) {}

  /**
   * The client's own connection, for step 1 of "Add configuration".
   *
   * @param security_policy the policy's short name, e.g. Basic256Sha256
   * @param user_token_type Anonymous or UserName
   */
  public record ClientConnection(
      boolean reachable, String state, boolean connected, String endpoint_url, String security_policy_uri,
      String security_policy, String message_security_mode, String user_token_type, String username,
      String error) {}

  /**
   * The device of a configuration: its asset without a parent. A configuration made before devices
   * were listed has a folder there, its only asset.
   *
   * @param device what the client said about the device: the asset itself, or for a folder the device
   *     above it; null when there is none (or it is not known yet)
   * @param parts how many assets the configuration has, the device included
   */
  public record RootView(
      String asset_id, String node_id, String browse_path, String name, String display_name, DeviceView device,
      int parts) {}

  /**
   * The device an asset describes, as the client said: the asset itself, or for a folder the device
   * above it. A field the server does not provide is null.
   *
   * @param part_of the name of the larger device it is a part of
   */
  public record DeviceView(
      String name, String type, String path, String part_of, String manufacturer, String model, String serial_number,
      String hardware_revision, String software_revision, String asset_id) {}

  /**
   * One configuration for the list.
   *
   * @param status Online (served and connected), Connecting, or Offline
   * @param status_reason why it is not Online, for the page
   * @param other_server the client is on another server than this configuration's
   * @param variables_total the device's variables VDMS knows
   * @param variables_active the onboarded ones
   */
  public record ConfigurationView(
      String id, String name, String endpoint_url, String security_policy_uri, String message_security_mode,
      String user_token_type, String username, boolean has_password, Boolean is_connected, String status,
      String status_reason, boolean other_server, RootView root, long variables_total, long variables_active) {}

  /** A configuration that uses a device. */
  public record Used(String id, String name) {}

  /**
   * One device of the client's server with all its parts, or one folder of values outside devices, for
   * step 2.
   *
   * @param device true for a device, false for a folder of values that belong to no device
   * @param detected_by the client's device rule that found it
   * @param parts how many parts it has, itself included
   * @param names the first few names of its parts, or of its variables when it has no other part
   * @param category DEVICE, SYSTEM, METADATA or UNKNOWN: the user's word when {@code overridden}, else the
   *     client's. It only groups the list; everything can be chosen
   * @param auto_category what the client's rules say
   * @param rule the rule behind {@code auto_category}
   * @param reason what that rule found
   * @param evidence what else the client knows about it
   * @param configured_by the configurations using it
   */
  public record DeviceOption(
      String node_id, String path, String display_name, String type_definition, boolean device, String detected_by,
      int parts, int variables, List<String> names, String category, String auto_category, boolean overridden,
      String rule, String reason, List<String> evidence, List<Used> configured_by) {}

  /**
   * Body of {@code PUT /api/opcua/devices/category}.
   *
   * @param category DEVICE or SYSTEM; null goes back to the client's own result
   */
  public record DeviceCategory(String endpoint_url, String node_id, String category) {}

  /**
   * Answer of {@code GET /api/opcua/devices}.
   *
   * @param discovering the client is still browsing the server or reading its types: the devices may still change
   */
  public record DeviceOptions(String endpoint_url, boolean discovering, List<DeviceOption> devices) {}

  /**
   * One variable of a configuration's device, for "Onboard variables".
   *
   * @param asset_id the part it belongs to
   * @param part the part's name, as in its browse path (e.g. {@code LIX001})
   * @param part_path the part's browse path
   * @param access {@code Read} or {@code Read / Write} (UserAccessLevel, else AccessLevel)
   * @param state_labels what the values mean, by the value as text, e.g. {@code {"true": "Running"}}; or null
   * @param definition how the server says the value is produced, or null
   * @param nameplate whether it only describes the device, e.g. Manufacturer; those are listed last
   * @param value the current value: read live when {@code live}, else the last one stored
   */
  public record VariableRow(
      String id, String asset_id, String part, String part_path, String node_id, String name, String display_name,
      String browse_path, String data_type, String unit, Double eu_low, Double eu_high, String access, boolean writable,
      String description, JsonNode state_labels, String definition, boolean nameplate, boolean is_active, Object value,
      String status_code, Object source_timestamp) {}

  /**
   * Answer of {@code GET /api/opcua/configurations/{id}/variables}.
   *
   * @param live whether the values were read from the server just now
   * @param error why they were not, or null
   */
  public record Variables(String configuration_id, RootView root, boolean live, String error, List<VariableRow> variables) {}

  private final VdmsRepository vdmsRepository;
  private final OpcuaConfigurationRepository configurations;
  private final OpcuaAssetRepository assets;
  private final OpcuaAssetAttributesRepository attributes;
  private final OpcuaFolderOverrideRepository overrides;
  private final OpcuaClientGateway client;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final String vdmsId;

  private volatile ClientView lastClient;

  public OpcuaService(
      VdmsRepository vdmsRepository, OpcuaConfigurationRepository configurations, OpcuaAssetRepository assets,
      OpcuaAssetAttributesRepository attributes, OpcuaFolderOverrideRepository overrides, OpcuaClientGateway client,
      JdbcTemplate jdbc, ObjectMapper json,
      @Value("${vdms.id}") String vdmsId) {
    this.vdmsRepository = vdmsRepository;
    this.configurations = configurations;
    this.assets = assets;
    this.attributes = attributes;
    this.overrides = overrides;
    this.client = client;
    this.jdbc = jdbc;
    this.json = json;
    this.vdmsId = vdmsId;
  }

  /** Creates the one vdms row. */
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
    log.info("Readings are expected at {} (vdms.public-url)", client.dataUrl());
  }

  /** What the client reported at the last health check; null before the first one. */
  public ClientView lastClient() {
    return lastClient;
  }

  // region list and client

  /** The configurations with their device, counts and status. */
  @Transactional(readOnly = true)
  public List<ConfigurationView> list() {
    Map<String, long[]> counts = new HashMap<>();
    jdbc.query("SELECT opcua_configuration_id, COUNT(*) AS total, COALESCE(SUM(is_active), 0) AS active "
            + "FROM opcua_asset_attributes GROUP BY opcua_configuration_id",
        rs -> {
          counts.put(rs.getString(1), new long[] {rs.getLong(2), rs.getLong(3)});
        });
    List<ConfigurationView> list = new ArrayList<>();
    for (OpcuaConfiguration c : configurations.findByVdms(vdmsId)) {
      list.add(view(c, counts.getOrDefault(c.getId(), new long[2])));
    }
    return list;
  }

  private ConfigurationView view(OpcuaConfiguration c, long[] counts) {
    ClientView seen = lastClient;
    boolean otherServer = seen != null && seen.reachable() && seen.endpoint_url() != null
        && !sameServer(seen.endpoint_url(), c.getEndpoint_url());
    String status;
    String reason;
    if (Boolean.TRUE.equals(c.getIs_connected())) {
      status = "Online";
      reason = null;
    } else if (seen == null) {
      status = "Connecting";
      reason = "Waiting for the first check of the OPC UA client";
    } else if (!seen.reachable()) {
      status = "Offline";
      reason = "The OPC UA client does not answer";
    } else if (otherServer) {
      status = "Offline";
      reason = "The OPC UA client is connected to " + seen.endpoint_url();
    } else if (!seen.connected()) {
      status = "Connecting";
      reason = "The OPC UA client is " + (seen.state() == null ? "not connected" : seen.state().toLowerCase(Locale.ROOT));
    } else {
      status = "Connecting";
      reason = "Being pushed to the OPC UA client";
    }
    return new ConfigurationView(c.getId(), c.getName(), c.getEndpoint_url(), c.getSecurity_policy_uri(),
        c.getMessage_security_mode(), c.getUser_token_type(), c.getUsername(), c.getPassword() != null,
        c.getIs_connected(), status, reason, otherServer, rootOf(c), counts[0], counts[1]);
  }

  /** The client's own connection, to fill in step 1. */
  public ClientConnection clientConnection() {
    try {
      JsonNode c = client.connection();
      String policy = text(c, "securityPolicy");
      String identity = text(c, "identityType");
      String state = text(c, "state");
      String endpoint = text(c, "configuredEndpointUrl") != null ? text(c, "configuredEndpointUrl") : text(c, "endpointUrl");
      return new ClientConnection(true, state, "CONNECTED".equals(state), endpoint,
          policy == null ? null : POLICY_URI + policy, policy, text(c, "securityMode"),
          "USERNAME".equalsIgnoreCase(identity) ? "UserName" : "Anonymous", text(c, "username"), text(c, "lastError"));
    } catch (RestClientException e) {
      return new ClientConnection(false, null, false, null, null, null, null, null, null, e.getMessage());
    }
  }

  /**
   * Step 1, "Connect & find assets": when the server or the settings differ from the client's session
   * (another server, other security, or another user), the client connects with them, as its own
   * Connect dialog does. The client has one connection: on another server, the configurations of the
   * old one are Offline until it is back there.
   *
   * @return whether the client was asked to reconnect, and whether to another server
   */
  public Map<String, Object> connectClient(ClientSettings s) {
    ClientConnection now = clientConnection();
    if (!now.reachable()) {
      throw new IllegalStateException("The OPC UA client does not answer: " + now.error());
    }
    String endpoint = required(blankToNull(s.endpoint_url()), "endpoint_url").trim();
    if (!endpoint.regionMatches(true, 0, "opc.tcp://", 0, "opc.tcp://".length())) {
      throw new IllegalArgumentException("Enter an endpoint URL of the form opc.tcp://host:port/path");
    }
    boolean otherServer = !sameServer(endpoint, now.endpoint_url());
    String policy = orDefault(s.security_policy_uri(), POLICY_URI + "None");
    String mode = orDefault(s.message_security_mode(), "None");
    String token = orDefault(s.user_token_type(), "Anonymous");
    boolean userName = "UserName".equalsIgnoreCase(token);
    String username = userName ? blankToNull(s.username()) : null;
    if (userName && username == null) {
      throw new IllegalArgumentException("Enter the user name");
    }
    boolean same = !otherServer && policy.equals(now.security_policy_uri())
        && mode.equalsIgnoreCase(now.message_security_mode()) && token.equalsIgnoreCase(now.user_token_type())
        && Objects.equals(username, now.username());
    Map<String, Object> answer = new LinkedHashMap<>();
    if (same && blankToNull(s.password()) == null) {
      answer.put("reconnecting", false);
      answer.put("server_changed", false);
      answer.put("message", "The client is already connected with these settings");
      return answer;
    }
    String password = userName ? blankToNull(s.password()) : null;
    if (userName && password == null) {
      password = storedPassword(s.configuration_id(), endpoint, username);
    }
    if (userName && password == null) {
      throw new IllegalArgumentException(otherServer
          ? "Enter the password for " + username + " on " + endpoint
          : "Enter the password: the client is signed in as "
              + (now.username() == null ? "anonymous" : now.username()) + ", not " + username);
    }
    client.reconnect(new ClientConnect(endpoint, policy, mode, userName ? "username" : "anonymous", username, password));
    log.info("Asked the client to {} {} ({} / {}, {})", otherServer ? "switch from " + now.endpoint_url() + " to" : "reconnect to",
        endpoint, policy.substring(policy.indexOf('#') + 1), mode, userName ? "user " + username : "anonymous");
    answer.put("reconnecting", true);
    answer.put("server_changed", otherServer);
    answer.put("message", otherServer ? "The client is connecting to " + endpoint : "The client is reconnecting with these settings");
    return answer;
  }

  /** The password stored with a configuration, if it is for this server and user. */
  private String storedPassword(String configurationId, String endpoint, String username) {
    if (configurationId == null) {
      return null;
    }
    return configurations.findById(configurationId)
        .filter(c -> sameServer(c.getEndpoint_url(), endpoint) && Objects.equals(c.getUsername(), username))
        .map(OpcuaConfiguration::getPassword)
        .orElse(null);
  }

  /**
   * Step 2: the devices of the client's server with their parts, and the folders of values outside
   * devices, each with the configurations already using it.
   */
  @Transactional(readOnly = true)
  public DeviceOptions devices() {
    JsonNode answer = client.devices();
    String endpoint = text(answer, "endpointUrl");
    // The configurations of this server only: the same NodeId on another server is another node.
    Map<String, List<Used>> usedBy = new HashMap<>();
    jdbc.query("SELECT a.node_id, c.id, c.name, c.endpoint_url FROM opcua_asset a "
            + "JOIN opcua_configuration c ON c.id = a.opcua_configuration_id WHERE a.parent_asset_id IS NULL",
        rs -> {
          if (sameServer(rs.getString(4), endpoint)) {
            usedBy.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new Used(rs.getString(2), rs.getString(3)));
          }
        });
    Map<String, String> chosen = overrides.findAll().stream()
        .collect(Collectors.toMap(OpcuaFolderOverride::getId, OpcuaFolderOverride::getCategory));
    List<DeviceOption> devices = new ArrayList<>();
    for (JsonNode d : answer.path("devices")) {
      String nodeId = text(d, "nodeId");
      String auto = orDefault(text(d, "category"), "UNKNOWN");
      String override = chosen.get(overrideId(endpoint, nodeId));
      devices.add(new DeviceOption(nodeId, text(d, "path"), text(d, "displayName"), text(d, "typeDefinition"),
          d.path("device").asBoolean(false), text(d, "detectedBy"), d.path("parts").asInt(1), d.path("variables").asInt(),
          texts(d.path("names")), override != null ? override : auto, auto, override != null, text(d, "rule"),
          text(d, "reason"), texts(d.path("evidence")), usedBy.getOrDefault(nodeId, List.of())));
    }
    return new DeviceOptions(endpoint, answer.path("discoveredAt").isNull() || partsNotFinal(answer), devices);
  }

  /**
   * "Show as device", "Hide" and "Reset" in step 2: the user's category for one device (or folder) of a
   * server, kept until it is reset. It changes the list only, never what is onboarded.
   */
  @Transactional
  public void setDeviceCategory(DeviceCategory r) {
    String endpoint = required(r.endpoint_url(), "endpoint_url").trim();
    String nodeId = required(r.node_id(), "node_id");
    String id = overrideId(endpoint, nodeId);
    String category = blankToNull(r.category());
    if (category == null) {
      overrides.findById(id).ifPresent(overrides::delete);
      log.info("Device or folder {} on {}: category back to automatic", nodeId, endpoint);
      return;
    }
    if (!"DEVICE".equals(category) && !"SYSTEM".equals(category)) {
      throw new IllegalArgumentException("category must be DEVICE, SYSTEM or null");
    }
    OpcuaFolderOverride override = new OpcuaFolderOverride();
    override.setId(id);
    override.setVdms_id(vdmsId);
    override.setEndpoint_url(endpoint);
    override.setNode_id(nodeId);
    override.setCategory(category);
    override.setTimestamp(NodeKeys.now());
    overrides.save(override);
    log.info("Device or folder {} on {}: category set to {}", nodeId, endpoint, category);
  }

  private String overrideId(String endpointUrl, String nodeId) {
    return NodeKeys.of(vdmsId + "\n" + serverKey(endpointUrl) + "\n" + nodeId);
  }

  /** The asset is onboarded already, by another configuration of the same server. */
  public static class AlreadyOnboardedException extends RuntimeException {
    AlreadyOnboardedException(String message) {
      super(message);
    }
  }

  /**
   * An asset belongs to one configuration per server: refuses a device when it, or any of its parts, is
   * an asset of another configuration of that server (the same device, a part of one, or one holding a
   * configuration's folder).
   *
   * @param except the configuration being edited, or null
   */
  private void requireNotOnboarded(String endpoint, JsonNode device, String except) {
    Map<String, String> pathByKey = new LinkedHashMap<>();
    for (JsonNode part : device.path("parts")) {
      String nodeId = text(part.path("asset"), "nodeId");
      if (nodeId != null) {
        pathByKey.put(NodeKeys.of(nodeId), orDefault(text(part.path("asset"), "browsePath"), nodeId));
      }
    }
    if (pathByKey.isEmpty()) {
      return;
    }
    String marks = String.join(",", Collections.nCopies(pathByKey.size(), "?"));
    String deviceKey = pathByKey.keySet().iterator().next(); // the first part is the device itself
    Map<String, List<String>> byConfiguration = new LinkedHashMap<>(); // configuration name -> its assets in common
    List<String> sameDevice = new ArrayList<>();
    jdbc.query("SELECT a.node_key, c.id, c.name, c.endpoint_url FROM opcua_asset a "
            + "JOIN opcua_configuration c ON c.id = a.opcua_configuration_id WHERE a.node_key IN (" + marks + ")",
        rs -> {
          if (!rs.getString(2).equals(except) && sameServer(rs.getString(4), endpoint)) {
            byConfiguration.computeIfAbsent(rs.getString(3), k -> new ArrayList<>()).add(pathByKey.get(rs.getString(1)));
            if (rs.getString(1).equals(deviceKey)) {
              sameDevice.add(rs.getString(3));
            }
          }
        },
        pathByKey.keySet().toArray());
    if (byConfiguration.isEmpty()) {
      return;
    }
    String asset = pathByKey.get(deviceKey);
    if (!sameDevice.isEmpty()) {
      throw new AlreadyOnboardedException(asset + " is already onboarded, as configuration “" + sameDevice.get(0)
          + "”. Open it to onboard more of its variables.");
    }
    throw new AlreadyOnboardedException(asset + " overlaps assets already onboarded: " + byConfiguration.entrySet().stream()
        .map(e -> e.getValue().get(0) + (e.getValue().size() > 1 ? " and " + (e.getValue().size() - 1) + " more" : "")
            + " in “" + e.getKey() + "”")
        .collect(Collectors.joining("; ")) + ". An asset belongs to one configuration.");
  }

  // endregion

  // region configurations

  /**
   * Step 2, "Save configuration": the configuration on the client's server, its device and every part of
   * it (one asset each), and their variables (inactive until onboarded). Then it is pushed, so the client
   * serves it.
   */
  @Transactional
  public ConfigurationView create(ConfigurationRequest r) {
    String name = required(r.name(), "name").trim();
    String nodeId = required(r.chosen(), "node_id");
    JsonNode device = deviceOnClientServer(r.endpoint_url(), nodeId);
    requireNotOnboarded(orDefault(text(device, "endpointUrl"), r.endpoint_url()), device, null);
    OpcuaConfiguration c = new OpcuaConfiguration();
    c.setId(UUID.randomUUID().toString());
    c.setVdms(vdmsRepository.getReferenceById(vdmsId));
    c.setName(name);
    apply(c, r, device);
    c.setConnection_options("{\"endpointSubstitution\": true}");
    c = configurations.save(c);
    int points = writeDevice(c, device.path("parts"));
    attributes.flush();
    Result pushed = push(c);
    log.info("Configuration {} created: {} with {} parts and {} variables. {}", name,
        text(device.path("parts").path(0).path("asset"), "browsePath"), device.path("parts").size(), points,
        pushed.message());
    return view(c, new long[] {points, 0});
  }

  /**
   * Edit: name, server, credentials and device. A new device (or a device of another server) replaces
   * the old one's rows, so the variables onboarded from the old device are gone. A blank password keeps
   * the stored one, on the same server.
   */
  @Transactional
  public ConfigurationView update(String id, ConfigurationRequest r) {
    OpcuaConfiguration c = find(id);
    c.setName(required(r.name(), "name").trim());
    RootView current = rootOf(c);
    String nodeId = blankToNull(r.chosen());
    // Another server: its nodes are other nodes, even where a NodeId is spelled the same.
    boolean otherServer = blankToNull(r.endpoint_url()) != null && !sameServer(r.endpoint_url(), c.getEndpoint_url());
    if (otherServer && nodeId == null) {
      throw new IllegalArgumentException("Choose an asset of " + r.endpoint_url().trim());
    }
    boolean newDevice = nodeId != null && (otherServer || current == null || !nodeId.equals(current.node_id()));
    JsonNode device = newDevice ? deviceOnClientServer(r.endpoint_url(), nodeId) : null;
    if (device != null) {
      requireNotOnboarded(orDefault(text(device, "endpointUrl"), r.endpoint_url()), device, c.getId());
    }
    String keptPassword = c.getPassword();
    apply(c, r, device);
    if (!otherServer && blankToNull(r.password()) == null && "UserName".equalsIgnoreCase(c.getUser_token_type())
        && Objects.equals(c.getUsername(), blankToNull(r.username()))) {
      c.setPassword(keptPassword);
    }
    configurations.save(c);
    if (newDevice) {
      attributes.deleteByConfiguration(c.getId());
      assets.deleteByConfiguration(c.getId());
      attributes.flush();
      writeDevice(c, device.path("parts"));
      attributes.flush();
    }
    Result pushed = push(c);
    log.info("Configuration {} saved{}. {}", c.getName(), newDevice ? " with a new device" : "", pushed.message());
    return list().stream().filter(v -> v.id().equals(c.getId())).findFirst().orElseThrow();
  }

  /** Fills the row from the request; the endpoint is the device's server (the client's). */
  private void apply(OpcuaConfiguration c, ConfigurationRequest r, JsonNode device) {
    String endpoint = device != null && text(device, "endpointUrl") != null ? text(device, "endpointUrl")
        : orDefault(r.endpoint_url(), c.getEndpoint_url());
    c.setEndpoint_url(required(endpoint, "endpoint_url"));
    c.setSecurity_policy_uri(orDefault(r.security_policy_uri(), POLICY_URI + "None"));
    c.setMessage_security_mode(orDefault(r.message_security_mode(), "None"));
    String token = orDefault(r.user_token_type(), "Anonymous");
    boolean userName = "UserName".equalsIgnoreCase(token);
    c.setUser_token_type(userName ? "UserName" : "Anonymous");
    c.setUsername(userName ? required(blankToNull(r.username()), "username") : null);
    c.setPassword(userName ? blankToNull(r.password()) : null);
  }

  /**
   * Whether the client is still reading the server's types. Until it has them it takes a pipe or a drum that is
   * only a folder for a part of its own, so its parts must not be stored.
   */
  private static boolean partsNotFinal(JsonNode answer) {
    return answer.path("typesPending").asBoolean(false);
  }

  /** The device with its parts from the client, which must be on the configuration's server. */
  private JsonNode deviceOnClientServer(String endpointUrl, String nodeId) {
    JsonNode device = client.device(nodeId);
    String on = text(device, "endpointUrl");
    if (endpointUrl != null && !endpointUrl.isBlank() && on != null && !sameServer(on, endpointUrl)) {
      throw new IllegalArgumentException("The OPC UA client is on " + on + ", not " + endpointUrl);
    }
    if (partsNotFinal(device)) {
      throw new IllegalStateException("The OPC UA client is still reading the server's types, so the parts of this asset "
          + "are not final yet. Nothing was saved: try again in a moment (a slow server takes a few minutes).");
    }
    return device;
  }

  /** Re-sends the configuration and its onboarded variables to the client. */
  public Result push(String configurationId) {
    return push(find(configurationId));
  }

  /** Tells the client to stop serving it (best effort), then deletes the configuration with its rows. */
  @Transactional
  public void delete(String configurationId) {
    OpcuaConfiguration c = find(configurationId);
    try {
      client.disconnect(c.getId());
    } catch (RestClientException e) {
      log.warn("Client not told to stop serving {}: {}", c.getName(), e.getMessage());
    }
    attributes.deleteByConfiguration(c.getId());
    assets.deleteByConfiguration(c.getId());
    configurations.delete(c);
    log.info("Configuration {} deleted", c.getName());
  }

  // endregion

  // region variables

  /**
   * The device's variables for "Onboard variables", with current values read through the client: the
   * device's own first, then each part's by its path, nameplates last within each. Variables and parts
   * the server added since are added (inactive). When the client cannot read them (it is on another
   * server, or does not answer), the stored rows and last values are returned.
   */
  @Transactional
  public Variables variables(String configurationId) {
    OpcuaConfiguration c = find(configurationId);
    RootView root = rootOf(c);
    if (root == null) {
      throw new NoSuchElementException("Configuration " + c.getName() + " has no device");
    }
    JsonNode values = null;
    String error = null;
    try {
      JsonNode live = client.device(root.node_id());
      String on = text(live, "endpointUrl");
      if (on != null && !sameServer(on, c.getEndpoint_url())) {
        error = "The OPC UA client is on " + on + ": showing the last values stored";
      } else {
        if (!partsNotFinal(live)) {
          writeDevice(c, live.path("parts"));
          attributes.flush();
        }
        values = live.path("values");
      }
    } catch (RestClientException e) {
      error = "The OPC UA client could not read the device (" + e.getMessage() + "): showing the last values stored";
    }
    List<VariableRow> rows = new ArrayList<>();
    Map<String, Integer> partOrder = new HashMap<>();
    for (Map<String, Object> row : jdbc.queryForList("SELECT p.id, p.opcua_asset_id, a.name AS part, "
        + "a.browse_path AS part_path, p.node_id, p.name, p.display_name, p.browse_path, p.data_type, "
        + "p.unit, p.is_active, p.value, p.status_code, p.source_timestamp, "
        + "JSON_VALUE(p.node_info, '$.description') AS description, "
        + "JSON_EXTRACT(p.node_info, '$.stateLabels') AS state_labels, "
        + "JSON_VALUE(p.node_info, '$.definition') AS definition, "
        + "JSON_VALUE(p.node_info, '$.nameplate') AS nameplate, "
        + "JSON_VALUE(p.node_info, '$.euRange.low' RETURNING DOUBLE) AS eu_low, "
        + "JSON_VALUE(p.node_info, '$.euRange.high' RETURNING DOUBLE) AS eu_high, "
        + "COALESCE(JSON_VALUE(p.node_info, '$.userAccessLevel' RETURNING SIGNED), "
        + "JSON_VALUE(p.node_info, '$.accessLevel' RETURNING SIGNED)) AS access_level "
        + "FROM opcua_asset_attributes p JOIN opcua_asset a ON a.id = p.opcua_asset_id "
        + "WHERE p.opcua_configuration_id = ? "
        + "ORDER BY a.parent_asset_id IS NOT NULL, a.browse_path, a.id, p.browse_path", c.getId())) {
      String nodeId = (String) row.get("node_id");
      JsonNode v = values == null ? null : values.get(nodeId);
      Object value = v == null ? row.get("value") : valueOf(v.path("value"));
      String status = v == null ? (String) row.get("status_code") : text(v.path("statusCode"), "name");
      Object sourceTimestamp = v == null ? row.get("source_timestamp")
          : NodeKeys.epochMillis(text(v, "sourceTimestamp"));
      boolean writable = row.get("access_level") instanceof Number n && (n.intValue() & CURRENT_WRITE) != 0;
      String assetId = (String) row.get("opcua_asset_id");
      partOrder.putIfAbsent(assetId, partOrder.size());
      rows.add(new VariableRow((String) row.get("id"), assetId, (String) row.get("part"), (String) row.get("part_path"),
          nodeId, (String) row.get("name"), (String) row.get("display_name"), (String) row.get("browse_path"),
          (String) row.get("data_type"), (String) row.get("unit"), number(row.get("eu_low")), number(row.get("eu_high")),
          writable ? "Read / Write" : "Read", writable, (String) row.get("description"),
          parse((String) row.get("state_labels")), (String) row.get("definition"), "true".equals(row.get("nameplate")),
          Boolean.TRUE.equals(row.get("is_active")) || Integer.valueOf(1).equals(row.get("is_active")),
          value, status, sourceTimestamp));
    }
    // stable: by browse path within each part and half
    rows.sort(Comparator.comparing((VariableRow r) -> partOrder.get(r.asset_id())).thenComparing(VariableRow::nameplate));
    return new Variables(c.getId(), rootOf(c), values != null, error, rows);
  }

  /** "Onboard variables": makes these variables of the configuration active and pushes them. */
  @Transactional
  public Result onboard(String configurationId, List<String> attributeIds) {
    OpcuaConfiguration c = find(configurationId);
    Set<String> ids = new LinkedHashSet<>(attributeIds == null ? List.of() : attributeIds);
    if (ids.isEmpty()) {
      throw new IllegalArgumentException("Choose at least one variable");
    }
    int count = 0;
    for (OpcuaAssetAttributes p : attributes.findAllById(ids)) {
      if (!c.getId().equals(p.getOpcua_configuration().getId())) {
        throw new IllegalArgumentException("Variable " + p.getId() + " belongs to another configuration");
      }
      if (!Boolean.TRUE.equals(p.getIs_active())) {
        p.setIs_active(true);
        attributes.save(p);
        count++;
      }
    }
    attributes.flush();
    Result pushed = push(c);
    String message = count + " variable" + (count == 1 ? "" : "s") + " onboarded. " + pushed.message();
    log.info("Configuration {}: {}", c.getName(), message);
    return new Result(c.getId(), message, pushed.client());
  }

  /** Switches one variable on or off ("Remove from onboarding"); the client is told at once. */
  @Transactional
  public Result setPointActive(String attributeId, boolean active) {
    OpcuaAssetAttributes point = attributes.findById(attributeId)
        .orElseThrow(() -> new NoSuchElementException("No variable " + attributeId));
    point.setIs_active(active);
    attributes.saveAndFlush(point);
    return push(point.getOpcua_configuration());
  }

  /** "Write new value" of an onboarded variable, through the client; answers the server's StatusCode. */
  @Transactional(readOnly = true)
  public JsonNode write(String attributeId, String value) {
    OpcuaAssetAttributes point = attributes.findById(attributeId)
        .orElseThrow(() -> new NoSuchElementException("No variable " + attributeId));
    if (!Boolean.TRUE.equals(point.getIs_active())) {
      throw new IllegalArgumentException("Onboard " + point.getName() + " before writing it");
    }
    if (value == null) {
      throw new IllegalArgumentException("value is required");
    }
    JsonNode answer = client.write(point.getOpcua_configuration().getId(), point.getNode_id(), value);
    log.info("Configuration {}: wrote {} = {}: {}", point.getOpcua_configuration().getName(), point.getBrowse_path(),
        value, text(answer.path("statusCode"), "name"));
    return answer;
  }

  // endregion

  // region rows

  /**
   * Writes the device and each of its parts as an asset of the configuration (active), each linked to
   * the part it is in, and their variables as points of their own part: new ones inactive, known ones
   * (by node_key) get the server's current names, part and node_info and keep what was set here
   * (display_name, is_active). Assets and points the client no longer lists are kept.
   *
   * @param parts the client's {@code VdmsDevices.Part} JSON: the device first, then its parts
   * @return how many variables the parts have
   */
  private int writeDevice(OpcuaConfiguration c, JsonNode parts) {
    Map<String, OpcuaAsset> knownAssets = assets.findByConfiguration(c.getId()).stream()
        .collect(Collectors.toMap(OpcuaAsset::getNode_key, Function.identity(), (x, y) -> x));
    // Every part's row id first, so each part can name its parent whatever order the parts come in.
    Map<String, String> idOf = new HashMap<>();
    for (JsonNode part : parts) {
      String nodeId = required(text(part.path("asset"), "nodeId"), "part nodeId");
      OpcuaAsset known = knownAssets.get(NodeKeys.of(nodeId));
      idOf.putIfAbsent(nodeId, known != null ? known.getId() : UUID.randomUUID().toString());
    }
    Map<String, OpcuaAssetAttributes> knownPoints = attributes.findByConfiguration(c.getId()).stream()
        .collect(Collectors.toMap(OpcuaAssetAttributes::getNode_key, Function.identity()));
    int count = 0;
    for (JsonNode part : parts) {
      JsonNode a = part.path("asset");
      String assetNodeId = text(a, "nodeId");
      String assetKey = NodeKeys.of(assetNodeId);
      OpcuaAsset asset = knownAssets.get(assetKey);
      if (asset == null) {
        asset = new OpcuaAsset();
        asset.setId(idOf.get(assetNodeId));
        asset.setOpcua_configuration(c);
        asset.setNode_key(assetKey);
        asset.setCategory("device".equals(text(a, "kind")) ? "device" : "generic");
      }
      String parentNodeId = text(part, "parentNodeId");
      String parentId = parentNodeId == null || parentNodeId.equals(assetNodeId) ? null : idOf.get(parentNodeId);
      asset.setParent_asset_id(parentId);
      asset.setIs_active(true);
      if (parentId == null) {
        asset.setUser_data_name(c.getName());
      }
      asset.setNode_id(assetNodeId);
      asset.setNamespace_uri(Objects.requireNonNullElse(text(a, "namespaceUri"), ""));
      asset.setBrowse_path(text(a, "browsePath"));
      asset.setName(text(a, "name"));
      asset.setNode_info(toJson(a.path("nodeInfo")));
      asset.setTimestamp(NodeKeys.now());
      // The ids are assigned here, so save() merges: a new row comes back as a managed copy, which
      // the points must reference.
      asset = assets.save(asset);
      knownAssets.put(assetKey, asset);

      for (JsonNode p : a.path("points")) {
        String nodeId = text(p, "nodeId");
        if (nodeId == null) {
          continue;
        }
        String key = NodeKeys.of(nodeId);
        OpcuaAssetAttributes point = knownPoints.get(key);
        if (point == null) {
          point = new OpcuaAssetAttributes();
          point.setId(UUID.randomUUID().toString());
          point.setOpcua_configuration(c);
          point.setNode_key(key);
          point.setDisplay_name(text(p, "displayName"));
          point.setIs_active(false);
        }
        point.setOpcua_asset(asset);
        point.setNode_id(nodeId);
        point.setNamespace_uri(Objects.requireNonNullElse(text(p, "namespaceUri"), ""));
        point.setBrowse_path(text(p, "browsePath"));
        point.setName(text(p, "name"));
        point.setData_type(text(p, "dataType"));
        point.setUnit(text(p, "unit"));
        point.setNode_info(toJson(p.path("nodeInfo")));
        knownPoints.put(key, attributes.save(point));
        count++;
      }
    }
    return count;
  }

  /**
   * The configuration's device: its asset without a parent (the only asset of a configuration made
   * before devices were listed); null when it has none.
   */
  private RootView rootOf(OpcuaConfiguration c) {
    List<OpcuaAsset> all = assets.findByConfiguration(c.getId());
    return all.stream().filter(a -> a.getParent_asset_id() == null)
        .min(Comparator.comparing((OpcuaAsset a) -> a.getBrowse_path().length()).thenComparing(OpcuaAsset::getBrowse_path))
        .map(a -> new RootView(a.getId(), a.getNode_id(), a.getBrowse_path(), a.getName(), displayName(a),
            deviceOf(parse(a.getNode_info())), all.size()))
        .orElse(null);
  }

  /** The device in an asset's {@code node_info}: its {@code device} and the nameplate in {@code deviceInfo}. */
  private static DeviceView deviceOf(JsonNode info) {
    JsonNode device = info == null ? null : info.get("device");
    if (device == null || device.isNull()) {
      return null;
    }
    JsonNode nameplate = info.path("deviceInfo");
    return new DeviceView(text(device, "name"), text(device, "type"), text(device, "path"), text(device, "partOf"),
        text(nameplate, "manufacturer"), text(nameplate, "model"), text(nameplate, "serialNumber"),
        text(nameplate, "hardwareRevision"), text(nameplate, "softwareRevision"), text(device, "assetId"));
  }

  private String displayName(OpcuaAsset a) {
    JsonNode info = parse(a.getNode_info());
    String name = info == null ? null : text(info, "displayName");
    return name != null ? name : a.getName();
  }

  // endregion

  // region push and health

  private Result push(OpcuaConfiguration c) {
    try {
      JsonNode status = client.connect(c);
      List<String> nodeIds = attributes.activeNodeIds(c.getId());
      JsonNode points = client.points(c.getId(), nodeIds);
      String message = "Pushed to the client, " + nodeIds.size() + " onboarded variable" + (nodeIds.size() == 1 ? "" : "s");
      log.info("Configuration {}: {}", c.getName(), message);
      return new Result(c.getId(), message, points != null ? points : status);
    } catch (RestClientException e) {
      log.warn("Configuration {} saved but not pushed: {}", c.getName(), e.getMessage());
      return new Result(c.getId(), "Saved; the client did not answer (" + e.getMessage()
          + "). The health loop pushes it when the client is back.", null);
    }
  }

  /**
   * Health, edge asks and client answers: writes is_connected (served, on its server, connected).
   * Every configuration on the client's server that the client does not serve is pushed: after a
   * client restart it serves none. A configuration on another server is left Offline.
   */
  @Scheduled(fixedDelayString = "${vdms.health-interval-ms:15000}", initialDelay = 5000)
  @Transactional
  public void healthLoop() {
    String endpoint = null;
    String state = null;
    boolean connected = false;
    boolean reachable = false;
    Set<String> served = new LinkedHashSet<>();
    try {
      JsonNode status = client.status();
      reachable = true;
      endpoint = text(status, "endpointUrl");
      state = text(status, "state");
      connected = status.path("connected").asBoolean(false);
      for (JsonNode l : status.path("configurations")) {
        String id = text(l, "configurationId");
        if (id != null) {
          served.add(id);
        }
      }
    } catch (RestClientException e) {
      log.debug("Client unreachable: {}", e.getMessage());
    }
    ClientView previous = lastClient;
    lastClient = new ClientView(endpoint, state, connected, reachable, List.copyOf(served), System.currentTimeMillis());
    if (previous != null && reachable && !Objects.equals(previous.endpoint_url(), endpoint) && endpoint != null) {
      log.info("The OPC UA client is now on {}", endpoint);
    }
    for (OpcuaConfiguration c : configurations.findByVdms(vdmsId)) {
      boolean onServer = endpoint != null && sameServer(endpoint, c.getEndpoint_url());
      boolean up = reachable && connected && onServer && served.contains(c.getId());
      if (!Objects.equals(c.getIs_connected(), up)) {
        c.setIs_connected(up);
        configurations.save(c);
      }
      if (reachable && onServer && !served.contains(c.getId())) {
        log.info("Client does not serve {}: pushing it", c.getName());
        push(c);
      }
      if (up) {
        addDevice(c);
      }
    }
  }

  /**
   * Asks the client for the device of assets stored without one: saved before VDMS kept it, or while
   * the client could not tell. Once every asset has it (null when there is none) this does nothing.
   * Only the assets' own rows are written, never the variables or their values.
   */
  private void addDevice(OpcuaConfiguration c) {
    List<OpcuaAsset> missing = assets.findByConfiguration(c.getId()).stream().filter(a -> {
      JsonNode known = parse(a.getNode_info());
      return known == null || !known.has("device");
    }).toList();
    RootView root = missing.isEmpty() ? null : rootOf(c);
    if (root == null) {
      return;
    }
    try {
      JsonNode live = client.device(root.node_id());
      String on = text(live, "endpointUrl");
      if (on == null || !sameServer(on, c.getEndpoint_url()) || partsNotFinal(live)) {
        return; // asked again at the next check
      }
      Map<String, JsonNode> infoOf = new HashMap<>();
      for (JsonNode part : live.path("parts")) {
        infoOf.put(text(part.path("asset"), "nodeId"), part.path("asset").path("nodeInfo"));
      }
      for (OpcuaAsset asset : missing) {
        JsonNode info = infoOf.get(asset.getNode_id());
        if (info != null && info.has("device")) {
          asset.setNode_info(toJson(info));
          assets.save(asset);
          log.info("Configuration {}: device of {}: {}", c.getName(), asset.getName(), text(info.path("device"), "name"));
        }
      }
    } catch (RestClientException e) {
      log.debug("Device of {} not read yet: {}", c.getName(), e.getMessage());
    }
  }

  // endregion

  // region helpers

  /**
   * Whether two endpoint URLs name the same server: scheme and host ignore case, the port must be
   * equal, the path must be equal apart from a trailing slash.
   */
  static boolean sameServer(String a, String b) {
    return Objects.equals(serverKey(a), serverKey(b));
  }

  /** One spelling for every endpoint URL that names the same server. */
  private static String serverKey(String endpointUrl) {
    if (endpointUrl == null) {
      return null;
    }
    String trimmed = endpointUrl.trim();
    try {
      URI uri = new URI(trimmed);
      if (uri.getHost() != null && uri.getScheme() != null) {
        return (uri.getScheme() + "://" + uri.getHost()).toLowerCase(Locale.ROOT) + ":" + uri.getPort() + path(uri);
      }
    } catch (URISyntaxException e) {
      // compared as text
    }
    return trimmed.toLowerCase(Locale.ROOT);
  }

  private static String path(URI uri) {
    String p = uri.getPath() == null ? "" : uri.getPath();
    return p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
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

  private JsonNode parse(String text) {
    if (text == null) {
      return null;
    }
    try {
      return json.readTree(text);
    } catch (JsonProcessingException e) {
      return null;
    }
  }

  /** A JSON value as a plain Java value for the page: text, number, Boolean, or the JSON itself. */
  private static Object valueOf(JsonNode v) {
    if (v == null || v.isNull() || v.isMissingNode()) {
      return null;
    }
    if (v.isTextual()) {
      return v.asText();
    }
    if (v.isNumber()) {
      return v.numberValue();
    }
    if (v.isBoolean()) {
      return v.asBoolean();
    }
    return v;
  }

  private static Double number(Object o) {
    return o instanceof Number n ? n.doubleValue() : null;
  }

  static String text(JsonNode node, String field) {
    JsonNode v = node == null ? null : node.path(field);
    return v == null || v.isMissingNode() || v.isNull() ? null : v.asText();
  }

  private static List<String> texts(JsonNode array) {
    List<String> list = new ArrayList<>();
    array.forEach(n -> list.add(n.asText()));
    return list;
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

  // endregion
}
