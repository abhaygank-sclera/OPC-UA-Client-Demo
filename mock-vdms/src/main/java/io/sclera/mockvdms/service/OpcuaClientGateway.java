package io.sclera.mockvdms.service;

import com.fasterxml.jackson.databind.JsonNode;
import io.sclera.mockvdms.models.OpcuaConfiguration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * The control plane, edge to client: calls the OPC UA client's API. Control goes over REST from VDMS
 * to the client; readings come back to {@code POST /api/opcua/data}.
 */
@Component
public class OpcuaClientGateway {

  /** Body of the client's {@code POST /api/vdms/connection}. */
  record ConnectRequest(
      String configurationId, String vdmsId, String endpointUrl, String securityPolicyUri, String messageSecurityMode,
      String userTokenType, String username, String password, String dataUrl) {}

  /** Body of the client's {@code PUT /api/vdms/points}. */
  record PointsRequest(String configurationId, List<String> nodeIds) {}

  /** Body of the client's {@code POST /api/connection/connect} (its own Connect dialog). */
  record ClientConnect(
      String endpointUrl, String securityPolicy, String securityMode, String identityType, String username,
      String password) {}

  /** Body of the client's {@code POST /api/vdms/write}. */
  record WriteRequest(String configurationId, String nodeId, String value) {}

  private final RestClient http;
  private final String dataUrl;

  public OpcuaClientGateway(
      @Value("${vdms.client-url}") String clientUrl, @Value("${vdms.public-url}") String publicUrl) {
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout(5_000);
    factory.setReadTimeout(60_000); // GET /api/vdms/device reads the device's values from the server
    this.http = RestClient.builder().baseUrl(clientUrl).requestFactory(factory).build();
    this.dataUrl = publicUrl.replaceAll("/+$", "") + "/api/opcua/data";
  }

  /** Where the client is told to POST the readings. */
  public String dataUrl() {
    return dataUrl;
  }

  /** Has the client serve this configuration, over its connection to the configuration's server. */
  public JsonNode connect(OpcuaConfiguration c) {
    return http.post().uri("/api/vdms/connection")
        .contentType(MediaType.APPLICATION_JSON)
        .body(new ConnectRequest(c.getId(), c.getVdms_id(), c.getEndpoint_url(), c.getSecurity_policy_uri(),
            c.getMessage_security_mode(), c.getUser_token_type(), c.getUsername(), c.getPassword(), dataUrl))
        .retrieve().body(JsonNode.class);
  }

  /** The client's health: the configurations it serves (none after a restart) and its session state. */
  public JsonNode status() {
    return http.get().uri("/api/vdms/connection").retrieve().body(JsonNode.class);
  }

  /** The client's own connection: server, security, sign-in (never the password) and state. */
  public JsonNode connection() {
    return http.get().uri("/api/connection").retrieve().body(JsonNode.class);
  }

  /** Moves the client to these settings, as its own Connect dialog does; it connects in the background. */
  public JsonNode reconnect(ClientConnect settings) {
    return http.post().uri("/api/connection/connect")
        .contentType(MediaType.APPLICATION_JSON)
        .body(settings)
        .retrieve().body(JsonNode.class);
  }

  /** The devices of the server the client is on, with their parts, and the folders of values outside devices. */
  public JsonNode devices() {
    return http.get().uri("/api/vdms/devices").retrieve().body(JsonNode.class);
  }

  /** One device: each part with its own variables as points with node_info, and their current values. */
  public JsonNode device(String nodeId) {
    return http.get().uri(b -> b.path("/api/vdms/device").queryParam("nodeId", "{nodeId}").build(nodeId))
        .retrieve().body(JsonNode.class);
  }

  /** The active points of one configuration; only their readings come back for it. */
  public JsonNode points(String configurationId, List<String> nodeIds) {
    return http.put().uri("/api/vdms/points")
        .contentType(MediaType.APPLICATION_JSON)
        .body(new PointsRequest(configurationId, nodeIds))
        .retrieve().body(JsonNode.class);
  }

  /** Writes an onboarded variable; answers the server's StatusCode. */
  public JsonNode write(String configurationId, String nodeId, String value) {
    return http.post().uri("/api/vdms/write")
        .contentType(MediaType.APPLICATION_JSON)
        .body(new WriteRequest(configurationId, nodeId, value))
        .retrieve().body(JsonNode.class);
  }

  /** Stops serving the configuration; the client keeps its connection. Unknown counts as success. */
  public void disconnect(String configurationId) {
    http.delete().uri(b -> b.path("/api/vdms/connection").queryParam("configurationId", configurationId).build())
        .retrieve().toBodilessEntity();
  }
}
