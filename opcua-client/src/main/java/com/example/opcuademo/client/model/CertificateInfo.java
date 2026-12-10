package com.example.opcuademo.client.model;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;

/**
 * An X.509 application instance certificate as shown by OPC UA tools: SHA-1 thumbprint, names,
 * validity and the SubjectAltName entries that OPC UA checks (ApplicationUri, host names).
 *
 * @param thumbprint SHA-1 of the DER encoding, 40 lowercase hex digits (the id used by the API)
 * @param commonName the CN of the subject, or the whole subject if it has none
 * @param selfSigned issued by itself (subject equals issuer and the signature verifies with its own key)
 * @param validity whether the certificate was valid when this object was created
 * @param applicationUri the URI entry of the SubjectAltName (must equal the application's ApplicationUri)
 * @param publicKey algorithm and size, e.g. "RSA 2048"
 */
public record CertificateInfo(
    String thumbprint,
    String commonName,
    String subject,
    String issuer,
    boolean selfSigned,
    String serialNumber,
    Instant notBefore,
    Instant notAfter,
    Validity validity,
    String applicationUri,
    List<String> dnsNames,
    List<String> ipAddresses,
    String publicKey,
    String signatureAlgorithm) {

  public enum Validity {
    VALID,
    EXPIRED,
    NOT_YET_VALID
  }

  public static CertificateInfo of(X509Certificate certificate) {
    return of(certificate, Instant.now());
  }

  static CertificateInfo of(X509Certificate c, Instant now) {
    Instant notBefore = c.getNotBefore().toInstant();
    Instant notAfter = c.getNotAfter().toInstant();
    Validity validity = now.isBefore(notBefore) ? Validity.NOT_YET_VALID
        : now.isAfter(notAfter) ? Validity.EXPIRED
        : Validity.VALID;
    String subject = c.getSubjectX500Principal().getName();
    return new CertificateInfo(
        thumbprint(c),
        commonName(subject),
        subject,
        c.getIssuerX500Principal().getName(),
        isSelfSigned(c),
        c.getSerialNumber().toString(16),
        notBefore,
        notAfter,
        validity,
        CertificateUtil.getSanUri(c).orElse(null),
        List.copyOf(CertificateUtil.getSanDnsNames(c)),
        List.copyOf(CertificateUtil.getSanIpAddresses(c)),
        describeKey(c.getPublicKey()),
        c.getSigAlgName());
  }

  /** SHA-1 of the DER encoding as 40 lowercase hex digits, the thumbprint most OPC UA tools show. */
  public static String thumbprint(X509Certificate certificate) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(certificate.getEncoded()));
    } catch (NoSuchAlgorithmException | CertificateEncodingException e) {
      throw new IllegalStateException("Cannot compute the certificate thumbprint", e);
    }
  }

  /** Subject equals issuer and the certificate's signature verifies with its own public key. */
  public static boolean isSelfSigned(X509Certificate certificate) {
    if (!certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())) {
      return false;
    }
    try {
      certificate.verify(certificate.getPublicKey());
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  private static String commonName(String subject) {
    try {
      for (Rdn rdn : new LdapName(subject).getRdns()) {
        if ("CN".equalsIgnoreCase(rdn.getType())) {
          return String.valueOf(rdn.getValue());
        }
      }
    } catch (InvalidNameException ignored) {
      // fall through
    }
    return subject;
  }

  private static String describeKey(PublicKey key) {
    if (key instanceof RSAPublicKey rsa) {
      return "RSA " + rsa.getModulus().bitLength();
    }
    if (key instanceof ECPublicKey ec) {
      return "EC " + ec.getParams().getOrder().bitLength();
    }
    return key.getAlgorithm();
  }
}
