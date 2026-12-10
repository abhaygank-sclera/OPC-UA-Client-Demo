package com.example.opcuademo.client.model;

import java.util.List;

/**
 * Body of {@code GET /api/certificates}: this client's certificate and its trust list for server
 * certificates.
 *
 * @param clientCertificate the application instance certificate of this client, to be trusted by servers
 * @param clientCertificateUrl where to download it (DER)
 * @param trusted trusted server (or CA) certificates, {@code pki/trusted/certs}
 * @param issuers CA certificates used only to build chains, {@code pki/issuer/certs}
 * @param rejected server certificates that failed the trust check, {@code pki/rejected/certs}
 * @param pendingRejection the server certificate rejected at the last connection attempt, or null
 * @param trustAllServerCerts {@code opcua.trust-all-server-certs}: validation is skipped entirely
 * @param changesAllowed {@code opcua.allow-trust-list-change}: the API may change the trust list
 */
public record CertificateOverview(
    CertificateInfo clientCertificate,
    String clientCertificateUrl,
    List<CertificateInfo> trusted,
    List<CertificateInfo> issuers,
    List<CertificateInfo> rejected,
    ServerCertificateRejection pendingRejection,
    boolean trustAllServerCerts,
    boolean changesAllowed,
    String trustedDir,
    String issuerDir,
    String rejectedDir) {}
