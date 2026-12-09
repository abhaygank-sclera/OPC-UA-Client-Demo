package com.example.opcuademo.server;

import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.List;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.CertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.TrustListManager;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * DEMO ONLY. Wraps the regular server-side certificate validator: when a client presents a
 * certificate that is not (yet) trusted, the certificate is added to {@code pki/trusted/certs} and
 * validation is run again, so the remaining checks (validity period, application URI) still apply.
 *
 * <p>This removes the manual "move the client certificate from rejected to trusted" step and must
 * never be used in production, because it lets any client open a secure channel.
 */
final class AutoTrustCertificateValidator implements CertificateValidator {

  private static final Logger log = LoggerFactory.getLogger(AutoTrustCertificateValidator.class);

  private final CertificateValidator delegate;
  private final TrustListManager trustListManager;
  private final CertificateQuarantine quarantine;

  AutoTrustCertificateValidator(
      CertificateValidator delegate,
      TrustListManager trustListManager,
      CertificateQuarantine quarantine) {
    this.delegate = delegate;
    this.trustListManager = trustListManager;
    this.quarantine = quarantine;
  }

  @Override
  public void validateCertificateChain(
      List<X509Certificate> certificateChain,
      String applicationUri,
      String[] validHostnames)
      throws UaException {

    try {
      delegate.validateCertificateChain(certificateChain, applicationUri, validHostnames);
    } catch (UaException e) {
      long code = e.getStatusCode().value();
      boolean untrusted =
          code == StatusCodes.Bad_CertificateUntrusted
              || code == StatusCodes.Bad_SecurityChecksFailed
              || code == StatusCodes.Bad_CertificateChainIncomplete;
      if (!untrusted || certificateChain.isEmpty()) {
        throw e;
      }

      X509Certificate certificate = certificateChain.get(0);
      log.warn(
          "DEMO MODE (demo.auto-trust-clients=true): auto-trusting client certificate '{}' "
              + "[SHA-1 thumbprint {}]. Do NOT use auto-trust in production: it accepts any client.",
          certificate.getSubjectX500Principal().getName(),
          thumbprint(certificate));

      trustListManager.addTrustedCertificate(certificate);
      quarantine.removeRejectedCertificate(certificate);

      delegate.validateCertificateChain(certificateChain, applicationUri, validHostnames);
    }
  }

  private static String thumbprint(X509Certificate certificate) {
    try {
      return HexFormat.of().formatHex(CertificateUtil.thumbprint(certificate).bytesOrEmpty());
    } catch (Exception e) {
      return "n/a";
    }
  }
}
