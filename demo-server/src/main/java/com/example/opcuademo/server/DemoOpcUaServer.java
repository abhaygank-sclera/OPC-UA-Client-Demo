package com.example.opcuademo.server;

import static org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS;
import static org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig.USER_TOKEN_POLICY_USERNAME;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.time.Period;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.CompositeValidator;
import org.eclipse.milo.opcua.sdk.server.identity.IdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.UsernameIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.util.HostnameUtil;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultApplicationGroup;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.DefaultServerCertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.FileBasedTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.KeyStoreCertificateStore;
import org.eclipse.milo.opcua.stack.core.security.RsaSha256CertificateFactory;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.BuildInfo;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The demo OPC UA server: a Milo {@link OpcUaServer} with
 *
 * <ul>
 *   <li>endpoints for SecurityPolicy None and Basic256Sha256 (Sign and SignAndEncrypt),
 *   <li>Anonymous and UserName identity tokens,
 *   <li>a self-signed application instance certificate created on first start in {@code
 *       <securityDir>/demo-server.pfx},
 *   <li>a file based PKI ({@code <securityDir>/pki/trusted|issuer|rejected}),
 *   <li>the simulated {@link SensorNamespace}.
 * </ul>
 *
 * <p>Plain Java (no Spring) so it can be embedded in tests. {@link #start()} and {@link #stop()} may
 * be called once each; create a new instance to restart.
 */
public final class DemoOpcUaServer {

  private static final Logger log = LoggerFactory.getLogger(DemoOpcUaServer.class);

  private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

  static {
    // Required for SecurityPolicy Aes256_Sha256_RsaPss.
    if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
      Security.addProvider(new BouncyCastleProvider());
    }
  }

  private final DemoServerSettings settings;
  private final FileBasedTrustListManager trustListManager;
  private final X509Certificate certificate;
  private final OpcUaServer server;
  private final SensorNamespace namespace;
  /** The DI devices, when {@code demo.di-devices} is on; else null. */
  private final DiNamespace diNamespace;
  private final List<EndpointConfig> endpoints;

  public DemoOpcUaServer(DemoServerSettings settings) throws Exception {
    this.settings = settings;

    Path securityDir = Paths.get(settings.getSecurityDir()).toAbsolutePath().normalize();
    Path pkiDir = securityDir.resolve("pki");
    Files.createDirectories(pkiDir);
    log.info("Server security directory: {}", securityDir);

    // pki/trusted/{certs,crl} and pki/issuer/{certs,crl}; watched for changes at runtime.
    trustListManager = FileBasedTrustListManager.createAndInitialize(pkiDir);
    // Untrusted client certificates are written to pki/rejected/certs.
    var quarantine = FileBasedCertificateQuarantine.create(pkiDir.resolve("rejected").resolve("certs"));

    char[] keystorePassword = settings.getKeystorePassword().toCharArray();
    var certificateStore =
        KeyStoreCertificateStore.createAndInitialize(
            new KeyStoreCertificateStore.Settings(
                securityDir.resolve("demo-server.pfx"),
                keystorePassword::clone,
                alias -> keystorePassword.clone()));

    Set<String> certificateHostnames = certificateHostnames(settings);
    var certificateFactory =
        new SelfSignedServerCertificateFactory(
            settings.getApplicationUri(), settings.getApplicationName(), certificateHostnames);

    CertificateValidator certificateValidator =
        new DefaultServerCertificateValidator(trustListManager, quarantine);
    if (settings.isAutoTrustClients()) {
      log.warn(
          "demo.auto-trust-clients=true: every client certificate will be trusted automatically. "
              + "This is a DEMO convenience and must NOT be used in production.");
      certificateValidator =
          new AutoTrustCertificateValidator(certificateValidator, trustListManager, quarantine);
    }

    // Creates the server certificate on first start (via the factory) and stores it in the keystore.
    var applicationGroup =
        DefaultApplicationGroup.createAndInitialize(
            trustListManager, certificateStore, certificateFactory, certificateValidator);
    var certificateManager = new DefaultCertificateManager(quarantine, applicationGroup);

    certificate = applicationGroup.getCertificateEntries().get(0).certificateChain[0];
    // The ApplicationUri must match the URI in the certificate's SubjectAltName.
    String applicationUri = CertificateUtil.getSanUri(certificate).orElse(settings.getApplicationUri());
    if (!applicationUri.equals(settings.getApplicationUri())) {
      log.warn(
          "Existing server certificate has ApplicationUri '{}' (configured: '{}'); using the "
              + "certificate's value. Delete {} to regenerate the certificate.",
          applicationUri,
          settings.getApplicationUri(),
          securityDir.resolve("demo-server.pfx"));
    }

    endpoints = createEndpoints(settings, certificate);

    OpcUaServerConfig config =
        OpcUaServerConfig.builder()
            .setApplicationUri(applicationUri)
            .setApplicationName(LocalizedText.english(settings.getApplicationName()))
            .setProductUri("urn:demo:opcua:server:product")
            .setBuildInfo(
                new BuildInfo(
                    "urn:demo:opcua:server:product",
                    "OPC UA Demo",
                    settings.getApplicationName(),
                    OpcUaServer.SDK_VERSION,
                    "1",
                    DateTime.now()))
            .setEndpoints(new LinkedHashSet<>(endpoints))
            .setCertificateManager(certificateManager)
            .setIdentityValidator(createIdentityValidator(settings))
            .build();

    server =
        new OpcUaServer(
            config,
            transportProfile ->
                new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));

    for (String uri : settings.getExtraNamespaces()) {
      log.info("Namespace {} registered at ns={}, before the sensor namespace", uri, server.getNamespaceTable().add(uri));
    }
    namespace = new SensorNamespace(server, settings.getSimulation());
    // Registered after the sensor namespace, so the sensor NodeIds keep their namespace index.
    diNamespace = settings.isDiDevices() ? new DiNamespace(server) : null;
  }

  /** Binds the endpoints, starts the namespace (address space + simulation) and logs the endpoints. */
  public synchronized void start() throws Exception {
    namespace.startup();
    if (diNamespace != null) {
      diNamespace.startup();
    }
    server.startup().get(30, TimeUnit.SECONDS);
    for (EndpointConfig e : endpoints) {
      log.info(
          "Endpoint {} [{} / {}] user tokens: {}",
          e.getEndpointUrl(),
          e.getSecurityPolicy().name(),
          e.getSecurityMode(),
          e.getTokenPolicies().stream().map(p -> p.getTokenType().name()).toList());
    }
    log.info(
        "Demo OPC UA server started on port {} (namespace {}, users: {})",
        settings.getPort(),
        SensorNamespace.NAMESPACE_URI,
        settings.getUsers().keySet());
  }

  /** Stops the simulation, closes all sessions and unbinds the endpoints. */
  public synchronized void stop() {
    try {
      namespace.shutdown();
      if (diNamespace != null) {
        diNamespace.shutdown();
      }
      server.shutdown().get(30, TimeUnit.SECONDS);
    } catch (Exception e) {
      log.warn("Error while stopping the OPC UA server: {}", e.getMessage(), e);
    } finally {
      try {
        trustListManager.close();
      } catch (Exception e) {
        log.debug("Error closing trust list manager", e);
      }
    }
    log.info("Demo OPC UA server stopped");
  }

  /** {@code opc.tcp://localhost:<port><path>} - convenient for local clients and tests. */
  public String getLocalEndpointUrl() {
    return "opc.tcp://localhost:" + settings.getPort() + settings.getPath();
  }

  /** The server's application instance certificate (trust it on the client side). */
  public X509Certificate getCertificate() {
    return certificate;
  }

  public SensorNamespace getNamespace() {
    return namespace;
  }

  public OpcUaServer getServer() {
    return server;
  }

  private static List<EndpointConfig> createEndpoints(DemoServerSettings settings, X509Certificate certificate) {
    List<UserTokenPolicy> tokenPolicies = new ArrayList<>();
    if (settings.isAllowAnonymous()) {
      tokenPolicies.add(USER_TOKEN_POLICY_ANONYMOUS);
    }
    if (!settings.getUsers().isEmpty()) {
      // Passwords are encrypted with the server certificate (Basic256Sha256), even on the None endpoint.
      tokenPolicies.add(USER_TOKEN_POLICY_USERNAME);
    }

    List<EndpointConfig> configs = new ArrayList<>();
    for (String hostname : advertisedHostnames(settings)) {
      EndpointConfig.Builder base =
          EndpointConfig.newBuilder()
              .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
              .setBindAddress(settings.getBindAddress())
              .setBindPort(settings.getPort())
              .setHostname(hostname)
              .setPath(settings.getPath())
              .setCertificate(certificate)
              .addTokenPolicies(tokenPolicies.toArray(UserTokenPolicy[]::new));

      configs.add(base.copy().setSecurityPolicy(SecurityPolicy.None).setSecurityMode(MessageSecurityMode.None).build());
      configs.add(
          base.copy()
              .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
              .setSecurityMode(MessageSecurityMode.Sign)
              .build());
      configs.add(
          base.copy()
              .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
              .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
              .build());
    }
    return configs;
  }

  private static IdentityValidator createIdentityValidator(DemoServerSettings settings) {
    Map<String, String> users = Map.copyOf(settings.getUsers());
    var usernameValidator =
        new UsernameIdentityValidator(
            challenge -> {
              String expected = users.get(challenge.getUsername());
              boolean ok =
                  expected != null
                      && challenge.getPassword() != null
                      && MessageDigest.isEqual(
                          expected.getBytes(StandardCharsets.UTF_8),
                          challenge.getPassword().getBytes(StandardCharsets.UTF_8));
              if (ok) {
                log.info("User '{}' authenticated", challenge.getUsername());
              } else {
                log.warn("Rejected UserName token for user '{}' (unknown user or wrong password)", challenge.getUsername());
              }
              return ok;
            });

    if (settings.isAllowAnonymous()) {
      return new CompositeValidator(AnonymousIdentityValidator.INSTANCE, usernameValidator);
    }
    return usernameValidator;
  }

  private static Set<String> advertisedHostnames(DemoServerSettings settings) {
    Set<String> hostnames = new LinkedHashSet<>(settings.getHostnames());
    if (hostnames.isEmpty()) {
      hostnames.add(HostnameUtil.getHostname());
      hostnames.add("localhost");
    }
    return hostnames;
  }

  private static Set<String> certificateHostnames(DemoServerSettings settings) {
    Set<String> hostnames = new LinkedHashSet<>();
    hostnames.add("localhost");
    hostnames.add("127.0.0.1");
    hostnames.add(HostnameUtil.getHostname());
    hostnames.addAll(settings.getHostnames());
    try {
      hostnames.addAll(HostnameUtil.getHostnames("0.0.0.0", false));
    } catch (RuntimeException e) {
      log.debug("Could not enumerate local addresses: {}", e.getMessage());
    }
    return hostnames;
  }

  /** Creates the self-signed RSA-SHA256 application instance certificate on first start. */
  private static final class SelfSignedServerCertificateFactory extends RsaSha256CertificateFactory {

    private final String applicationUri;
    private final String applicationName;
    private final Set<String> hostnames;

    SelfSignedServerCertificateFactory(String applicationUri, String applicationName, Set<String> hostnames) {
      this.applicationUri = applicationUri;
      this.applicationName = applicationName;
      this.hostnames = hostnames;
    }

    @Override
    protected X509Certificate[] createRsaSha256CertificateChain(KeyPair keyPair) throws Exception {
      SelfSignedCertificateBuilder builder =
          new SelfSignedCertificateBuilder(keyPair)
              .setCommonName(applicationName)
              .setOrganization("OPC UA Demo")
              .setOrganizationalUnit("Simulator")
              .setCountryCode("US")
              .setValidityPeriod(Period.ofYears(5))
              .setApplicationUri(applicationUri);
      for (String hostname : hostnames) {
        if (IPV4.matcher(hostname).matches() || hostname.contains(":")) {
          builder.addIpAddress(hostname);
        } else {
          builder.addDnsName(hostname);
        }
      }
      X509Certificate certificate = builder.build();
      log.info(
          "Generated self-signed server certificate (CN={}, ApplicationUri={}, hostnames={})",
          applicationName,
          applicationUri,
          hostnames);
      return new X509Certificate[] {certificate};
    }
  }
}
