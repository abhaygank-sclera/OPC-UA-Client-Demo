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
 * The control plane, edge to client: calls the OPC UA client's {@code /api/vdms} endpoints. Control
 * goes over REST from VDMS to the client; readings come back to {@code POST /api/opcua/data}.
 */
@Component
public class OpcuaClientGateway {

  /** Body of the client's {@code POST /api/vdms/connection}. */
  record ConnectRequest(
      String configurationId, String vdmsId, String endpointUrl, String securityPolicyUri, String messageSecurityMode,
      String userTokenType, String username, String password, String dataUrl) {}

  /** Body of the client's {@code PUT /api/vdms/points}. */
  record PointsRequest(String configurationId, List<String> nodeIds) {}

  private final RestClient http;
  private final String dataUrl;

  public OpcuaClientGateway(
      @Value("${vdms.client-url}") String clientUrl, @Value("${vdms.public-url}") String publicUrl) {
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout(5_000);
    factory.setReadTimeout(120_000); // GET /api/vdms/assets reads every device's nameplate
    this.http = RestClient.builder().baseUrl(clientUrl).requestFactory(factory).build();
    this.dataUrl = publicUrl.replaceAll("/+$", "") + "/api/opcua/data";
  }

  /** Where the client is told to POST the readings. */
  public String dataUrl() {
    return dataUrl;
  }

  /** Links the client to this configuration and connects it to the server. */
  public JsonNode connect(OpcuaConfiguration c) {
    return http.post().uri("/api/vdms/connection")
        .contentType(MediaType.APPLICATION_JSON)
        .body(new ConnectRequest(c.getId(), c.getVdms_id(), c.getEndpoint_url(), c.getSecurity_policy_uri(),
            c.getMessage_security_mode(), c.getUser_token_type(), c.getUsername(), c.getPassword(), dataUrl))
        .retrieve().body(JsonNode.class);
  }

  /** The client's health: the configuration it serves (null after a restart) and its session state. */
  public JsonNode status() {
    return http.get().uri("/api/vdms/connection").retrieve().body(JsonNode.class);
  }

  /** The onboarding data: assets and points with node_info. */
  public JsonNode assets() {
    return http.get().uri("/api/vdms/assets").retrieve().body(JsonNode.class);
  }

  /** The active points; only their readings come back. */
  public JsonNode points(String configurationId, List<String> nodeIds) {
    return http.put().uri("/api/vdms/points")
        .contentType(MediaType.APPLICATION_JSON)
        .body(new PointsRequest(configurationId, nodeIds))
        .retrieve().body(JsonNode.class);
  }

  /** Disconnect and forget; an unknown configuration counts as success. */
  public void disconnect(String configurationId) {
    http.delete().uri(b -> b.path("/api/vdms/connection").queryParam("configurationId", configurationId).build())
        .retrieve().toBodilessEntity();
  }
}
