package com.example.opcuademo.client.model;

import java.time.Instant;

/**
 * The server certificate this client rejected at the last connection attempt to the current
 * server. It stays until a session is activated, the server is changed, or (for a trust failure)
 * the certificate is trusted.
 *
 * @param certificate the server's own (leaf) certificate
 * @param reason why the validation failed, e.g. Bad_SecurityChecksFailed for an unknown certificate
 * @param hint what to do about it
 * @param canTrust trusting the certificate fixes the failure: it was rejected only because it is
 *     not in the trust list (and, if a CA issued it, the CA certificate is known). False for other
 *     failures such as an ApplicationUri mismatch, which trusting cannot fix.
 */
public record ServerCertificateRejection(
    CertificateInfo certificate,
    StatusCodeInfo reason,
    String hint,
    Instant rejectedAt,
    boolean canTrust) {}
