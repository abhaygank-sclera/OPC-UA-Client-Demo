package com.example.opcuademo.server;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Settings of the demo OPC UA server, bound from the {@code demo.*} properties (see {@code
 * demo-server.yml}). The class is also used directly (without Spring) by the client's integration
 * tests, which is why every property has a sensible default.
 */
@Validated
@ConfigurationProperties(prefix = "demo")
public class DemoServerSettings {

  /** Address the TCP listener binds to. */
  @NotBlank private String bindAddress = "0.0.0.0";

  /** TCP port of the opc.tcp endpoint. */
  @Min(1)
  @Max(65535)
  private int port = 4840;

  /** Endpoint path, e.g. {@code /demo} gives {@code opc.tcp://host:4840/demo}. */
  @NotBlank
  @Pattern(regexp = "/.*", message = "must start with '/'")
  private String path = "/demo";

  /**
   * Hostnames advertised in the endpoint URLs returned by GetEndpoints. Empty means: the machine's
   * hostname plus {@code localhost}. In Docker set it to the service name (e.g. {@code demo-server}).
   */
  private List<String> hostnames = new ArrayList<>();

  /** Directory holding the server keystore and the PKI folders (trusted / rejected / issuer). */
  @NotBlank private String securityDir = "./security/server";

  /** Password of the generated PKCS12 keystore holding the server's application instance certificate. */
  @NotBlank private String keystorePassword = "password";

  /** ApplicationUri; it is written into the SubjectAltName of the generated certificate. */
  @NotBlank private String applicationUri = "urn:demo:opcua:server";

  @NotBlank private String applicationName = "OPC UA Demo Sensor Server";

  /**
   * DEMO ONLY: automatically trust every client certificate presented on a secured endpoint. A real
   * server keeps unknown certificates in pki/rejected until an administrator trusts them.
   */
  private boolean autoTrustClients = true;

  /** Offer the Anonymous user token policy. */
  private boolean allowAnonymous = true;

  /** Username / password pairs accepted by the UserName token policy. */
  private Map<String, String> users = new LinkedHashMap<>(Map.of("opcuser", "opcpass"));

  /**
   * Namespace URIs registered before the sensor namespace. Each one moves the sensor namespace one
   * index up (ns=2 becomes ns=3, ...), as happens on real servers when a namespace is added before
   * it. Clients that keep NodeIds with the namespace URI ({@code nsu=}) are not affected.
   */
  private List<String> extraNamespaces = new ArrayList<>();

  /**
   * Add a few devices modelled after the OPC UA Devices companion specification (DI): a DeviceSet,
   * a device of a DeviceType subtype, a device with a nameplate interface (see {@link DiNamespace}).
   * Off by default, so the address space the client tests count on stays as it is.
   */
  private boolean diDevices = false;

  @Valid private Simulation simulation = new Simulation();

  /** Behaviour of the value simulation. */
  public static class Simulation {

    private boolean enabled = true;

    /** How often the simulated values are updated (SourceTimestamp is set on every update). */
    @Min(50)
    private long updateIntervalMs = 500;

    /** FanStatus toggles every N seconds. */
    @Min(1)
    private long fanToggleSeconds = 30;

    /** Length of one communication-loss cycle for Device_1002. */
    @Min(1)
    private long commErrorIntervalSeconds = 60;

    /** How long Device_1002 reports Bad_CommunicationError at the end of each cycle (0 = never). */
    @Min(0)
    private long commErrorDurationSeconds = 10;

    @AssertTrue(message = "comm-error-duration-seconds must be smaller than comm-error-interval-seconds")
    public boolean isCommErrorWindowValid() {
      return commErrorDurationSeconds < commErrorIntervalSeconds;
    }

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public long getUpdateIntervalMs() {
      return updateIntervalMs;
    }

    public void setUpdateIntervalMs(long updateIntervalMs) {
      this.updateIntervalMs = updateIntervalMs;
    }

    public long getFanToggleSeconds() {
      return fanToggleSeconds;
    }

    public void setFanToggleSeconds(long fanToggleSeconds) {
      this.fanToggleSeconds = fanToggleSeconds;
    }

    public long getCommErrorIntervalSeconds() {
      return commErrorIntervalSeconds;
    }

    public void setCommErrorIntervalSeconds(long commErrorIntervalSeconds) {
      this.commErrorIntervalSeconds = commErrorIntervalSeconds;
    }

    public long getCommErrorDurationSeconds() {
      return commErrorDurationSeconds;
    }

    public void setCommErrorDurationSeconds(long commErrorDurationSeconds) {
      this.commErrorDurationSeconds = commErrorDurationSeconds;
    }
  }

  public String getBindAddress() {
    return bindAddress;
  }

  public void setBindAddress(String bindAddress) {
    this.bindAddress = bindAddress;
  }

  public int getPort() {
    return port;
  }

  public void setPort(int port) {
    this.port = port;
  }

  public String getPath() {
    return path;
  }

  public void setPath(String path) {
    this.path = path;
  }

  public List<String> getHostnames() {
    return hostnames;
  }

  public void setHostnames(List<String> hostnames) {
    this.hostnames = hostnames;
  }

  public String getSecurityDir() {
    return securityDir;
  }

  public void setSecurityDir(String securityDir) {
    this.securityDir = securityDir;
  }

  public String getKeystorePassword() {
    return keystorePassword;
  }

  public void setKeystorePassword(String keystorePassword) {
    this.keystorePassword = keystorePassword;
  }

  public String getApplicationUri() {
    return applicationUri;
  }

  public void setApplicationUri(String applicationUri) {
    this.applicationUri = applicationUri;
  }

  public String getApplicationName() {
    return applicationName;
  }

  public void setApplicationName(String applicationName) {
    this.applicationName = applicationName;
  }

  public boolean isAutoTrustClients() {
    return autoTrustClients;
  }

  public void setAutoTrustClients(boolean autoTrustClients) {
    this.autoTrustClients = autoTrustClients;
  }

  public boolean isAllowAnonymous() {
    return allowAnonymous;
  }

  public void setAllowAnonymous(boolean allowAnonymous) {
    this.allowAnonymous = allowAnonymous;
  }

  public Map<String, String> getUsers() {
    return users;
  }

  public void setUsers(Map<String, String> users) {
    this.users = users;
  }

  public boolean isDiDevices() {
    return diDevices;
  }

  public void setDiDevices(boolean diDevices) {
    this.diDevices = diDevices;
  }

  public List<String> getExtraNamespaces() {
    return extraNamespaces;
  }

  public void setExtraNamespaces(List<String> extraNamespaces) {
    this.extraNamespaces = extraNamespaces == null ? new ArrayList<>() : new ArrayList<>(extraNamespaces);
  }

  public Simulation getSimulation() {
    return simulation;
  }

  public void setSimulation(Simulation simulation) {
    this.simulation = simulation;
  }
}
