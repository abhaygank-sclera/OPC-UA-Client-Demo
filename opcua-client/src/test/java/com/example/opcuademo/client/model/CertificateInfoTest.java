package com.example.opcuademo.client.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.connection.TestCertificates;
import com.example.opcuademo.client.model.CertificateInfo.Validity;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CertificateInfoTest {

  private static X509Certificate server;

  @BeforeAll
  static void createCertificate() throws Exception {
    server = TestCertificates.selfSigned("Test Server", "urn:test:server");
  }

  @Test
  void mapsNamesSubjectAltNamesAndKey() {
    CertificateInfo info = CertificateInfo.of(server);

    assertThat(info.commonName()).isEqualTo("Test Server");
    assertThat(info.subject()).contains("CN=Test Server").contains("O=Test");
    assertThat(info.issuer()).isEqualTo(info.subject());
    assertThat(info.selfSigned()).isTrue();
    assertThat(info.applicationUri()).isEqualTo("urn:test:server");
    assertThat(info.dnsNames()).containsExactly("plant-host");
    assertThat(info.ipAddresses()).containsExactly("10.1.2.3");
    assertThat(info.publicKey()).isEqualTo("RSA 2048");
    assertThat(info.signatureAlgorithm()).isEqualToIgnoringCase("SHA256withRSA");
    assertThat(info.serialNumber()).matches("[0-9a-f]+");
    assertThat(info.notBefore()).isEqualTo(server.getNotBefore().toInstant());
    assertThat(info.notAfter()).isEqualTo(server.getNotAfter().toInstant());
    assertThat(info.validity()).isEqualTo(Validity.VALID);
  }

  @Test
  void thumbprintIsTheSha1OfTheDerEncodingAsMiloComputesIt() throws Exception {
    String milo = HexFormat.of().formatHex(CertificateUtil.thumbprint(server).bytesOrEmpty());

    assertThat(CertificateInfo.of(server).thumbprint()).isEqualTo(milo).matches("[0-9a-f]{40}");
  }

  @Test
  void validityIsJudgedAtTheGivenTime() {
    assertThat(CertificateInfo.of(server, server.getNotBefore().toInstant().minusSeconds(60)).validity())
        .isEqualTo(Validity.NOT_YET_VALID);
    assertThat(CertificateInfo.of(server, server.getNotAfter().toInstant().plusSeconds(60)).validity())
        .isEqualTo(Validity.EXPIRED);
  }

  @Test
  void certificateIssuedByACaIsNotSelfSigned() throws Exception {
    KeyPair caKeys = TestCertificates.keyPair();
    X509Certificate ca = TestCertificates.ca("Test CA", caKeys);
    X509Certificate issued = TestCertificates.issuedBy(ca, caKeys.getPrivate(), "Plant Server", "urn:test:plant", TestCertificates.keyPair());

    CertificateInfo info = CertificateInfo.of(issued);

    assertThat(info.selfSigned()).isFalse();
    assertThat(info.issuer()).isEqualTo(ca.getSubjectX500Principal().getName()).contains("CN=Test CA");
    assertThat(info.commonName()).isEqualTo("Plant Server");
    assertThat(info.applicationUri()).isEqualTo("urn:test:plant");
    assertThat(CertificateInfo.of(ca).selfSigned()).isTrue();
  }
}
