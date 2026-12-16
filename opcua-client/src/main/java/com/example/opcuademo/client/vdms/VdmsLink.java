package com.example.opcuademo.client.vdms;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.ConnectionTargetChangedEvent;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.OnDemandSensors;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.handler.HandlerDispatcher;
import com.example.opcuademo.client.handler.HandlerStatus;
import com.example.opcuademo.client.handler.HttpForwardHandler;
import com.example.opcuademo.client.model.ConnectionState;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * The link to a VDMS: which of its configurations this client serves, where to send their readings,
 * and which points are active. A configuration is one folder of the server, so the client serves
 * several at once, all over its one connection. VDMS pushes each configuration ({@code POST
 * /api/vdms/connection}) and its active points ({@code PUT /api/vdms/points}); the readings of a
 * configuration's points go back to VDMS through a forwarding handler of its own, named {@code
 * vdms:<configurationId>}, with the header {@code X-Configuration-Id}. A point onboarded in two
 * configurations is monitored once and sent to both.
 *
 * <p>The active points are claimed in the {@link SensorRegistry} (owner {@code
 * vdms:<configurationId>}), so with {@code opcua.subscription.monitor: claimed} they are, with the
 * open Devices pages, what is monitored. A configuration whose server is not the one the client is
 * on keeps its link, but its claim is given up until the client is back on that server.
 *
 * <p>Held in memory only: after a restart the client serves no configuration until VDMS pushes
 * again (its health check, {@code GET /api/vdms/connection}, lists none). Passwords stay in memory
 * as for any other connection.
 */
@Service
public class VdmsLink {

  /** Prefix of the forwarding handlers' names, shown by {@code GET /api/handlers}. */
  public static final String HANDLER_PREFIX = "vdms:";
  /** Prefix of the owners of the claims in the {@link SensorRegistry}. */
  public static final String OWNER_PREFIX = "vdms:";

  private static final Logger log = LoggerFactory.getLogger(VdmsLink.class);
  private static final String CLAIM_REASON = "An onboarded variable of a VDMS configuration";

  /**
   * Body of {@code POST /api/vdms/connection}: one row of VDMS's {@code opcua_configuration}, plus
   * where VDMS wants the readings.
   *
   * @param securityPolicyUri the policy's URI (or its name, e.g. {@code None})
   * @param messageSecurityMode None, Sign or SignAndEncrypt
   * @param userTokenType Anonymous or UserName (Certificate and IssuedToken are not supported)
   * @param password may be left out when the client is already connected to this server with these
   *     settings and this user: the client keeps the password it has
   * @param dataUrl the VDMS URL the readings are POSTed to
   */
  public record ConnectRequest(
      String configurationId,
      String vdmsId,
      String endpointUrl,
      String securityPolicyUri,
      String messageSecurityMode,
      String userTokenType,
      String username,
      String password,
      String dataUrl) {

    @Override
    public String toString() {
      return "ConnectRequest[configurationId=%s, vdmsId=%s, endpointUrl=%s, securityPolicyUri=%s, messageSecurityMode=%s, "
          .formatted(configurationId, vdmsId, endpointUrl, securityPolicyUri, messageSecurityMode)
          + "userTokenType=%s, username=%s, password=%s, dataUrl=%s]"
          .formatted(userTokenType, username, password == null ? null : "****", dataUrl);
    }
  }

  /**
   * One configuration this client serves.
   *
   * @param endpointUrl the server of the configuration
   * @param onServer whether the client is on that server now; if not, its points are not monitored
   * @param activePoints how many points VDMS made active
   * @param forwarding the state of its forwarding handler, or null when no point is active
   */
  public record Linked(
      String configurationId, String vdmsId, String dataUrl, String endpointUrl, boolean onServer,
      int activePoints, HandlerStatus forwarding) {}

  /**
   * Body of {@code GET /api/vdms/connection}: the health VDMS writes to {@code is_connected}.
   *
   * @param endpointUrl the server the client is connected (or connecting) to
   * @param connected whether the session to the OPC UA server is up
   * @param configurations the configurations the client serves; empty after a restart until VDMS
   *     pushes them again
   */
  public record Status(
      String endpointUrl, ConnectionState state, boolean connected, List<Linked> configurations, Instant checkedAt) {}

  /** Body of {@code PUT /api/vdms/points}: the NodeIds of the active points of one configuration. */
  public record PointsRequest(String configurationId, List<String> nodeIds) {}

  /**
   * Answer of {@code PUT /api/vdms/points}.
   *
   * @param accepted active points this client knows (discovered, or in its node inventory)
   * @param unknown active points this client has not found (not found by discovery, or gone); they
   *     are monitored all the same, and their MonitoredItems fail if the server does not know them
   * @param notMonitored points that cannot be monitored now, with the reason (e.g. Bad_NodeIdUnknown)
   */
  public record PointsResult(String configurationId, int accepted, List<String> unknown, Map<String, String> notMonitored) {}

  private static final class Link {
    final String configurationId;
    final String vdmsId;
    final String dataUrl;
    final String endpointUrl;
    List<String> activeNodeIds = List.of();
    HttpForwardHandler handler;

    Link(String configurationId, String vdmsId, String dataUrl, String endpointUrl) {
      this.configurationId = configurationId;
      this.vdmsId = vdmsId;
      this.dataUrl = dataUrl;
      this.endpointUrl = endpointUrl;
    }

    boolean sameAs(Link other) {
      return other != null && Objects.equals(vdmsId, other.vdmsId) && dataUrl.equals(other.dataUrl)
          && endpointUrl.equals(other.endpointUrl);
    }

    String owner() {
      return OWNER_PREFIX + configurationId;
    }

    String handlerName() {
      return HANDLER_PREFIX + configurationId;
    }
  }

  private final OpcUaConnectionManager connection;
  private final HandlerDispatcher dispatcher;
  private final SensorRegistry sensors;
  private final NodeRegistry nodes;
  private final OnDemandSensors onDemand;
  private final ObjectMapper json;
  private final String source;

  /** By configurationId, in the order they were linked. */
  private final Map<String, Link> links = new LinkedHashMap<>();

  public VdmsLink(
      OpcUaConnectionManager connection, HandlerDispatcher dispatcher, SensorRegistry sensors, NodeRegistry nodes,
      OnDemandSensors onDemand, ObjectMapper json, OpcUaClientProperties props) {
    this.connection = connection;
    this.dispatcher = dispatcher;
    this.sensors = sensors;
    this.nodes = nodes;
    this.onDemand = onDemand;
    this.json = json;
    this.source = props.applicationName();
  }

  /**
   * Serves the configuration: links it, and connects to its server unless the client is already
   * connected there. The client has one session, which every configuration on that server shares,
   * so a push never changes its security or sign-in: that is done in the client's own Connect
   * dialog (VDMS's "Connect &amp; find folders"). When the client is disconnected from that server
   * it reconnects with its own settings if the request has no password or the same ones, else with
   * the request's. VDMS may therefore push whenever it is unsure. A configuration pushed again with
   * another data URL or server drops its active points: VDMS pushes them next. The other
   * configurations keep theirs.
   *
   * @throws IllegalArgumentException if a required field is missing or invalid
   */
  public synchronized Status connect(ConnectRequest request) {
    Objects.requireNonNull(request, "request");
    if (request.configurationId() == null || request.configurationId().isBlank()) {
      throw new IllegalArgumentException("configurationId is required");
    }
    URI dataUri = httpUri(request.dataUrl(), "dataUrl", "where the readings are POSTed");
    ConnectionTarget target = ConnectionTarget.parse(request.endpointUrl(), request.securityPolicyUri(),
        request.messageSecurityMode(), request.userTokenType(), request.username(), blankToNull(request.password()));
    String id = request.configurationId().trim();
    Link next = new Link(id, blankToNull(request.vdmsId()), dataUri.toString(), target.endpointUrl());
    Link known = links.get(id);
    if (!next.sameAs(known)) {
      if (known != null) {
        drop(known);
      }
      links.put(id, next);
    }
    ConnectionTarget current = connection.getTarget();
    boolean same = sameConnection(target, current);
    boolean onServer = current != null && current.sameServer(target);
    if (onServer && connection.getState() != ConnectionState.DISCONNECTED) {
      if (same) {
        log.info("VDMS configuration {}: served over the connection to {}", id, current.describe());
      } else {
        log.info("VDMS configuration {}: served over the connection to {} (its own settings, {}, are not applied: "
            + "the configurations on a server share the client's session)", id, current.describe(), target.describe());
      }
    } else {
      ConnectionTarget use = onServer && (same || target.password() == null) ? current : target;
      log.info("VDMS configuration {}: connecting to {}", id, use.describe());
      connection.connectTo(use);
    }
    return status();
  }

  /**
   * Whether {@code wanted} names the connection the client has: same server, policy, mode, identity
   * and user, and either no password or the same one.
   */
  static boolean sameConnection(ConnectionTarget wanted, ConnectionTarget current) {
    return current != null && current.sameServer(wanted)
        && wanted.securityPolicy() == current.securityPolicy()
        && wanted.securityMode() == current.securityMode()
        && wanted.identityType() == current.identityType()
        && Objects.equals(wanted.username(), current.username())
        && (wanted.password() == null || wanted.password().equals(current.password()));
  }

  /** The configurations served and the connection's health. */
  public synchronized Status status() {
    ConnectionState state = connection.getState();
    ConnectionTarget target = connection.getTarget();
    Map<String, HandlerStatus> handlers = new LinkedHashMap<>();
    if (links.values().stream().anyMatch(l -> l.handler != null)) {
      dispatcher.status().forEach(h -> handlers.put(h.name(), h));
    }
    List<Linked> list = new ArrayList<>(links.size());
    for (Link l : links.values()) {
      list.add(new Linked(l.configurationId, l.vdmsId, l.dataUrl, l.endpointUrl, onServer(l), l.activeNodeIds.size(),
          l.handler == null ? null : handlers.getOrDefault(l.handlerName(), l.handler.status())));
    }
    return new Status(target == null ? null : target.endpointUrl(), state, state == ConnectionState.CONNECTED,
        List.copyOf(list), Instant.now());
  }

  /** One configuration this client serves, or empty. */
  public synchronized Optional<Linked> linked(String configurationId) {
    return status().configurations().stream().filter(l -> l.configurationId().equals(configurationId)).findFirst();
  }

  /** The active points of a configuration VDMS pushed last; empty when it is not served. */
  public synchronized List<String> activeNodeIds(String configurationId) {
    Link l = configurationId == null ? null : links.get(configurationId);
    return l == null ? List.of() : l.activeNodeIds;
  }

  /**
   * Replaces the active points of one configuration: they are monitored, and their readings go to
   * VDMS for this configuration from now on. Its new handler first sends the current value of every
   * point it matches.
   *
   * @throws VdmsNotLinkedException if the client does not serve this configuration
   */
  public synchronized PointsResult setPoints(PointsRequest request) {
    Link current = requireLink(request == null ? null : request.configurationId());
    List<String> nodeIds = request.nodeIds() == null
        ? List.of()
        : List.copyOf(new LinkedHashSet<>(request.nodeIds().stream().filter(Objects::nonNull).map(String::trim)
            .filter(s -> !s.isEmpty()).toList()));
    removeHandler(current);
    current.activeNodeIds = nodeIds;
    if (!nodeIds.isEmpty()) {
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("X-Configuration-Id", current.configurationId);
      if (current.vdmsId != null) {
        headers.put("X-Vdms-Id", current.vdmsId);
      }
      String name = current.handlerName();
      OpcUaClientProperties.Handler config = new OpcUaClientProperties.Handler(name, true, List.of(), nodeIds,
          new OpcUaClientProperties.Forward(current.dataUrl, headers, 200, 1000, 10000, 5000, 30000));
      current.handler = new HttpForwardHandler(config, source, json, () -> dispatcher.latestReadings(name));
      dispatcher.register(current.handler);
    }
    Set<String> known = sensors.nodeIds();
    List<String> unknown = new ArrayList<>();
    for (String nodeId : nodeIds) {
      if (!known.contains(nodeId) && nodes.get(nodeId).isEmpty()) {
        unknown.add(nodeId);
      }
    }
    Map<String, String> notMonitored = claim(current);
    log.info("VDMS configuration {}: {} active points ({} unknown, {} not monitorable now) sent to {}",
        current.configurationId, nodeIds.size(), unknown.size(), notMonitored.size(), current.dataUrl);
    return new PointsResult(current.configurationId, nodeIds.size() - unknown.size(), List.copyOf(unknown),
        notMonitored);
  }

  /**
   * Stops serving a configuration (all of them without an id): no more readings go to VDMS for it,
   * and its points are no longer claimed. The connection stays: it is the client's own. An unknown
   * configuration counts as success.
   */
  public synchronized Status disconnect(String configurationId) {
    List<Link> gone = configurationId == null
        ? new ArrayList<>(links.values())
        : Optional.ofNullable(links.get(configurationId)).map(List::of).orElse(List.of());
    for (Link l : gone) {
      log.info("VDMS configuration {}: no longer served", l.configurationId);
      drop(l);
    }
    return status();
  }

  /**
   * The client was switched to another server (in its own page): each configuration's points are
   * monitored only while the client is on that configuration's server.
   */
  @EventListener
  public synchronized void onTargetChanged(ConnectionTargetChangedEvent event) {
    if (!event.isServerChanged()) {
      return;
    }
    for (Link l : links.values()) {
      Map<String, String> notMonitored = claim(l);
      if (!l.activeNodeIds.isEmpty()) {
        log.info("VDMS configuration {}: the client is now on {}; {} active points are {}",
            l.configurationId, event.getCurrent().endpointUrl(), l.activeNodeIds.size(),
            onServer(l) ? "monitored again (" + notMonitored.size() + " not monitorable now)"
                : "not monitored until it is back on " + l.endpointUrl);
      }
    }
  }

  /**
   * Claims a configuration's active points while the client is on its server, and gives up the
   * claim otherwise.
   *
   * @return points that cannot be monitored now, with the reason
   */
  private Map<String, String> claim(Link l) {
    if (l.activeNodeIds.isEmpty() || !onServer(l)) {
      sensors.releaseAll(l.owner());
      return Map.of();
    }
    OnDemandSensors.Definitions found = onDemand.definitions(l.activeNodeIds, CLAIM_REASON, true);
    Set<String> before = new HashSet<>(sensors.acquiredBy(l.owner()));
    sensors.acquire(l.owner(), found.sensors());
    before.removeAll(l.activeNodeIds);
    if (!before.isEmpty()) {
      sensors.release(l.owner(), before);
    }
    return found.notMonitored();
  }

  private boolean onServer(Link l) {
    ConnectionTarget target = connection.getTarget();
    return target != null && ConnectionTarget.sameServer(target.endpointUrl(), l.endpointUrl);
  }

  private Link requireLink(String configurationId) {
    Link l = configurationId == null ? null : links.get(configurationId);
    if (l == null) {
      throw new VdmsNotLinkedException("Configuration " + configurationId
          + " is not served by this client: POST /api/vdms/connection first");
    }
    return l;
  }

  private void drop(Link l) {
    removeHandler(l);
    l.activeNodeIds = List.of();
    sensors.releaseAll(l.owner());
    links.remove(l.configurationId, l);
  }

  private void removeHandler(Link l) {
    if (l.handler != null) {
      dispatcher.unregister(l.handler);
      l.handler = null;
    }
  }

  private static URI httpUri(String url, String name, String what) {
    if (url == null || url.isBlank()) {
      throw new IllegalArgumentException(name + " is required: " + what);
    }
    URI uri;
    try {
      uri = URI.create(url.trim());
    } catch (IllegalArgumentException e) {
      uri = null;
    }
    if (uri == null || uri.getHost() == null
        || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
      throw new IllegalArgumentException(name + " must be an http(s) URL, got '" + url + "'");
    }
    return uri;
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }
}
