package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.model.CertificateInfo;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.CertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.FileBasedTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.TrustListManager;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The client's trust list for server certificates, below {@code <security-dir>/pki}:
 * {@code trusted/certs}, {@code issuer/certs} and the quarantine {@code rejected/certs}, where the
 * validator puts certificates that failed the trust check.
 *
 * <p>Wraps Milo's {@link FileBasedTrustListManager}, which watches its folders (files moved by hand
 * are picked up too) and applies changes made here at once, and {@link
 * FileBasedCertificateQuarantine}, which reads its folder on every call. Certificates are found by
 * their SHA-1 thumbprint, computed from the decoded certificate: the quarantine does not name its
 * files by thumbprint.
 */
public final class ServerTrustStore implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(ServerTrustStore.class);
  private static final int MAX_CHAIN_LENGTH = 10;

  private final FileBasedTrustListManager trustList;
  private final FileBasedCertificateQuarantine quarantine;
  private final Path trustedCertsDir;
  private final Path issuerCertsDir;
  private final Path rejectedCertsDir;

  private ServerTrustStore(FileBasedTrustListManager trustList, FileBasedCertificateQuarantine quarantine, Path pkiDir) {
    this.trustList = trustList;
    this.quarantine = quarantine;
    this.trustedCertsDir = pkiDir.resolve("trusted").resolve("certs");
    this.issuerCertsDir = pkiDir.resolve("issuer").resolve("certs");
    this.rejectedCertsDir = pkiDir.resolve("rejected").resolve("certs");
  }

  /** Creates the PKI folders below {@code pkiDir} if needed and loads the trust list. */
  public static ServerTrustStore create(Path pkiDir) throws IOException {
    Path rejected = pkiDir.resolve("rejected").resolve("certs");
    Files.createDirectories(rejected);
    FileBasedTrustListManager trustList = FileBasedTrustListManager.createAndInitialize(pkiDir);
    try {
      return new ServerTrustStore(trustList, FileBasedCertificateQuarantine.create(rejected), pkiDir);
    } catch (IOException | RuntimeException e) {
      trustList.close();
      throw e;
    }
  }

  /** For the certificate validator. */
  TrustListManager trustListManager() {
    return trustList;
  }

  /** For the certificate validator. */
  CertificateQuarantine quarantine() {
    return quarantine;
  }

  public List<X509Certificate> trusted() {
    return List.copyOf(trustList.getTrustedCertificates());
  }

  public List<X509Certificate> issuers() {
    return List.copyOf(trustList.getIssuerCertificates());
  }

  /**
   * Rejected certificates, without those that are trusted by now: a validation that was already
   * running when a certificate was trusted may put it back into the quarantine.
   */
  public List<X509Certificate> rejected() {
    List<X509Certificate> trusted = trusted();
    return quarantine.getRejectedCertificates().stream().filter(c -> !trusted.contains(c)).toList();
  }

  public boolean isTrusted(X509Certificate certificate) {
    return trustList.getTrustedCertificates().contains(certificate);
  }

  /**
   * True if {@code certificate} is self-signed, or the certificate of the CA that issued it is in
   * {@code chain} (as sent by the server), in the issuer list or in the trusted list. Only then can
   * trusting it make the validation pass.
   */
  public boolean issuerKnown(X509Certificate certificate, List<X509Certificate> chain) {
    if (CertificateInfo.isSelfSigned(certificate)) {
      return true;
    }
    List<X509Certificate> candidates = new ArrayList<>(chain);
    candidates.addAll(issuers());
    candidates.addAll(trusted());
    return candidates.stream().anyMatch(ca -> issuedBy(certificate, ca));
  }

  /**
   * Trusts a rejected certificate: it moves to {@code trusted/certs}. If a CA issued it and the CA
   * certificates are in the quarantine too (the validator quarantines the whole chain the server
   * sent), they move to {@code issuer/certs}, so the chain can be built. Trusting a certificate that
   * is already trusted changes nothing.
   *
   * @return the trusted certificate, followed by the CA certificates added to the issuer list
   * @throws CertificateNotFoundException if no rejected or trusted certificate has this thumbprint
   */
  public synchronized List<X509Certificate> trust(String thumbprint) {
    List<X509Certificate> rejected = quarantine.getRejectedCertificates();
    X509Certificate certificate = find(rejected, thumbprint)
        .or(() -> find(trusted(), thumbprint))
        .orElseThrow(() -> new CertificateNotFoundException("rejected", thumbprint));

    List<X509Certificate> cas = issuingCas(certificate, rejected);
    if (!isTrusted(certificate)) {
      trustList.addTrustedCertificate(certificate);
    }
    List<X509Certificate> knownIssuers = issuers();
    for (X509Certificate ca : cas) {
      if (!knownIssuers.contains(ca)) {
        trustList.addIssuerCertificate(ca);
      }
    }
    quarantine.removeRejectedCertificate(certificate);
    cas.forEach(quarantine::removeRejectedCertificate);

    List<X509Certificate> result = new ArrayList<>();
    result.add(certificate);
    result.addAll(cas);
    return result;
  }

  /**
   * Removes a certificate from the trusted list and puts it back into the quarantine, so the change
   * can be undone with {@link #trust}. It applies to new secure channels; an open one stays.
   *
   * @throws CertificateNotFoundException if no trusted certificate has this thumbprint
   */
  public synchronized X509Certificate removeTrust(String thumbprint) {
    X509Certificate certificate = find(trusted(), thumbprint)
        .orElseThrow(() -> new CertificateNotFoundException("trusted", thumbprint));
    try {
      trustList.removeTrustedCertificate(CertificateUtil.thumbprint(certificate));
    } catch (UaException e) {
      throw new IllegalStateException("Cannot compute the thumbprint of " + thumbprint, e);
    }
    quarantine.addRejectedCertificate(certificate);
    return certificate;
  }

  /**
   * Deletes a certificate from the quarantine. If the client keeps connecting to that server, the
   * next attempt puts it back.
   *
   * @throws CertificateNotFoundException if no rejected certificate has this thumbprint
   */
  public synchronized X509Certificate deleteRejected(String thumbprint) {
    X509Certificate certificate = find(quarantine.getRejectedCertificates(), thumbprint)
        .orElseThrow(() -> new CertificateNotFoundException("rejected", thumbprint));
    quarantine.removeRejectedCertificate(certificate);
    return certificate;
  }

  public Path trustedCertsDir() {
    return trustedCertsDir;
  }

  public Path issuerCertsDir() {
    return issuerCertsDir;
  }

  public Path rejectedCertsDir() {
    return rejectedCertsDir;
  }

  @Override
  public void close() {
    try {
      trustList.close();
    } catch (IOException e) {
      log.debug("Error closing the trust list manager", e);
    }
  }

  private static Optional<X509Certificate> find(List<X509Certificate> certificates, String thumbprint) {
    return certificates.stream()
        .filter(c -> CertificateInfo.thumbprint(c).equalsIgnoreCase(thumbprint))
        .findFirst();
  }

  /** The CA certificates among {@code candidates} that issued {@code certificate}, nearest first. */
  private static List<X509Certificate> issuingCas(X509Certificate certificate, List<X509Certificate> candidates) {
    List<X509Certificate> cas = new ArrayList<>();
    X509Certificate current = certificate;
    while (!CertificateInfo.isSelfSigned(current) && cas.size() < MAX_CHAIN_LENGTH) {
      X509Certificate child = current;
      Optional<X509Certificate> issuer = candidates.stream()
          .filter(ca -> !ca.equals(child) && !cas.contains(ca) && issuedBy(child, ca))
          .findFirst();
      if (issuer.isEmpty()) {
        break;
      }
      cas.add(issuer.get());
      current = issuer.get();
    }
    return cas;
  }

  private static boolean issuedBy(X509Certificate certificate, X509Certificate ca) {
    if (!certificate.getIssuerX500Principal().equals(ca.getSubjectX500Principal())) {
      return false;
    }
    try {
      certificate.verify(ca.getPublicKey());
      return true;
    } catch (Exception e) {
      return false;
    }
  }
}
