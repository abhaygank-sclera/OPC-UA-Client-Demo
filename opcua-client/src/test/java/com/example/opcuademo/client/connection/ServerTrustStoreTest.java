package com.example.opcuademo.client.connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.opcuademo.client.model.CertificateInfo;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultClientCertificateValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The trust list behind the Certificates dialog, with the same Milo validator the client uses: a
 * rejected certificate can be trusted, untrusted and deleted, and the validator sees each change at
 * once.
 */
class ServerTrustStoreTest {

  private static final String[] HOSTNAMES = {"localhost"};

  @TempDir Path dir;
  private Path pki;
  private ServerTrustStore store;
  private CertificateValidator validator;

  @BeforeEach
  void open() throws IOException {
    pki = dir.resolve("pki");
    store = ServerTrustStore.create(pki);
    validator = new DefaultClientCertificateValidator(store.trustListManager(), store.quarantine());
  }

  @AfterEach
  void close() {
    store.close();
  }

  @Test
  void createsThePkiFolders() {
    for (String folder : List.of("trusted/certs", "trusted/crl", "issuer/certs", "issuer/crl", "rejected/certs")) {
      assertThat(pki.resolve(folder)).isDirectory();
    }
    assertThat(store.trustedCertsDir()).isEqualTo(pki.resolve("trusted").resolve("certs"));
    assertThat(store.issuerCertsDir()).isEqualTo(pki.resolve("issuer").resolve("certs"));
    assertThat(store.rejectedCertsDir()).isEqualTo(pki.resolve("rejected").resolve("certs"));
  }

  @Test
  void unknownServerCertificateIsQuarantinedAndAcceptedAsSoonAsItIsTrusted() throws Exception {
    X509Certificate server = TestCertificates.selfSigned("Test Server", "urn:test:server");
    String thumbprint = CertificateInfo.thumbprint(server);

    assertThatThrownBy(() -> validator.validateCertificateChain(List.of(server), "urn:test:server", HOSTNAMES))
        .isInstanceOfSatisfying(UaException.class, e -> {
          assertThat(e.getStatusCode().value()).isEqualTo(StatusCodes.Bad_SecurityChecksFailed);
          assertThat(ClientSecurity.isTrustFailure(e.getStatusCode())).isTrue();
        });
    assertThat(store.rejected()).containsExactly(server);
    assertThat(store.issuerKnown(server, List.of(server))).isTrue();

    assertThat(store.trust(thumbprint.toUpperCase())).containsExactly(server);

    assertThat(store.trusted()).containsExactly(server);
    assertThat(store.isTrusted(server)).isTrue();
    assertThat(store.rejected()).isEmpty();
    assertThat(files(store.rejectedCertsDir())).isEmpty();
    assertThat(files(store.trustedCertsDir())).hasSize(1);
    validator.validateCertificateChain(List.of(server), "urn:test:server", HOSTNAMES); // no restart, no wait

    assertThat(store.trust(thumbprint)).containsExactly(server); // trusting again changes nothing
    assertThat(store.trusted()).containsExactly(server);
  }

  @Test
  void removedTrustMovesTheCertificateBackToRejectedAndDeleteRemovesIt() throws Exception {
    X509Certificate server = TestCertificates.selfSigned("Test Server", "urn:test:server");
    String thumbprint = CertificateInfo.thumbprint(server);
    store.quarantine().addRejectedCertificate(server);
    store.trust(thumbprint);

    assertThat(store.removeTrust(thumbprint)).isEqualTo(server);

    assertThat(store.trusted()).isEmpty();
    assertThat(files(store.trustedCertsDir())).isEmpty();
    assertThat(store.rejected()).containsExactly(server);
    assertThatThrownBy(() -> validator.validateCertificateChain(List.of(server), "urn:test:server", HOSTNAMES))
        .isInstanceOf(UaException.class);

    assertThat(store.deleteRejected(thumbprint)).isEqualTo(server);

    assertThat(store.rejected()).isEmpty();
    assertThat(files(store.rejectedCertsDir())).isEmpty();
  }

  @Test
  void certificateQuarantinedAgainAfterItWasTrustedIsNotListedAsRejected() throws Exception {
    X509Certificate server = TestCertificates.selfSigned("Test Server", "urn:test:server");
    String thumbprint = CertificateInfo.thumbprint(server);
    store.quarantine().addRejectedCertificate(server);
    store.trust(thumbprint);

    store.quarantine().addRejectedCertificate(server); // a validation that was still running

    assertThat(store.rejected()).isEmpty();
    assertThat(store.trust(thumbprint)).containsExactly(server);
    assertThat(files(store.rejectedCertsDir())).isEmpty();
  }

  @Test
  void trustingACertificateIssuedByACaAlsoAddsTheCaOfItsChainToTheIssuers() throws Exception {
    KeyPair caKeys = TestCertificates.keyPair();
    X509Certificate ca = TestCertificates.ca("Plant CA", caKeys);
    X509Certificate server = TestCertificates.issuedBy(ca, caKeys.getPrivate(), "Plant Server", "urn:test:plant", TestCertificates.keyPair());
    List<X509Certificate> chain = List.of(server, ca);

    assertThatThrownBy(() -> validator.validateCertificateChain(chain, "urn:test:plant", HOSTNAMES))
        .isInstanceOfSatisfying(UaException.class, e -> assertThat(ClientSecurity.isTrustFailure(e.getStatusCode())).isTrue());
    assertThat(store.rejected()).containsExactlyInAnyOrder(server, ca);
    assertThat(store.issuerKnown(server, chain)).isTrue();

    assertThat(store.trust(CertificateInfo.thumbprint(server))).containsExactly(server, ca);

    assertThat(store.trusted()).containsExactly(server);
    assertThat(store.issuers()).containsExactly(ca);
    assertThat(store.rejected()).isEmpty();
    validator.validateCertificateChain(chain, "urn:test:plant", HOSTNAMES);
  }

  @Test
  void issuerIsUnknownWhenTheServerDoesNotSendItsCaAndTheClientDoesNotHaveIt() throws Exception {
    KeyPair caKeys = TestCertificates.keyPair();
    X509Certificate ca = TestCertificates.ca("Plant CA", caKeys);
    X509Certificate server = TestCertificates.issuedBy(ca, caKeys.getPrivate(), "Plant Server", "urn:test:plant", TestCertificates.keyPair());

    assertThat(store.issuerKnown(server, List.of(server))).isFalse();
    assertThat(store.issuerKnown(server, List.of(server, ca))).isTrue();

    store.trustListManager().addIssuerCertificate(ca); // the operator put the CA into pki/issuer/certs
    assertThat(store.issuerKnown(server, List.of(server))).isTrue();
  }

  @Test
  void unknownThumbprintsAreReported() {
    String unknown = "0".repeat(40);

    assertThatThrownBy(() -> store.trust(unknown)).isInstanceOf(CertificateNotFoundException.class).hasMessageContaining(unknown);
    assertThatThrownBy(() -> store.removeTrust(unknown)).isInstanceOf(CertificateNotFoundException.class);
    assertThatThrownBy(() -> store.deleteRejected(unknown)).isInstanceOf(CertificateNotFoundException.class);
  }

  private static List<Path> files(Path folder) {
    try (Stream<Path> files = Files.list(folder)) {
      return files.filter(Files::isRegularFile).toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
