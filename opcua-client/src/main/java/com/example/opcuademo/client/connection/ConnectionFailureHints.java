package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.config.OpcUaClientProperties;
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
   *     certificate (then the problem is on the client side, not the server side)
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
      return Optional.of(
          "This client does not trust the server certificate. Move it from " + security.rejectedCertsDir()
              + " to " + security.trustedCertsDir() + " (or set opcua.trust-all-server-certs=true for testing only).");
    }
    if (code == StatusCodes.Bad_SecurityChecksFailed
        || code == StatusCodes.Bad_CertificateUntrusted
        || code == StatusCodes.Bad_CertificateInvalid
        || code == StatusCodes.Bad_CertificateIssuerRevocationUnknown
        || code == StatusCodes.Bad_CertificateRevocationUnknown) {
      return Optional.of(
          "The server rejected the client certificate (SHA-1 " + security.certificateThumbprint() + "). "
              + "On the server, move the client certificate from the server's rejected folder to its trusted folder "
              + "(demo server: security/server/pki/rejected/certs -> security/server/pki/trusted/certs; "
              + "Kepware: OPC UA Configuration Manager > Trusted Clients > Trust). "
              + "The client certificate is also exported to " + security.certificateFile() + ".");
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
