package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.model.CertificateInfo;
import com.example.opcuademo.client.model.ServerCertificateRejection;
import com.example.opcuademo.client.model.StatusCodeInfo;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.Period;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultClientCertificateValidator;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client-side PKI: the application instance certificate (identity of this client on secure
 * channels) and the trust list used to validate server certificates ({@link ServerTrustStore}).
 *
 * <pre>
 * &lt;security-dir&gt;/
 *   client-keystore.pfx        PKCS12 with the client key pair + self-signed certificate
 *   client-certificate.der     the same certificate, exported for import into a server's trust list
 *   pki/trusted/certs          trusted server (or CA) certificates   (watched, no restart needed)
 *   pki/trusted/crl
 *   pki/issuer/certs           CA certificates used only to build chains
 *   pki/issuer/crl
 *   pki/rejected/certs         untrusted server certificates land here
 * </pre>
 *
 * <p>A server certificate that fails validation is remembered as the <em>pending rejection</em>
 * until a session is activated, the server is changed, or (for a trust failure) the certificate is
 * trusted. The web page shows it and offers to trust it.
 */
public final class ClientSecurity implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(ClientSecurity.class);
  private static final String KEYSTORE_FILE = "client-keystore.pfx";
  private static final String CERTIFICATE_FILE = "client-certificate.der";
  private static final String ALIAS = "client";

  /** A rejected server certificate; {@code trustFailure}: rejected only because it is not trusted. */
  private record Rejection(X509Certificate certificate, boolean trustFailure, ServerCertificateRejection info) {}

  private final Path securityDir;
  private final ServerTrustStore trustStore;
  private final CertificateValidator strictValidator;
  private final CertificateValidator certificateValidator;
  private final KeyPair keyPair;
  private final X509Certificate certificate;
  private final X509Certificate[] certificateChain;
  /** Rejection during the current connection attempt (cleared at its start), for the log hint. */
  private volatile Rejection lastAttemptRejection;
  /** Rejection kept for the web page until a session is up, the server changes or it is trusted. */
  private final AtomicReference<Rejection> pendingRejection = new AtomicReference<>();
  /** Thumbprint and status whose rejection was explained in the log; repeats are logged at DEBUG. */
  private volatile String lastWarnedKey;

  private ClientSecurity(
      Path securityDir,
      ServerTrustStore trustStore,
      CertificateValidator strictValidator,
      KeyPair keyPair,
      X509Certificate certificate,
      X509Certificate[] certificateChain) {
    this.securityDir = securityDir;
    this.trustStore = trustStore;
    this.strictValidator = strictValidator;
    this.certificateValidator = strictValidator == null ? new TrustAllValidator() : this::validateServerCertificate;
    this.keyPair = keyPair;
    this.certificate = certificate;
    this.certificateChain = certificateChain;
  }

  /**
   * Creates the PKI folders, loads (or on first start generates) the client certificate and builds
   * the server certificate validator.
   */
  public static ClientSecurity initialize(OpcUaClientProperties props) throws Exception {
    Path securityDir = Paths.get(props.securityDir()).toAbsolutePath().normalize();
    ServerTrustStore trustStore = ServerTrustStore.create(securityDir.resolve("pki"));
    try {
      return initialize(props, securityDir, trustStore);
    } catch (Exception e) {
      trustStore.close();
      throw e;
    }
  }

  private static ClientSecurity initialize(OpcUaClientProperties props, Path securityDir, ServerTrustStore trustStore)
      throws Exception {
    KeyStore keyStore =
        loadOrCreateKeyStore(securityDir, props.keystorePassword().toCharArray(), props.applicationName(), props.applicationUri());
    char[] password = props.keystorePassword().toCharArray();
    Key key = keyStore.getKey(ALIAS, password);
    if (!(key instanceof PrivateKey privateKey)) {
      throw new IllegalStateException("Keystore " + securityDir.resolve(KEYSTORE_FILE) + " has no private key '" + ALIAS + "'");
    }
    X509Certificate certificate = (X509Certificate) keyStore.getCertificate(ALIAS);
    X509Certificate[] chain =
        Arrays.stream(keyStore.getCertificateChain(ALIAS)).map(X509Certificate.class::cast).toArray(X509Certificate[]::new);
    KeyPair keyPair = new KeyPair(certificate.getPublicKey(), privateKey);

    String sanUri = CertificateUtil.getSanUri(certificate).orElse(null);
    if (!props.applicationUri().equals(sanUri)) {
      log.error(
          "The client certificate's SubjectAltName URI '{}' does not match opcua.application-uri '{}'. "
              + "Servers will reject the session (Bad_CertificateUriInvalid). Delete {} to regenerate the certificate.",
          sanUri, props.applicationUri(), securityDir.resolve(KEYSTORE_FILE));
    }
    exportCertificate(securityDir.resolve(CERTIFICATE_FILE), certificate);

    log.info(
        "Client certificate: subject='{}', SHA-1 thumbprint {}, valid until {}, ApplicationUri {}",
        certificate.getSubjectX500Principal().getName(), thumbprint(certificate), certificate.getNotAfter(), sanUri);
    log.info("Client PKI: trusted={}, rejected={}", trustStore.trustedCertsDir(), trustStore.rejectedCertsDir());

    CertificateValidator strict = null;
    if (props.trustAllServerCerts()) {
      log.warn(
          "opcua.trust-all-server-certs=true: server certificates are accepted WITHOUT validation. Use for testing only.");
    } else {
      // Unknown server certificates are written to pki/rejected/certs by the quarantine.
      strict = new DefaultClientCertificateValidator(trustStore.trustListManager(), trustStore.quarantine());
    }

    return new ClientSecurity(securityDir, trustStore, strict, keyPair, certificate, chain);
  }

  private void validateServerCertificate(List<X509Certificate> chain, String applicationUri, String[] validHostnames)
      throws UaException {
    try {
      strictValidator.validateCertificateChain(chain, applicationUri, validHostnames);
    } catch (UaException e) {
      onServerCertificateRejected(chain, applicationUri, e);
      throw e;
    }
  }

  private void onServerCertificateRejected(List<X509Certificate> chain, String applicationUri, UaException e) {
    if (chain.isEmpty()) {
      return;
    }
    X509Certificate serverCertificate = chain.get(0);
    StatusCode status = e.getStatusCode();
    boolean trustFailure = isTrustFailure(status);
    CertificateInfo info = CertificateInfo.of(serverCertificate);
    boolean canTrust = trustFailure && trustStore.issuerKnown(serverCertificate, chain);
    String hint = ConnectionFailureHints.serverCertificateHint(status, info, canTrust, applicationUri, trustStore);
    Rejection rejection = new Rejection(
        serverCertificate,
        trustFailure,
        new ServerCertificateRejection(info, statusCodeInfo(status), hint, Instant.now(), canTrust));
    lastAttemptRejection = rejection;
    pendingRejection.set(rejection);

    String key = info.thumbprint() + ":" + ConnectionFailureHints.statusName(status);
    boolean first = !key.equals(lastWarnedKey);
    lastWarnedKey = key;
    if (!first) {
      // Every reconnect attempt validates again; the full explanation is logged once per certificate and reason.
      log.debug("Server certificate [SHA-1 {}] still rejected ({})", info.thumbprint(), ConnectionFailureHints.statusName(status));
      return;
    }
    log.warn(
        "Server certificate '{}' [SHA-1 {}] was rejected by this client ({}). {}",
        info.subject(), info.thumbprint(), ConnectionFailureHints.statusName(status), hint);
  }

  /** The certificate is not trusted (or its chain cannot be built): trusting it can fix that. */
  static boolean isTrustFailure(StatusCode status) {
    long code = status.value() & 0xFFFF0000L;
    return code == StatusCodes.Bad_SecurityChecksFailed
        || code == StatusCodes.Bad_CertificateUntrusted
        || code == StatusCodes.Bad_CertificateChainIncomplete;
  }

  private static StatusCodeInfo statusCodeInfo(StatusCode status) {
    return new StatusCodeInfo(ConnectionFailureHints.statusName(status), "0x%08X".formatted(status.value()));
  }

  /** The server certificate rejected during the current connection attempt, or null. */
  public ServerCertificateRejection lastRejection() {
    Rejection r = lastAttemptRejection;
    return r == null ? null : r.info();
  }

  /** Called at the start of every connection attempt. */
  public void clearLastRejection() {
    lastAttemptRejection = null;
  }

  /**
   * The server certificate rejected at the last attempt to the current server, or null. A trust
   * failure disappears as soon as the certificate is trusted, even before the next attempt.
   */
  public ServerCertificateRejection pendingRejection() {
    Rejection r = pendingRejection.get();
    if (r == null || (r.trustFailure() && trustStore.isTrusted(r.certificate()))) {
      return null;
    }
    return r.info();
  }

  /** A session was activated, or the client now connects to another server. */
  public void clearPendingRejection() {
    pendingRejection.set(null);
  }

  /**
   * Trusts a rejected server certificate (see {@link ServerTrustStore#trust}).
   *
   * @return the trusted certificate, followed by any CA certificates added to the issuer list
   */
  public List<X509Certificate> trust(String thumbprint) {
    List<X509Certificate> trusted = trustStore.trust(thumbprint);
    X509Certificate c = trusted.get(0);
    String cas = trusted.stream().skip(1).map(ca -> ca.getSubjectX500Principal().getName()).collect(Collectors.joining("; "));
    log.info("Server certificate '{}' [SHA-1 {}] is now trusted (web UI / API){}",
        c.getSubjectX500Principal().getName(), thumbprint(c), cas.isEmpty() ? "" : "; CA certificates added to the issuer list: " + cas);
    return trusted;
  }

  /** Removes a server certificate from the trust list and puts it back into the rejected folder. */
  public X509Certificate removeTrust(String thumbprint) {
    X509Certificate c = trustStore.removeTrust(thumbprint);
    lastWarnedKey = null; // explain the next rejection of this certificate again
    log.info("Server certificate '{}' [SHA-1 {}] is no longer trusted (web UI / API) and was moved to {}. "
            + "An open session stays; the next new secure channel to that server is refused.",
        c.getSubjectX500Principal().getName(), thumbprint(c), trustStore.rejectedCertsDir());
    return c;
  }

  /** Deletes a certificate from the rejected folder. */
  public X509Certificate deleteRejected(String thumbprint) {
    X509Certificate c = trustStore.deleteRejected(thumbprint);
    log.info("Rejected server certificate '{}' [SHA-1 {}] deleted (web UI / API)",
        c.getSubjectX500Principal().getName(), thumbprint(c));
    return c;
  }

  public ServerTrustStore trustStore() {
    return trustStore;
  }

  public KeyPair keyPair() {
    return keyPair;
  }

  public X509Certificate certificate() {
    return certificate;
  }

  public X509Certificate[] certificateChain() {
    return certificateChain.clone();
  }

  public CertificateValidator certificateValidator() {
    return certificateValidator;
  }

  public Path securityDir() {
    return securityDir;
  }

  public Path certificateFile() {
    return securityDir.resolve(CERTIFICATE_FILE);
  }

  public Path trustedCertsDir() {
    return trustStore.trustedCertsDir();
  }

  public Path rejectedCertsDir() {
    return trustStore.rejectedCertsDir();
  }

  public String certificateThumbprint() {
    return thumbprint(certificate);
  }

  @Override
  public void close() {
    trustStore.close();
  }

  static String thumbprint(X509Certificate certificate) {
    try {
      return CertificateInfo.thumbprint(certificate);
    } catch (IllegalStateException e) {
      return "n/a";
    }
  }

  private static KeyStore loadOrCreateKeyStore(Path securityDir, char[] password, String applicationName, String applicationUri)
      throws Exception {
    Files.createDirectories(securityDir);
    Path keyStoreFile = securityDir.resolve(KEYSTORE_FILE);
    KeyStore keyStore = KeyStore.getInstance("PKCS12");

    if (Files.exists(keyStoreFile)) {
      try (InputStream in = Files.newInputStream(keyStoreFile)) {
        keyStore.load(in, password);
      }
      log.info("Loaded client keystore {}", keyStoreFile);
      return keyStore;
    }

    log.info("No client keystore found; generating a self-signed RSA 2048 certificate in {}", keyStoreFile);
    keyStore.load(null, password);
    KeyPair keyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    SelfSignedCertificateBuilder builder =
        new SelfSignedCertificateBuilder(keyPair)
            .setCommonName(applicationName)
            .setOrganization("OPC UA Demo")
            .setOrganizationalUnit("Client")
            .setCountryCode("US")
            .setValidityPeriod(Period.ofYears(5))
            .setApplicationUri(applicationUri);
    for (String host : localHostnames()) {
      if (host.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) {
        builder.addIpAddress(host);
      } else {
        builder.addDnsName(host);
      }
    }
    X509Certificate certificate = builder.build();
    keyStore.setKeyEntry(ALIAS, keyPair.getPrivate(), password, new X509Certificate[] {certificate});
    try (OutputStream out = Files.newOutputStream(keyStoreFile)) {
      keyStore.store(out, password);
    }
    return keyStore;
  }

  private static void exportCertificate(Path file, X509Certificate certificate) {
    try {
      Files.write(file, certificate.getEncoded());
    } catch (Exception e) {
      log.debug("Could not export client certificate to {}: {}", file, e.getMessage());
    }
  }

  /** localhost, the machine's hostname(s) and its non-loopback IPv4 addresses (for the certificate SAN). */
  static Set<String> localHostnames() {
    Set<String> hosts = new LinkedHashSet<>();
    hosts.add("localhost");
    hosts.add("127.0.0.1");
    try {
      InetAddress local = InetAddress.getLocalHost();
      hosts.add(local.getHostName());
      hosts.add(local.getCanonicalHostName());
    } catch (IOException e) {
      log.debug("Could not determine local hostname: {}", e.getMessage());
    }
    try {
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback()) {
          continue;
        }
        for (InetAddress address : Collections.list(ni.getInetAddresses())) {
          if (address instanceof java.net.Inet4Address) {
            hosts.add(address.getHostAddress());
          }
        }
      }
    } catch (IOException e) {
      log.debug("Could not enumerate network interfaces: {}", e.getMessage());
    }
    return hosts;
  }

  /** Accepts every server certificate; logs a warning once per certificate. */
  private static final class TrustAllValidator implements CertificateValidator {

    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    @Override
    public void validateCertificateChain(List<X509Certificate> chain, String applicationUri, String[] validHostnames) {
      if (!chain.isEmpty()) {
        X509Certificate certificate = chain.get(0);
        String thumbprint = thumbprint(certificate);
        if (warned.add(thumbprint)) {
          log.warn(
              "Accepting server certificate '{}' [SHA-1 {}] without validation (opcua.trust-all-server-certs=true)",
              certificate.getSubjectX500Principal().getName(), thumbprint);
        }
      }
    }
  }
}
