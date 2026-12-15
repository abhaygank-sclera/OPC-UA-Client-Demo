package com.example.opcuademo.client.vdms;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.handler.HandlerDispatcher;
import com.example.opcuademo.client.handler.HandlerStatus;
import com.example.opcuademo.client.handler.HttpForwardHandler;
import com.example.opcuademo.client.model.ConnectionState;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The link to a VDMS: which of its configurations this client serves, where to send the readings,
 * and which points are active. VDMS pushes the configuration ({@code POST /api/vdms/connection}) and
 * the active points ({@code PUT /api/vdms/points}); the readings of those points go back to VDMS
 * through a forwarding handler named {@value #HANDLER_NAME}, which batches, retries and resends the
 * latest values after an outage like any configured handler.
 *
 * <p>Held in memory only: after a restart the client has no link until VDMS pushes again (its health
 * check, {@code GET /api/vdms/connection}, shows {@code configurationId: null}). The password stays in
 * memory as for any other connection.
 */
@Service
public class VdmsLink {

  /** Name of the forwarding handler, shown by {@code GET /api/handlers}. */
  public static final String HANDLER_NAME = "vdms";

  private static final Logger log = LoggerFactory.getLogger(VdmsLink.class);

  /**
   * Body of {@code POST /api/vdms/connection}: one row of VDMS's {@code opcua_configuration}, plus
   * where VDMS wants the readings.
   *
   * @param securityPolicyUri the policy's URI (or its name, e.g. {@code None})
   * @param messageSecurityMode None, Sign or SignAndEncrypt
   * @param userTokenType Anonymous or UserName (Certificate and IssuedToken are not supported)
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
   * Body of {@code GET /api/vdms/connection}: the link and the health VDMS writes to {@code
   * is_connected}.
   *
   * @param configurationId the VDMS configuration this client serves, or null when it has no link
   * @param connected whether the session to the OPC UA server is up
   * @param activePoints how many points VDMS made active
   * @param forwarding the state of the {@value #HANDLER_NAME} handler, or null when no point is active
   */
  public record Status(
      String configurationId,
      String vdmsId,
      String dataUrl,
      String endpointUrl,
      ConnectionState state,
      boolean connected,
      int activePoints,
      HandlerStatus forwarding,
      Instant checkedAt) {}

  /** Body of {@code PUT /api/vdms/points}: the NodeIds of the active points of one configuration. */
  public record PointsRequest(String configurationId, List<String> nodeIds) {}

  /**
   * Answer of {@code PUT /api/vdms/points}.
   *
   * @param accepted active points that are sensors of this client
   * @param unknown active points this client does not monitor (not found by discovery, or gone)
   */
  public record PointsResult(String configurationId, int accepted, List<String> unknown) {}

  private record Link(String configurationId, String vdmsId, String dataUrl) {}

  private final OpcUaConnectionManager connection;
  private final HandlerDispatcher dispatcher;
  private final SensorRegistry sensors;
  private final ObjectMapper json;
  private final String source;

  private Link link;
  private List<String> activeNodeIds = List.of();
  private HttpForwardHandler handler;

  public VdmsLink(
      OpcUaConnectionManager connection, HandlerDispatcher dispatcher, SensorRegistry sensors, ObjectMapper json,
      OpcUaClientProperties props) {
    this.connection = connection;
    this.dispatcher = dispatcher;
    this.sensors = sensors;
    this.json = json;
    this.source = props.applicationName();
  }

  /**
   * Links this client to the configuration and connects to its server. Calling it again with the
   * same server and settings does not reconnect, so VDMS may push the configuration whenever it is
   * unsure. A new configuration or data URL drops the active points: VDMS pushes them next.
   *
   * @throws IllegalArgumentException if a required field is missing or invalid
   */
  public synchronized Status connect(ConnectRequest request) {
    Objects.requireNonNull(request, "request");
    if (request.configurationId() == null || request.configurationId().isBlank()) {
      throw new IllegalArgumentException("configurationId is required");
    }
    URI dataUri = dataUri(request.dataUrl());
    ConnectionTarget target = ConnectionTarget.parse(request.endpointUrl(), request.securityPolicyUri(),
        request.messageSecurityMode(), request.userTokenType(), request.username(), request.password());
    Link next = new Link(request.configurationId().trim(), blankToNull(request.vdmsId()), dataUri.toString());
    if (!next.equals(link)) {
      removeHandler();
      activeNodeIds = List.of();
    }
    link = next;
    if (target.equals(connection.getTarget()) && connection.getState() != ConnectionState.DISCONNECTED) {
      log.info("VDMS configuration {}: already connected to {}", next.configurationId(), target.describe());
    } else {
      log.info("VDMS configuration {}: connecting to {}", next.configurationId(), target.describe());
      connection.connectTo(target);
    }
    return status();
  }

  /** The link and the connection's health. */
  public synchronized Status status() {
    ConnectionState state = connection.getState();
    ConnectionTarget target = connection.getTarget();
    return new Status(
        link == null ? null : link.configurationId(),
        link == null ? null : link.vdmsId(),
        link == null ? null : link.dataUrl(),
        target == null ? null : target.endpointUrl(),
        state,
        state == ConnectionState.CONNECTED,
        activeNodeIds.size(),
        handler == null ? null : handler.status(),
        Instant.now());
  }

  /**
   * Replaces the active points: their readings, and only theirs, go to VDMS from now on. The new
   * handler first sends the current value of every point it matches.
   *
   * @throws VdmsNotLinkedException if the client is not linked to this configuration
   */
  public synchronized PointsResult setPoints(PointsRequest request) {
    Link current = requireLink(request == null ? null : request.configurationId());
    List<String> nodeIds = request.nodeIds() == null
        ? List.of()
        : List.copyOf(new LinkedHashSet<>(request.nodeIds().stream().filter(Objects::nonNull).map(String::trim)
            .filter(s -> !s.isEmpty()).toList()));
    removeHandler();
    activeNodeIds = nodeIds;
    if (!nodeIds.isEmpty()) {
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("X-Configuration-Id", current.configurationId());
      if (current.vdmsId() != null) {
        headers.put("X-Vdms-Id", current.vdmsId());
      }
      OpcUaClientProperties.Handler config = new OpcUaClientProperties.Handler(HANDLER_NAME, true, List.of(), nodeIds,
          new OpcUaClientProperties.Forward(current.dataUrl(), headers, 200, 1000, 10000, 5000, 30000));
      handler = new HttpForwardHandler(config, source, json, () -> dispatcher.latestReadings(HANDLER_NAME));
      dispatcher.register(handler);
    }
    Set<String> known = sensors.nodeIds();
    List<String> unknown = new ArrayList<>();
    for (String nodeId : nodeIds) {
      if (!known.contains(nodeId)) {
        unknown.add(nodeId);
      }
    }
    log.info("VDMS configuration {}: {} active points ({} unknown) sent to {}", current.configurationId(),
        nodeIds.size(), unknown.size(), current.dataUrl());
    return new PointsResult(current.configurationId(), nodeIds.size() - unknown.size(), List.copyOf(unknown));
  }

  /**
   * Ends the link: no more readings go to VDMS and the session is closed. With a configurationId
   * that is not the linked one, nothing changes (another configuration owns the client). Without a
   * link, nothing changes either: an unknown configuration counts as success.
   */
  public synchronized Status disconnect(String configurationId) {
    if (link == null || (configurationId != null && !configurationId.equals(link.configurationId()))) {
      return status();
    }
    log.info("VDMS configuration {}: disconnecting", link.configurationId());
    removeHandler();
    activeNodeIds = List.of();
    link = null;
    connection.disconnect();
    return status();
  }

  private Link requireLink(String configurationId) {
    if (link == null) {
      throw new VdmsNotLinkedException("Not linked to a VDMS configuration: POST /api/vdms/connection first");
    }
    if (configurationId == null || !configurationId.equals(link.configurationId())) {
      throw new VdmsNotLinkedException(
          "Linked to configuration " + link.configurationId() + ", not " + configurationId);
    }
    return link;
  }

  private void removeHandler() {
    if (handler != null) {
      dispatcher.unregister(handler);
      handler = null;
    }
  }

  private static URI dataUri(String dataUrl) {
    if (dataUrl == null || dataUrl.isBlank()) {
      throw new IllegalArgumentException("dataUrl is required: where the readings are POSTed");
    }
    URI uri;
    try {
      uri = URI.create(dataUrl.trim());
    } catch (IllegalArgumentException e) {
      uri = null;
    }
    if (uri == null || uri.getHost() == null
        || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
      throw new IllegalArgumentException("dataUrl must be an http(s) URL, got '" + dataUrl + "'");
    }
    return uri;
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }
}
