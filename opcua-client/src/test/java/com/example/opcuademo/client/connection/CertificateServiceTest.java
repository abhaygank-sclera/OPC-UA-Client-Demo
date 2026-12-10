package com.example.opcuademo.client.connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CertificateServiceTest {

  private static final String THUMBPRINT = "3b73d3f69c160c9b37c3881eaa29acfb3c027aa9";

  @Test
  void thumbprintsAreAcceptedInTheFormsOpcUaToolsShow() {
    assertThat(CertificateService.normalize(THUMBPRINT)).isEqualTo(THUMBPRINT);
    assertThat(CertificateService.normalize(THUMBPRINT.toUpperCase())).isEqualTo(THUMBPRINT);
    assertThat(CertificateService.normalize(" 3B:73:D3:F6:9C:16:0C:9B:37:C3:88:1E:AA:29:AC:FB:3C:02:7A:A9 ")).isEqualTo(THUMBPRINT);
    assertThat(CertificateService.normalize("3b 73 d3 f6 9c 16 0c 9b 37 c3 88 1e aa 29 ac fb 3c 02 7a a9")).isEqualTo(THUMBPRINT);
  }

  @Test
  void anythingElseIsRejected() {
    for (String invalid : new String[] {null, "", "3b73", THUMBPRINT + "00", THUMBPRINT.replace('a', 'g'), "../" + THUMBPRINT}) {
      assertThatThrownBy(() -> CertificateService.normalize(invalid))
          .as("thumbprint %s", invalid)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("40 hex digits");
    }
  }
}
