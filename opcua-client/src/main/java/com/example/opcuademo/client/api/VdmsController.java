package com.example.opcuademo.client.api;

import com.example.opcuademo.client.vdms.VdmsFolders;
import com.example.opcuademo.client.vdms.VdmsFolders.Folder;
import com.example.opcuademo.client.vdms.VdmsFolders.Folders;
import com.example.opcuademo.client.vdms.VdmsLink;
import com.example.opcuademo.client.vdms.VdmsLink.ConnectRequest;
import com.example.opcuademo.client.vdms.VdmsLink.PointsRequest;
import com.example.opcuademo.client.vdms.VdmsLink.PointsResult;
import com.example.opcuademo.client.vdms.VdmsLink.Status;
import com.example.opcuademo.client.vdms.VdmsOnboarding;
import com.example.opcuademo.client.vdms.VdmsOnboarding.Assets;
import com.example.opcuademo.client.vdms.VdmsWriter;
import com.example.opcuademo.client.vdms.VdmsWriter.WriteRequest;
import com.example.opcuademo.client.vdms.VdmsWriter.WriteResult;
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
 * The control plane for VDMS. A VDMS configuration is one folder of the server: VDMS lists the
 * folders with values here, reads the chosen folder's variables, pushes each configuration and its
 * onboarded (active) points, writes values, and asks for health. The readings of the active points
 * go back to each configuration's {@code dataUrl} as JSON batches (one handler per configuration,
 * named {@code vdms:<configurationId>}).
 */
@RestController
@RequestMapping("/api/vdms")
@Tag(name = "VDMS", description = "Serve VDMS configurations: folders, active points, writes, health")
public class VdmsController {

  private final VdmsLink link;
  private final VdmsOnboarding onboarding;
  private final VdmsFolders folders;
  private final VdmsWriter writer;

  public VdmsController(VdmsLink link, VdmsOnboarding onboarding, VdmsFolders folders, VdmsWriter writer) {
    this.link = link;
    this.onboarding = onboarding;
    this.folders = folders;
    this.writer = writer;
  }

  @PostMapping("/connection")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Serve a VDMS configuration and connect to its server",
      description = "Idempotent: the same server and settings do not reconnect, and a request without a password "
          + "keeps the client's session when the user is the same. The client serves several configurations at "
          + "once over its one connection. A configuration pushed again with another dataUrl or server drops its "
          + "active points until PUT /api/vdms/points. Only Anonymous and UserName tokens are supported. 403 if "
          + "opcua.allow-endpoint-change=false and the server differs.")
  public Status connect(@RequestBody ConnectRequest request) {
    return link.connect(request);
  }

  @GetMapping("/connection")
  @Operation(summary = "Health for VDMS's is_connected: the configurations served (none after a client restart) "
      + "and the session state")
  public Status status() {
    return link.status();
  }

  @DeleteMapping("/connection")
  @Operation(summary = "Stop serving a configuration (all of them without configurationId)",
      description = "Its readings are no longer sent and its points no longer claimed. The connection to the "
          + "server stays. An unknown configuration counts as success.")
  public Status disconnect(
      @Parameter(description = "The configuration to stop serving") @RequestParam(required = false)
      String configurationId) {
    return link.disconnect(configurationId);
  }

  @GetMapping("/folders")
  @Operation(summary = "The folders with values: every Object with Variables directly under it, by browse path",
      description = "Properties count; variables below a variable (EngineeringUnits, EURange) do not. Empty until "
          + "the first discovery run ends (discoveredAt is null).")
  public Folders folders() {
    return folders.folders();
  }

  @GetMapping("/folder")
  @Operation(summary = "One folder as an opcua_asset with its variables as points (node_info included), and "
      + "their current values",
      description = "404 for a node discovery did not find, 400 for one that is not an Object or holds no "
          + "variables, 503 when not connected.")
  public Folder folder(@Parameter(description = "NodeId of the folder") @RequestParam String nodeId) {
    return folders.folder(nodeId);
  }

  @GetMapping("/assets")
  @Operation(summary = "Onboarding data for the whole server: assets (devices, or the parent node of points "
      + "without one) and their points, with the node_info JSON of the edge schema",
      description = "Empty until the first discovery run ends. Reads each device's nameplate from the server.")
  public Assets assets() {
    return onboarding.assets();
  }

  @PutMapping("/points")
  @Operation(summary = "Replace the active points of one configuration: only their readings are sent to it",
      description = "The current value of every active point is sent at once. 409 if the configuration is not "
          + "served.")
  public PointsResult points(@RequestBody PointsRequest request) {
    return link.setPoints(request);
  }

  @PostMapping("/write")
  @Operation(summary = "Write the value of an onboarded variable",
      description = "{\"configurationId\", \"nodeId\", \"value\"}. The value is converted to the variable's type. "
          + "Answers the server's StatusCode (good=false for e.g. Bad_NotWritable). 409 if the configuration is not "
          + "served, 400 for a variable that is not active in it or a value that does not fit, 503 when not "
          + "connected.")
  public WriteResult write(@RequestBody WriteRequest request) {
    return writer.write(request);
  }
}
