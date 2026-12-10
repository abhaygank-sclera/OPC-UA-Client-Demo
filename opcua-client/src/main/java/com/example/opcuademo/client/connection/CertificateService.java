package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.model.CertificateInfo;
import com.example.opcuademo.client.model.CertificateOverview;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * The web page's and REST API's view of the client PKI: this client's certificate, and trusting,
 * untrusting and deleting server certificates. Changes need {@code opcua.allow-trust-list-change}.
 */
@Service
public class CertificateService {

  private static final Pattern THUMBPRINT = Pattern.compile("^[0-9a-fA-F]{40}$");
  private static final Comparator<CertificateInfo> BY_NAME =
      Comparator.comparing(CertificateInfo::commonName, String.CASE_INSENSITIVE_ORDER).thenComparing(CertificateInfo::thumbprint);

  private final OpcUaConnectionManager connection;
  private final OpcUaClientProperties props;

  public CertificateService(OpcUaConnectionManager connection, OpcUaClientProperties props) {
    this.connection = connection;
    this.props = props;
  }

  public CertificateOverview overview() {
    ClientSecurity security = security();
    ServerTrustStore store = security.trustStore();
    return new CertificateOverview(
        CertificateInfo.of(security.certificate()),
        "/api/certificates/client",
        describe(store.trusted()),
        describe(store.issuers()),
        describe(store.rejected()),
        security.pendingRejection(),
        props.trustAllServerCerts(),
        props.allowTrustListChange(),
        store.trustedCertsDir().toString(),
        store.issuerCertsDir().toString(),
        store.rejectedCertsDir().toString());
  }

  /** The client's application instance certificate, DER encoded. */
  public byte[] clientCertificateDer() {
    try {
      return security().certificate().getEncoded();
    } catch (CertificateEncodingException e) {
      throw new IllegalStateException("Cannot encode the client certificate", e);
    }
  }

  /**
   * Trusts a rejected server certificate and, if the client is waiting to retry the connection,
   * retries it now.
   */
  public CertificateOverview trust(String thumbprint) {
    requireChangesAllowed();
    security().trust(normalize(thumbprint));
    connection.retryNow();
    return overview();
  }

  /** Removes a server certificate from the trust list (it moves back to the rejected ones). */
  public CertificateOverview removeTrust(String thumbprint) {
    requireChangesAllowed();
    security().removeTrust(normalize(thumbprint));
    return overview();
  }

  public CertificateOverview deleteRejected(String thumbprint) {
    requireChangesAllowed();
    security().deleteRejected(normalize(thumbprint));
    return overview();
  }

  private ClientSecurity security() {
    return connection.security().orElseThrow(() -> new CertificatesUnavailableException(connection.getLastError()));
  }

  private void requireChangesAllowed() {
    if (!props.allowTrustListChange()) {
      throw new CertificateChangeNotAllowedException();
    }
  }

  static String normalize(String thumbprint) {
    String t = thumbprint == null ? "" : thumbprint.strip().replace(":", "").replace(" ", "");
    if (!THUMBPRINT.matcher(t).matches()) {
      throw new IllegalArgumentException(
          "Invalid thumbprint '" + thumbprint + "': expected the SHA-1 thumbprint as 40 hex digits");
    }
    return t.toLowerCase(Locale.ROOT);
  }

  private static List<CertificateInfo> describe(List<X509Certificate> certificates) {
    return certificates.stream().map(CertificateInfo::of).sorted(BY_NAME).toList();
  }
}
