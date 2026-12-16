package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.config.OpcUaClientProperties.IdentityType;
import java.util.Arrays;
import java.util.Locale;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;

/**
 * The server the client connects to and how: endpoint URL, security policy and mode, and user
 * identity. It comes from the configuration ({@code opcua.*}) or from the Connect dialog of the web
 * page. The password is only held in memory: {@link #toString()} masks it and it is never stored.
 *
 * @param password null for a remembered target whose password has to be entered again
 */
public record ConnectionTarget(
    String endpointUrl,
    SecurityPolicy securityPolicy,
    MessageSecurityMode securityMode,
    IdentityType identityType,
    String username,
    String password) {

  /** Validates the combination; throws {@link IllegalArgumentException} with a message for the user. */
  public ConnectionTarget {
    endpointUrl = endpointUrl == null ? null : endpointUrl.trim();
    if (endpointUrl == null || !endpointUrl.matches("(?i)^opc\\.tcp://[^\\s/]+(/\\S*)?$")) {
      throw new IllegalArgumentException("The endpoint URL must look like opc.tcp://host:port/path, got '" + endpointUrl + "'");
    }
    if (securityPolicy == null || securityMode == null || identityType == null) {
      throw new IllegalArgumentException("Security policy, security mode and identity type are required");
    }
    if (securityMode == MessageSecurityMode.Invalid) {
      throw new IllegalArgumentException("Security mode Invalid cannot be used");
    }
    if ((securityPolicy == SecurityPolicy.None) != (securityMode == MessageSecurityMode.None)) {
      throw new IllegalArgumentException("The security mode must be None exactly when the security policy is None");
    }
    if (identityType == IdentityType.USERNAME) {
      if (username == null || username.isBlank()) {
        throw new IllegalArgumentException("A user name is required for the username identity");
      }
    } else {
      username = null;
      password = null;
    }
  }

  /** The target configured in {@code opcua.*} (application.yml, .env). */
  public static ConnectionTarget of(OpcUaClientProperties props) {
    return new ConnectionTarget(
        props.endpointUrl(),
        props.securityPolicy(),
        props.securityMode(),
        props.identity().type(),
        props.identity().username(),
        props.identity().password());
  }

  /**
   * Parses the names the web page sends: a policy name such as {@code Basic256Sha256} or its URI, a
   * mode such as {@code SignAndEncrypt}, and {@code anonymous} or {@code username}.
   */
  public static ConnectionTarget parse(
      String endpointUrl, String policy, String mode, String identity, String username, String password) {
    return new ConnectionTarget(
        endpointUrl, securityPolicy(policy), securityMode(mode), identityType(identity), username, password);
  }

  static SecurityPolicy securityPolicy(String text) {
    String value = text == null || text.isBlank() ? "None" : text.trim();
    return Arrays.stream(SecurityPolicy.values())
        .filter(p -> p.name().equalsIgnoreCase(value) || p.getUri().equals(value))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Unknown security policy '" + text + "'; one of "
            + Arrays.toString(SecurityPolicy.values())));
  }

  static MessageSecurityMode securityMode(String text) {
    String value = text == null || text.isBlank() ? "None" : text.trim();
    return Arrays.stream(MessageSecurityMode.values())
        .filter(m -> m != MessageSecurityMode.Invalid && m.name().equalsIgnoreCase(value))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Unknown security mode '" + text + "'; one of None, Sign, SignAndEncrypt"));
  }

  static IdentityType identityType(String text) {
    String value = text == null || text.isBlank() ? "ANONYMOUS" : text.trim().toUpperCase(Locale.ROOT);
    try {
      return IdentityType.valueOf(value);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Unknown identity type '" + text + "'; one of anonymous, username");
    }
  }

  /** A username identity without a known password, e.g. one remembered from an earlier run. */
  public boolean needsPassword() {
    return identityType == IdentityType.USERNAME && password == null;
  }

  public ConnectionTarget withPassword(String newPassword) {
    return new ConnectionTarget(endpointUrl, securityPolicy, securityMode, identityType, username, newPassword);
  }

  public ConnectionTarget withoutPassword() {
    return withPassword(null);
  }

  /** Same server: the same endpoint URL, ignoring the case of scheme and host and a trailing slash. */
  public boolean sameServer(ConnectionTarget other) {
    return other != null && sameServer(endpointUrl, other.endpointUrl);
  }

  /** Whether two endpoint URLs name the same server: scheme and host compared without case. */
  public static boolean sameServer(String a, String b) {
    return a != null && b != null && normalized(a.trim()).equals(normalized(b.trim()));
  }

  private static String normalized(String url) {
    String u = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    int pathStart = u.indexOf('/', "opc.tcp://".length());
    return pathStart < 0 ? u.toLowerCase(Locale.ROOT) : u.substring(0, pathStart).toLowerCase(Locale.ROOT) + u.substring(pathStart);
  }

  /** One line for logs and the API, never with the password. */
  public String describe() {
    return endpointUrl + " (" + securityPolicy.name() + " / " + securityMode + ", "
        + (identityType == IdentityType.USERNAME ? "user " + username : "anonymous") + ")";
  }

  @Override
  public String toString() {
    return "ConnectionTarget[endpointUrl=%s, securityPolicy=%s, securityMode=%s, identityType=%s, username=%s, password=%s]"
        .formatted(endpointUrl, securityPolicy, securityMode, identityType, username, password == null ? null : "****");
  }
}
