package com.example.opcuademo.client.api;

import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.EndpointChangeNotAllowedException;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.connection.OpcUaServiceException;
import com.example.opcuademo.client.model.ConnectionInfo;
import com.example.opcuademo.client.model.EndpointInfo;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
@Tag(name = "Connection", description = "Session state, server endpoints, and connecting to another server")
public class ConnectionController {

  /**
   * Body of {@code POST /api/connection/connect}. The password is only used for this connection:
   * it is not logged ({@link #toString()} masks it) and not stored.
   */
  public record ConnectRequest(
      @Schema(example = "opc.tcp://myhost:53530/OPCUA/SimulationServer") String endpointUrl,
      @Schema(description = "None, Basic128Rsa15, Basic256, Basic256Sha256, Aes128_Sha256_RsaOaep, Aes256_Sha256_RsaPss "
          + "or the policy URI", example = "None") String securityPolicy,
      @Schema(description = "None, Sign or SignAndEncrypt", example = "None") String securityMode,
      @Schema(description = "anonymous or username", example = "anonymous") String identityType,
      String username,
      @Schema(format = "password") String password) {

    @Override
    public String toString() {
      return "ConnectRequest[endpointUrl=%s, securityPolicy=%s, securityMode=%s, identityType=%s, username=%s, password=%s]"
          .formatted(endpointUrl, securityPolicy, securityMode, identityType, username, password == null ? null : "****");
    }
  }

  private final OpcUaConnectionManager connection;
  private final SensorSubscriptionService subscription;

  public ConnectionController(OpcUaConnectionManager connection, SensorSubscriptionService subscription) {
    this.connection = connection;
    this.subscription = subscription;
  }

  @GetMapping("/connection")
  @Operation(summary = "Connection state, target server, security, session, namespace array and subscription status")
  public ConnectionInfo connection() {
    return connection.snapshot(subscription.info());
  }

  @GetMapping("/endpoints")
  @Operation(summary = "Endpoints offered by the server (GetEndpoints)",
      description = "Without url: the endpoints of the current server. With url: the endpoints of that server, e.g. "
          + "before connecting to it; this needs opcua.allow-endpoint-change=true.")
  public List<EndpointInfo> endpoints(
      @Parameter(description = "call GetEndpoints again instead of returning the endpoints of the last connection attempt")
          @RequestParam(defaultValue = "false")
          boolean refresh,
      @Parameter(description = "endpoint URL of another server, opc.tcp://host:port/path")
          @RequestParam(required = false)
          String url) {
    try {
      return url != null && !url.isBlank() ? connection.discoverEndpoints(url) : connection.getEndpoints(refresh);
    } catch (IllegalArgumentException | EndpointChangeNotAllowedException e) {
      throw e; // 400 / 403
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw OpcUaServiceException.of("GetEndpoints", e);
    }
  }

  @PostMapping("/connection/connect")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Connect to a server (the Connect dialog of the web page)",
      description = "Closes the current session and connects to the given server in the background; GET "
          + "/api/connection shows the progress. The server and settings are remembered without the password. "
          + "403 if opcua.allow-endpoint-change=false.")
  public ConnectionInfo connect(@RequestBody ConnectRequest request) {
    ConnectionTarget target = ConnectionTarget.parse(request.endpointUrl(), request.securityPolicy(),
        request.securityMode(), request.identityType(), request.username(), request.password());
    connection.connectTo(target);
    return connection.snapshot(subscription.info());
  }

  @PostMapping("/connection/disconnect")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Close the session and stay disconnected until the next connect or restart")
  public ConnectionInfo disconnect() {
    connection.disconnect();
    return connection.snapshot(subscription.info());
  }

  @PostMapping("/connection/reset")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Connect to the configured server (opcua.endpoint-url) again and forget the remembered one")
  public ConnectionInfo reset() {
    connection.resetToConfiguredTarget();
    return connection.snapshot(subscription.info());
  }
}
