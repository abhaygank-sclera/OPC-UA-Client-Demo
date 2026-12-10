package com.example.opcuademo.client.model;

import java.time.Instant;
import java.util.List;

/**
 * Snapshot of the connection for {@code GET /api/connection}. Never contains passwords.
 *
 * <p>{@code configuredEndpointUrl}, the security settings and the identity describe the server the
 * client is set to connect to right now: the configured one ({@code targetSource}
 * "configuration") or the one chosen in the web page's Connect dialog ("web UI").
 * {@code defaultEndpointUrl} is always the configured {@code opcua.endpoint-url}.
 * {@code endpointUrl} is the URL of the endpoint actually selected. {@code serverStartTime} is the
 * server's ServerStatus.StartTime (null if not reported); it changes when the server restarts.
 * {@code rejectedServerCertificate} is set while the last attempt failed because this client did
 * not accept the server certificate (see {@code GET /api/certificates}).
 */
public record ConnectionInfo(
    ConnectionState state,
    String configuredEndpointUrl,
    String endpointUrl,
    String securityPolicy,
    String securityMode,
    String identityType,
    String username,
    String applicationUri,
    String sessionId,
    String sessionName,
    Instant connectedSince,
    long reconnects,
    String lastError,
    Instant nextRetryAt,
    ServerCertificateRejection rejectedServerCertificate,
    List<String> namespaceArray,
    Instant serverStartTime,
    String defaultEndpointUrl,
    String targetSource,
    boolean endpointChangeAllowed,
    SubscriptionInfo subscription) {}
