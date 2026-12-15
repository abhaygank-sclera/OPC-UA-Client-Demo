package com.example.opcuademo.client.api;

import com.example.opcuademo.client.vdms.VdmsLink;
import com.example.opcuademo.client.vdms.VdmsLink.ConnectRequest;
import com.example.opcuademo.client.vdms.VdmsLink.PointsRequest;
import com.example.opcuademo.client.vdms.VdmsLink.PointsResult;
import com.example.opcuademo.client.vdms.VdmsLink.Status;
import com.example.opcuademo.client.vdms.VdmsOnboarding;
import com.example.opcuademo.client.vdms.VdmsOnboarding.Assets;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The control plane for VDMS: it pushes its configuration and the active points here, reads the
 * onboarding data, and asks for health. The readings of the active points go back to VDMS's {@code
 * dataUrl} as JSON batches (the handler named {@value VdmsLink#HANDLER_NAME}).
 */
@RestController
@RequestMapping("/api/vdms")
@Tag(name = "VDMS", description = "Link to a VDMS: configuration, onboarding data, active points, health")
public class VdmsController {

  private final VdmsLink link;
  private final VdmsOnboarding onboarding;

  public VdmsController(VdmsLink link, VdmsOnboarding onboarding) {
    this.link = link;
    this.onboarding = onboarding;
  }

  @PostMapping("/connection")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Link to a VDMS configuration and connect to its server",
      description = "Idempotent: the same server and settings do not reconnect. A new configuration or dataUrl "
          + "drops the active points until PUT /api/vdms/points. Only Anonymous and UserName tokens are supported. "
          + "403 if opcua.allow-endpoint-change=false.")
  public Status connect(@RequestBody ConnectRequest request) {
    return link.connect(request);
  }

  @GetMapping("/connection")
  @Operation(summary = "Health for VDMS's is_connected: the linked configuration (null after a client restart) "
      + "and the session state")
  public Status status() {
    return link.status();
  }

  @DeleteMapping("/connection")
  @Operation(summary = "End the link and disconnect",
      description = "Without a link, or for another configuration, nothing changes (counts as success).")
  public Status disconnect(
      @Parameter(description = "Only this configuration's link is ended") @RequestParam(required = false)
      String configurationId) {
    return link.disconnect(configurationId);
  }

  @GetMapping("/assets")
  @Operation(summary = "Onboarding data: assets (devices, or the parent node of points without one) and their "
      + "points, with the node_info JSON of the edge schema",
      description = "Empty until the first discovery run ends. Reads each device's nameplate from the server.")
  public Assets assets() {
    return onboarding.assets();
  }

  @PutMapping("/points")
  @Operation(summary = "Replace the active points: only their readings are sent to VDMS",
      description = "The current value of every active point is sent at once. 409 if not linked to this "
          + "configuration.")
  public PointsResult points(@RequestBody PointsRequest request) {
    return link.setPoints(request);
  }
}
