package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.config.OpcUaClientProperties.IdentityType;
import com.example.opcuademo.client.model.EndpointInfo;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;

/**
 * Chooses the endpoint to connect to from the result of the GetEndpoints service.
 *
 * <p>An <b>endpoint</b> is one way to reach a server: a URL plus a SecurityPolicy (algorithms), a
 * MessageSecurityMode (None, Sign, SignAndEncrypt) and the user identity tokens it accepts. A server
 * normally offers several; the client must pick one that matches its configuration.
 */
public final class EndpointSelector {

  private EndpointSelector() {}

  /**
   * Returns the endpoint with the configured policy and mode that accepts the configured identity
   * token type and uses the opc.tcp binary transport. If several match, the one with the highest
   * SecurityLevel wins.
   *
   * @throws NoMatchingEndpointException listing everything the server offers
   */
  public static EndpointDescription select(
      List<EndpointDescription> endpoints,
      SecurityPolicy policy,
      MessageSecurityMode mode,
      IdentityType identityType)
      throws NoMatchingEndpointException {

    UserTokenType tokenType =
        identityType == IdentityType.USERNAME ? UserTokenType.UserName : UserTokenType.Anonymous;

    return endpoints.stream()
        .filter(e -> e.getEndpointUrl() != null && e.getEndpointUrl().startsWith("opc.tcp://"))
        .filter(e -> policy.getUri().equals(e.getSecurityPolicyUri()))
        .filter(e -> e.getSecurityMode() == mode)
        .filter(e -> tokenTypes(e).contains(tokenType))
        .max(Comparator.comparingInt(e -> e.getSecurityLevel() == null ? 0 : e.getSecurityLevel().intValue()))
        .orElseThrow(
            () ->
                new NoMatchingEndpointException(
                    "No endpoint matches security-policy=%s, security-mode=%s, identity=%s. The server offers: %s"
                        .formatted(
                            policy.name(),
                            mode,
                            identityType,
                            endpoints.isEmpty()
                                ? "nothing (empty GetEndpoints response)"
                                : endpoints.stream().map(EndpointSelector::describe).collect(Collectors.joining("; ")))));
  }

  /** One-line description such as {@code opc.tcp://host:4840/demo [Basic256Sha256/Sign, level 3, tokens Anonymous,UserName]}. */
  public static String describe(EndpointDescription e) {
    return "%s [%s/%s, level %s, tokens %s]"
        .formatted(
            e.getEndpointUrl(),
            policyName(e.getSecurityPolicyUri()),
            e.getSecurityMode(),
            e.getSecurityLevel(),
            tokenTypes(e).stream().map(Enum::name).collect(Collectors.joining(",")));
  }

  public static EndpointInfo toInfo(EndpointDescription e) {
    return new EndpointInfo(
        e.getEndpointUrl(),
        policyName(e.getSecurityPolicyUri()),
        e.getSecurityPolicyUri(),
        String.valueOf(e.getSecurityMode()),
        e.getSecurityLevel() == null ? 0 : e.getSecurityLevel().intValue(),
        tokenTypes(e).stream().map(Enum::name).toList(),
        e.getTransportProfileUri(),
        thumbprint(e.getServerCertificate()));
  }

  static List<UserTokenType> tokenTypes(EndpointDescription e) {
    UserTokenPolicy[] policies = e.getUserIdentityTokens();
    if (policies == null) {
      return List.of();
    }
    return Arrays.stream(policies).map(UserTokenPolicy::getTokenType).distinct().toList();
  }

  static String policyName(String uri) {
    return SecurityPolicy.fromUriSafe(uri).map(Enum::name).orElse(uri);
  }

  /** SHA-1 thumbprint (hex) of a DER encoded certificate, as shown by most OPC UA tools. */
  static String thumbprint(ByteString certificate) {
    if (certificate == null || certificate.isNull() || certificate.length() == 0) {
      return null;
    }
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(certificate.bytesOrEmpty()));
    } catch (NoSuchAlgorithmException e) {
      return null;
    }
  }
}
