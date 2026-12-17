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
 * The OPC UA integration of the mock VDMS. A configuration is one folder of an OPC UA server (an
 * Object with variables directly under it) plus the credentials: its row in {@code
 * opcua_configuration}, the folder as its one {@code opcua_asset}, and the folder's variables as
 * {@code opcua_asset_attributes}, active once onboarded. The client holds one connection, so the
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
   * @param folder_node_id the folder with values chosen in step 2
   */
  public record ConfigurationRequest(
      String name, String endpoint_url, String security_policy_uri, String message_security_mode,
      String user_token_type, String username, String password, String folder_node_id) {}

  /** Body of {@code POST /api/opcua/client/connect}: step 1's server and credentials. */
  public record ClientSettings(
      String endpoint_url, String security_policy_uri, String message_security_mode, String user_token_type,
      String username, String password) {}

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

  /** The folder of a configuration. */
  public record FolderView(String asset_id, String node_id, String browse_path, String name, String display_name) {}

  /**
   * One configuration for the list.
   *
   * @param status Online (served and connected), Connecting, or Offline
   * @param status_reason why it is not Online, for the page
   * @param other_server the client is on another server than this configuration's
   * @param variables_total the folder's variables VDMS knows
   * @param variables_active the onboarded ones
   */
  public record ConfigurationView(
      String id, String name, String endpoint_url, String security_policy_uri, String message_security_mode,
      String user_token_type, String username, boolean has_password, Boolean is_connected, String status,
      String status_reason, boolean other_server, FolderView folder, long variables_total, long variables_active) {}

  /** A configuration that uses a folder. */
  public record Used(String id, String name) {}

  /**
   * One folder with values on the client's server, for step 2.
   *
   * @param category DEVICE, SYSTEM, METADATA or UNKNOWN: the user's word when {@code overridden}, else the
   *     client's. It only groups the list; every folder can be chosen
   * @param auto_category what the client's rules say
   * @param rule the rule behind {@code auto_category}
   * @param reason what that rule found
   * @param evidence what else the client knows about the folder
   * @param configured_by the configurations using it
   */
  public record FolderOption(
      String node_id, String path, String display_name, String type_definition, boolean device, int variables,
      List<String> names, String category, String auto_category, boolean overridden, String rule, String reason,
      List<String> evidence, List<Used> configured_by) {}

  /**
   * Body of {@code PUT /api/opcua/folders/category}.
   *
   * @param category DEVICE or SYSTEM; null goes back to the client's own result
   */
  public record FolderCategory(String endpoint_url, String node_id, String category) {}

  /** Answer of {@code GET /api/opcua/folders}. */
  public record FolderOptions(String endpoint_url, boolean discovering, List<FolderOption> folders) {}

  /**
   * One variable of a configuration's folder, for "Onboard variables".
   *
   * @param access {@code Read} or {@code Read / Write} (UserAccessLevel, else AccessLevel)
   * @param state_labels what the values mean, by the value as text, e.g. {@code {"true": "Running"}}; or null
   * @param definition how the server says the value is produced, or null
   * @param nameplate whether it only describes the device, e.g. Manufacturer; those are listed last
   * @param value the current value: read live when {@code live}, else the last one stored
   */
  public record VariableRow(
      String id, String node_id, String name, String display_name, String browse_path, String data_type, String unit,
      Double eu_low, Double eu_high, String access, boolean writable, String description, JsonNode state_labels,
      String definition, boolean nameplate, boolean is_active, Object value, String status_code, Object source_timestamp) {}

  /**
   * Answer of {@code GET /api/opcua/configurations/{id}/variables}.
   *
   * @param live whether the values were read from the server just now
   * @param error why they were not, or null
   */
  public record Variables(String configuration_id, FolderView folder, boolean live, String error, List<VariableRow> variables) {}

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

  /** The configurations with their folder, counts and status. */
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
        c.getIs_connected(), status, reason, otherServer, folderOf(c), counts[0], counts[1]);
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
   * Step 1, "Connect & find folders": when the settings differ from the client's session (other
   * security, or another user), the client reconnects with them, as its own Connect dialog does. The
   * server is always the client's: a configuration uses the server the client is on.
   *
   * @return whether the client was asked to reconnect
   */
  public Map<String, Object> connectClient(ClientSettings s) {
    ClientConnection now = clientConnection();
    if (!now.reachable()) {
      throw new IllegalStateException("The OPC UA client does not answer: " + now.error());
    }
    String endpoint = required(s.endpoint_url(), "endpoint_url").trim();
    if (!sameServer(endpoint, now.endpoint_url())) {
      throw new IllegalArgumentException("A configuration uses the server the OPC UA client is on ("
          + now.endpoint_url() + "). To use " + endpoint + ", connect the client to it first.");
    }
    String policy = orDefault(s.security_policy_uri(), POLICY_URI + "None");
    String mode = orDefault(s.message_security_mode(), "None");
    String token = orDefault(s.user_token_type(), "Anonymous");
    boolean userName = "UserName".equalsIgnoreCase(token);
    String username = userName ? blankToNull(s.username()) : null;
    if (userName && username == null) {
      throw new IllegalArgumentException("Enter the user name");
    }
    boolean same = policy.equals(now.security_policy_uri()) && mode.equalsIgnoreCase(now.message_security_mode())
        && token.equalsIgnoreCase(now.user_token_type()) && Objects.equals(username, now.username());
    Map<String, Object> answer = new LinkedHashMap<>();
    if (same && blankToNull(s.password()) == null) {
      answer.put("reconnecting", false);
      answer.put("message", "The client is already connected with these settings");
      return answer;
    }
    if (userName && blankToNull(s.password()) == null) {
      throw new IllegalArgumentException("Enter the password: the client is signed in as "
          + (now.username() == null ? "anonymous" : now.username()) + ", not " + username);
    }
    client.reconnect(new ClientConnect(endpoint, policy, mode, userName ? "username" : "anonymous", username,
        userName ? s.password() : null));
    log.info("Asked the client to reconnect to {} ({} / {}, {})", endpoint, policy.substring(policy.indexOf('#') + 1),
        mode, userName ? "user " + username : "anonymous");
    answer.put("reconnecting", true);
    answer.put("message", "The client is reconnecting with these settings");
    return answer;
  }

  /** Step 2: the folders with values on the client's server, each with the configurations already using it. */
  @Transactional(readOnly = true)
  public FolderOptions folders() {
    JsonNode answer = client.folders();
    Map<String, List<Used>> usedBy = new HashMap<>();
    jdbc.query("SELECT a.node_id, c.id, c.name FROM opcua_asset a JOIN opcua_configuration c ON c.id = a.opcua_configuration_id",
        rs -> {
          usedBy.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new Used(rs.getString(2), rs.getString(3)));
        });
    String endpoint = text(answer, "endpointUrl");
    Map<String, String> chosen = overrides.findAll().stream()
        .collect(Collectors.toMap(OpcuaFolderOverride::getId, OpcuaFolderOverride::getCategory));
    List<FolderOption> folders = new ArrayList<>();
    for (JsonNode f : answer.path("folders")) {
      String nodeId = text(f, "nodeId");
      String auto = orDefault(text(f, "category"), "UNKNOWN");
      String override = chosen.get(overrideId(endpoint, nodeId));
      folders.add(new FolderOption(nodeId, text(f, "path"), text(f, "displayName"), text(f, "typeDefinition"),
          f.path("device").asBoolean(false), f.path("variables").asInt(), texts(f.path("names")),
          override != null ? override : auto, auto, override != null, text(f, "rule"), text(f, "reason"),
          texts(f.path("evidence")), usedBy.getOrDefault(nodeId, List.of())));
    }
    return new FolderOptions(endpoint, answer.path("discoveredAt").isNull(), folders);
  }

  /**
   * "Show as device", "Hide" and "Reset" in step 2: the user's category for one folder of a server, kept
   * until it is reset. It changes the list only, never what is onboarded.
   */
  @Transactional
  public void setFolderCategory(FolderCategory r) {
    String endpoint = required(r.endpoint_url(), "endpoint_url").trim();
    String nodeId = required(r.node_id(), "node_id");
    String id = overrideId(endpoint, nodeId);
    String category = blankToNull(r.category());
    if (category == null) {
      overrides.findById(id).ifPresent(overrides::delete);
      log.info("Folder {} on {}: category back to automatic", nodeId, endpoint);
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
    log.info("Folder {} on {}: category set to {}", nodeId, endpoint, category);
  }

  private String overrideId(String endpointUrl, String nodeId) {
    return NodeKeys.of(vdmsId + "\n" + serverKey(endpointUrl) + "\n" + nodeId);
  }

  // endregion

  // region configurations

  /**
   * Step 2, "Save configuration": the configuration on the client's server, its folder (active) and
   * the folder's variables (inactive until onboarded). Then it is pushed, so the client serves it.
   */
  @Transactional
  public ConfigurationView create(ConfigurationRequest r) {
    String name = required(r.name(), "name").trim();
    String folderNodeId = required(r.folder_node_id(), "folder_node_id");
    JsonNode folder = folderOnClientServer(r.endpoint_url(), folderNodeId);
    OpcuaConfiguration c = new OpcuaConfiguration();
    c.setId(UUID.randomUUID().toString());
    c.setVdms(vdmsRepository.getReferenceById(vdmsId));
    c.setName(name);
    apply(c, r, folder);
    c.setConnection_options("{\"endpointSubstitution\": true}");
    c = configurations.save(c);
    int points = writeFolder(c, folder.path("folder"));
    attributes.flush();
    Result pushed = push(c);
    log.info("Configuration {} created: folder {} with {} variables. {}", name,
        text(folder.path("folder"), "browsePath"), points, pushed.message());
    return view(c, new long[] {points, 0});
  }

  /**
   * Edit: name, credentials and folder. A new folder replaces the old one's rows, so the variables
   * onboarded from the old folder are gone. A blank password keeps the stored one.
   */
  @Transactional
  public ConfigurationView update(String id, ConfigurationRequest r) {
    OpcuaConfiguration c = find(id);
    c.setName(required(r.name(), "name").trim());
    FolderView current = folderOf(c);
    String folderNodeId = blankToNull(r.folder_node_id());
    boolean newFolder = folderNodeId != null && (current == null || !folderNodeId.equals(current.node_id()));
    JsonNode folder = newFolder ? folderOnClientServer(r.endpoint_url(), folderNodeId) : null;
    String keptPassword = c.getPassword();
    apply(c, r, folder);
    if (blankToNull(r.password()) == null && "UserName".equalsIgnoreCase(c.getUser_token_type())
        && Objects.equals(c.getUsername(), blankToNull(r.username()))) {
      c.setPassword(keptPassword);
    }
    configurations.save(c);
    if (newFolder) {
      attributes.deleteByConfiguration(c.getId());
      assets.deleteByConfiguration(c.getId());
      attributes.flush();
      writeFolder(c, folder.path("folder"));
      attributes.flush();
    }
    Result pushed = push(c);
    log.info("Configuration {} saved{}. {}", c.getName(), newFolder ? " with a new folder" : "", pushed.message());
    return list().stream().filter(v -> v.id().equals(c.getId())).findFirst().orElseThrow();
  }

  /** Fills the row from the request; the endpoint is the folder's server (the client's). */
  private void apply(OpcuaConfiguration c, ConfigurationRequest r, JsonNode folder) {
    String endpoint = folder != null && text(folder, "endpointUrl") != null ? text(folder, "endpointUrl")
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

  /** The folder from the client, which must be on the configuration's server. */
  private JsonNode folderOnClientServer(String endpointUrl, String folderNodeId) {
    JsonNode folder = client.folder(folderNodeId);
    String on = text(folder, "endpointUrl");
    if (endpointUrl != null && !endpointUrl.isBlank() && on != null && !sameServer(on, endpointUrl)) {
      throw new IllegalArgumentException("The OPC UA client is on " + on + ", not " + endpointUrl);
    }
    return folder;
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
   * The folder's variables for "Onboard variables", with current values read through the client.
   * Variables the server added since are added (inactive). When the client cannot read them (it is
   * on another server, or does not answer), the stored rows and last values are returned.
   */
  @Transactional
  public Variables variables(String configurationId) {
    OpcuaConfiguration c = find(configurationId);
    FolderView folder = folderOf(c);
    if (folder == null) {
      throw new NoSuchElementException("Configuration " + c.getName() + " has no folder");
    }
    JsonNode values = null;
    String error = null;
    try {
      JsonNode live = client.folder(folder.node_id());
      String on = text(live, "endpointUrl");
      if (on != null && !sameServer(on, c.getEndpoint_url())) {
        error = "The OPC UA client is on " + on + ": showing the last values stored";
      } else {
        writeFolder(c, live.path("folder"));
        attributes.flush();
        values = live.path("values");
      }
    } catch (RestClientException e) {
      error = "The OPC UA client could not read the folder (" + e.getMessage() + "): showing the last values stored";
    }
    List<VariableRow> rows = new ArrayList<>();
    for (Map<String, Object> row : jdbc.queryForList("SELECT id, node_id, name, display_name, browse_path, data_type, "
        + "unit, is_active, value, status_code, source_timestamp, "
        + "JSON_VALUE(node_info, '$.description') AS description, "
        + "JSON_EXTRACT(node_info, '$.stateLabels') AS state_labels, "
        + "JSON_VALUE(node_info, '$.definition') AS definition, "
        + "JSON_VALUE(node_info, '$.nameplate') AS nameplate, "
        + "JSON_VALUE(node_info, '$.euRange.low' RETURNING DOUBLE) AS eu_low, "
        + "JSON_VALUE(node_info, '$.euRange.high' RETURNING DOUBLE) AS eu_high, "
        + "COALESCE(JSON_VALUE(node_info, '$.userAccessLevel' RETURNING SIGNED), "
        + "JSON_VALUE(node_info, '$.accessLevel' RETURNING SIGNED)) AS access_level "
        + "FROM opcua_asset_attributes WHERE opcua_configuration_id = ? ORDER BY browse_path", c.getId())) {
      String nodeId = (String) row.get("node_id");
      JsonNode v = values == null ? null : values.get(nodeId);
      Object value = v == null ? row.get("value") : valueOf(v.path("value"));
      String status = v == null ? (String) row.get("status_code") : text(v.path("statusCode"), "name");
      Object sourceTimestamp = v == null ? row.get("source_timestamp")
          : NodeKeys.epochMillis(text(v, "sourceTimestamp"));
      boolean writable = row.get("access_level") instanceof Number n && (n.intValue() & CURRENT_WRITE) != 0;
      rows.add(new VariableRow((String) row.get("id"), nodeId, (String) row.get("name"),
          (String) row.get("display_name"), (String) row.get("browse_path"), (String) row.get("data_type"),
          (String) row.get("unit"), number(row.get("eu_low")), number(row.get("eu_high")),
          writable ? "Read / Write" : "Read", writable, (String) row.get("description"),
          parse((String) row.get("state_labels")), (String) row.get("definition"), "true".equals(row.get("nameplate")),
          Boolean.TRUE.equals(row.get("is_active")) || Integer.valueOf(1).equals(row.get("is_active")),
          value, status, sourceTimestamp));
    }
    rows.sort(Comparator.comparing(VariableRow::nameplate)); // stable: by browse path within each half
    return new Variables(c.getId(), folder, values != null, error, rows);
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
   * Writes the folder as the configuration's asset (active) and its variables as points: new ones
   * inactive, known ones (by node_key) get the server's current names and node_info and keep what
   * was set here (display_name, is_active).
   *
   * @param a the client's {@code VdmsOnboarding.Asset} JSON
   * @return how many variables the folder has
   */
  private int writeFolder(OpcuaConfiguration c, JsonNode a) {
    String assetNodeId = required(text(a, "nodeId"), "folder nodeId");
    String assetKey = NodeKeys.of(assetNodeId);
    OpcuaAsset asset = assets.findByConfiguration(c.getId()).stream()
        .filter(x -> assetKey.equals(x.getNode_key())).findFirst().orElse(null);
    if (asset == null) {
      asset = new OpcuaAsset();
      asset.setId(UUID.randomUUID().toString());
      asset.setOpcua_configuration(c);
      asset.setNode_key(assetKey);
      asset.setCategory("device".equals(text(a, "kind")) ? "device" : "generic");
    }
    asset.setIs_active(true);
    asset.setUser_data_name(c.getName());
    asset.setNode_id(assetNodeId);
    asset.setNamespace_uri(Objects.requireNonNullElse(text(a, "namespaceUri"), ""));
    asset.setBrowse_path(text(a, "browsePath"));
    asset.setName(text(a, "name"));
    asset.setNode_info(toJson(a.path("nodeInfo")));
    asset.setTimestamp(NodeKeys.now());
    // The ids are assigned here, so save() merges: a new row comes back as a managed copy, which
    // the points must reference.
    asset = assets.save(asset);

    Map<String, OpcuaAssetAttributes> known = attributes.findByConfiguration(c.getId()).stream()
        .collect(Collectors.toMap(OpcuaAssetAttributes::getNode_key, Function.identity()));
    int count = 0;
    for (JsonNode p : a.path("points")) {
      String nodeId = text(p, "nodeId");
      if (nodeId == null) {
        continue;
      }
      String key = NodeKeys.of(nodeId);
      OpcuaAssetAttributes point = known.get(key);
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
      known.put(key, attributes.save(point));
      count++;
    }
    return count;
  }

  private FolderView folderOf(OpcuaConfiguration c) {
    return assets.findByConfiguration(c.getId()).stream().findFirst()
        .map(a -> new FolderView(a.getId(), a.getNode_id(), a.getBrowse_path(), a.getName(), displayName(a)))
        .orElse(null);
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
