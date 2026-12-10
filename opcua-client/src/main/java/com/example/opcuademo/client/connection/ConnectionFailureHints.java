package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.model.CertificateInfo;
import com.example.opcuademo.client.model.ServerCertificateRejection;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.channels.UnresolvedAddressException;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;

/** Turns connection failures into short descriptions and actionable hints for the log. */
public final class ConnectionFailureHints {

  private ConnectionFailureHints() {}

  /** Strips ExecutionException / CompletionException wrappers. */
  public static Throwable unwrap(Throwable t) {
    Throwable current = t;
    while ((current instanceof ExecutionException || current instanceof CompletionException)
        && current.getCause() != null) {
      current = current.getCause();
    }
    return current;
  }

  /** The first OPC UA StatusCode found in the cause chain. */
  public static Optional<StatusCode> statusCode(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof UaException ua) {
        return Optional.of(ua.getStatusCode());
      }
      if (c.getCause() == c) {
        break;
      }
    }
    return Optional.empty();
  }

  public static String describe(Throwable t) {
    Throwable cause = unwrap(t);
    String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    return statusCode(cause)
        .map(sc -> statusName(sc) + (message.contains(statusName(sc)) ? "" : " - " + message))
        .orElse(cause.getClass().getSimpleName() + ": " + message);
  }

  /**
   * An actionable hint for the most common failures, or empty.
   *
   * @param target the server and settings of the failed attempt (configured or from the web UI)
   * @param clientRejectedServerCertificate true if our own validator just rejected the server
   *     certificate (then the problem is on the client side, not the server side; the hint is the
   *     one of {@link ClientSecurity#lastRejection()})
   */
  public static Optional<String> hint(
      Throwable t, ConnectionTarget target, OpcUaClientProperties props, ClientSecurity security,
      boolean clientRejectedServerCertificate) {

    Throwable cause = unwrap(t);
    Optional<StatusCode> status = statusCode(cause);

    if (status.isEmpty()) {
      if (hasCause(cause, ConnectException.class)
          || hasCause(cause, UnknownHostException.class)
          || hasCause(cause, UnresolvedAddressException.class)
          || hasCause(cause, TimeoutException.class)) {
        return Optional.of(
            "The server is not reachable at " + target.endpointUrl()
                + ". Is it running, is host/port correct and is the port open in the firewall? In Docker, localhost "
                + "is the container itself: use host.docker.internal or the machine name.");
      }
      return Optional.empty();
    }

    long code = status.get().value() & 0xFFFF0000L; // ignore the info bits

    if (clientRejectedServerCertificate) {
      ServerCertificateRejection rejection = security.lastRejection();
      if (rejection != null) {
        return Optional.of(rejection.hint());
      }
    }
    if (code == StatusCodes.Bad_SecurityChecksFailed
        || code == StatusCodes.Bad_CertificateUntrusted
        || code == StatusCodes.Bad_CertificateInvalid
        || code == StatusCodes.Bad_CertificateIssuerRevocationUnknown
        || code == StatusCodes.Bad_CertificateRevocationUnknown) {
      return Optional.of(
          "The server rejected the client certificate (SHA-1 " + security.certificateThumbprint() + "). "
              + "Trust it on the server (Prosys: Certificates tab, select the client, Trust; "
              + "Kepware: OPC UA Configuration Manager > Trusted Clients > Trust; demo server: move it from "
              + "security/server/pki/rejected/certs to security/server/pki/trusted/certs). "
              + "The client certificate is exported to " + security.certificateFile()
              + " and can be downloaded in the web UI (Server > Certificates...) or from GET /api/certificates/client.");
    }
    if (code == StatusCodes.Bad_CertificateUriInvalid) {
      return Optional.of(
          "The ApplicationUri does not match the certificate's SubjectAltName. Check opcua.application-uri ("
              + props.applicationUri() + ") or delete the client keystore in " + security.securityDir()
              + " to regenerate it.");
    }
    if (code == StatusCodes.Bad_CertificateTimeInvalid) {
      return Optional.of("A certificate is expired or not yet valid. Check the system clocks and certificate validity.");
    }
    if (code == StatusCodes.Bad_IdentityTokenRejected
        || code == StatusCodes.Bad_IdentityTokenInvalid
        || code == StatusCodes.Bad_UserAccessDenied) {
      return Optional.of(
          "The server rejected the user identity (" + target.identityType()
              + (target.username() == null ? "" : " '" + target.username() + "'")
              + "). Check the user name and password (Connect dialog or opcua.identity.*) and that the user exists "
              + "on the server.");
    }
    if (code == StatusCodes.Bad_TcpEndpointUrlInvalid) {
      return Optional.of("The server does not know the endpoint path. Check the path of the endpoint URL ("
          + target.endpointUrl() + ").");
    }
    if (code == StatusCodes.Bad_SecurityPolicyRejected || code == StatusCodes.Bad_SecurityModeRejected) {
      return Optional.of("The server rejected the security policy/mode (" + target.securityPolicy().name() + " / "
          + target.securityMode() + "). Pick one the server offers (Connect dialog: Get endpoints, or GET /api/endpoints).");
    }
    if (code == StatusCodes.Bad_Timeout || code == StatusCodes.Bad_ConnectionRejected
        || code == StatusCodes.Bad_ConnectionClosed) {
      return Optional.of("The server is not reachable or closed the connection (" + target.endpointUrl() + ").");
    }
    return Optional.empty();
  }

  /**
   * What to do about a server certificate this client rejected.
   *
   * @param canTrust trusting the certificate would fix the failure
   * @param expectedApplicationUri the server's ApplicationUri the certificate was checked against (null
   *     when the check ran while opening the secure channel)
   */
  public static String serverCertificateHint(
      StatusCode status, CertificateInfo certificate, boolean canTrust, String expectedApplicationUri,
      ServerTrustStore trustStore) {
    long code = status.value() & 0xFFFF0000L;
    if (ClientSecurity.isTrustFailure(status)) {
      if (canTrust) {
        return "This client does not trust the server certificate. Compare its SHA-1 thumbprint with the one the server "
            + "shows, then trust it: Server > Certificates... in the web UI, POST /api/certificates/trust, or move the file "
            + "from " + trustStore.rejectedCertsDir() + " to " + trustStore.trustedCertsDir()
            + " (opcua.trust-all-server-certs=true skips the check, for testing only).";
      }
      return "The server certificate was issued by '" + certificate.issuer() + "', whose CA certificate this client does "
          + "not have and the server did not send. Put the CA certificate into " + trustStore.issuerCertsDir() + " (or into "
          + trustStore.trustedCertsDir() + " to trust everything that CA issues), then trust the server certificate.";
    }
    if (code == StatusCodes.Bad_CertificateUriInvalid) {
      return "The URI in the server certificate's SubjectAltName ("
          + (certificate.applicationUri() == null ? "none" : "'" + certificate.applicationUri() + "'")
          + ") does not match the server's ApplicationUri"
          + (expectedApplicationUri == null ? "" : " '" + expectedApplicationUri + "'")
          + ". Trusting the certificate does not help: the server needs a certificate issued for its ApplicationUri.";
    }
    if (code == StatusCodes.Bad_CertificateTimeInvalid || code == StatusCodes.Bad_CertificateIssuerTimeInvalid) {
      return "The server certificate or its CA is expired or not yet valid (server certificate valid from "
          + certificate.notBefore() + " to " + certificate.notAfter()
          + "). Check the clocks of both machines, or renew the certificate on the server.";
    }
    if (code == StatusCodes.Bad_CertificateHostNameInvalid) {
      return "The host name of the endpoint URL is not one of the server certificate's host names "
          + certificate.dnsNames() + " / " + certificate.ipAddresses()
          + ". Connect with a host name the certificate contains, or renew the certificate on the server.";
    }
    if (code == StatusCodes.Bad_CertificateRevoked || code == StatusCodes.Bad_CertificateIssuerRevoked) {
      return "The server certificate or its CA is revoked by a CRL in this client's trust list.";
    }
    if (code == StatusCodes.Bad_CertificateRevocationUnknown || code == StatusCodes.Bad_CertificateIssuerRevocationUnknown) {
      return "The revocation status of the server certificate is unknown: put the CA's CRL into "
          + trustStore.issuerCertsDir().resolveSibling("crl") + " or " + trustStore.trustedCertsDir().resolveSibling("crl") + ".";
    }
    if (code == StatusCodes.Bad_CertificateUseNotAllowed || code == StatusCodes.Bad_CertificateIssuerUseNotAllowed) {
      return "The key usage of the server certificate does not allow its use as an OPC UA application instance "
          + "certificate. Renew the certificate on the server.";
    }
    return "The server certificate failed validation (" + statusName(status) + "). Look at it in the web UI "
        + "(Server > Certificates...).";
  }

  public static String statusName(StatusCode sc) {
    return StatusCodes.lookup(sc.value() & 0xFFFF0000L).map(a -> a[0]).orElse("0x%08X".formatted(sc.value()));
  }

  private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (type.isInstance(c)) {
        return true;
      }
      if (c.getCause() == c) {
        break;
      }
    }
    return false;
  }
}
