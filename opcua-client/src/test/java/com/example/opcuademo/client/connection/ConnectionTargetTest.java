package com.example.opcuademo.client.connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.opcuademo.client.config.OpcUaClientProperties.IdentityType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConnectionTargetTest {

  private static final String URL = "opc.tcp://ABHAYGAN-K:53530/OPCUA/SimulationServer";

  @Test
  void parsesTheNamesTheWebPageSends() {
    ConnectionTarget t = ConnectionTarget.parse(" " + URL + " ", "Basic256Sha256", "signandencrypt", "username", "operator", "secret");

    assertThat(t.endpointUrl()).isEqualTo(URL);
    assertThat(t.securityPolicy()).isEqualTo(SecurityPolicy.Basic256Sha256);
    assertThat(t.securityMode()).isEqualTo(MessageSecurityMode.SignAndEncrypt);
    assertThat(t.identityType()).isEqualTo(IdentityType.USERNAME);
    assertThat(t.username()).isEqualTo("operator");
    assertThat(t.needsPassword()).isFalse();
  }

  @Test
  void acceptsAPolicyUriAndDefaultsToNoSecurityAndAnonymous() {
    assertThat(ConnectionTarget.parse(URL, SecurityPolicy.Aes256_Sha256_RsaPss.getUri(), "Sign", "anonymous", null, null).securityPolicy())
        .isEqualTo(SecurityPolicy.Aes256_Sha256_RsaPss);

    ConnectionTarget defaults = ConnectionTarget.parse(URL, null, "", null, null, null);
    assertThat(defaults.securityPolicy()).isEqualTo(SecurityPolicy.None);
    assertThat(defaults.securityMode()).isEqualTo(MessageSecurityMode.None);
    assertThat(defaults.identityType()).isEqualTo(IdentityType.ANONYMOUS);
  }

  @Test
  void anonymousTargetsCarryNoCredentials() {
    ConnectionTarget t = ConnectionTarget.parse(URL, "None", "None", "anonymous", "operator", "secret");

    assertThat(t.username()).isNull();
    assertThat(t.password()).isNull();
    assertThat(t.needsPassword()).isFalse();
  }

  @Test
  void rejectsInvalidCombinations() {
    assertThatThrownBy(() -> ConnectionTarget.parse("http://host:4840", "None", "None", "anonymous", null, null))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("opc.tcp://");
    assertThatThrownBy(() -> ConnectionTarget.parse("opc.tcp://", "None", "None", "anonymous", null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ConnectionTarget.parse("opc.tcp://host name:4840", "None", "None", "anonymous", null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ConnectionTarget.parse(URL, "None", "SignAndEncrypt", "anonymous", null, null))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("None exactly when");
    assertThatThrownBy(() -> ConnectionTarget.parse(URL, "Basic256Sha256", "None", "anonymous", null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ConnectionTarget.parse(URL, "None", "Invalid", "anonymous", null, null))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown security mode");
    assertThatThrownBy(() -> ConnectionTarget.parse(URL, "Basic999", "Sign", "anonymous", null, null))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown security policy");
    assertThatThrownBy(() -> ConnectionTarget.parse(URL, "None", "None", "certificate", null, null))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown identity type");
    assertThatThrownBy(() -> ConnectionTarget.parse(URL, "None", "None", "username", " ", "secret"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("user name");
  }

  @Test
  void neverShowsThePassword() {
    ConnectionTarget t = ConnectionTarget.parse(URL, "None", "None", "username", "operator", "s3cr3t-value");

    assertThat(t.toString()).doesNotContain("s3cr3t-value").contains("password=****");
    assertThat(t.describe()).doesNotContain("s3cr3t-value").contains("user operator");
    assertThat(t.withoutPassword().needsPassword()).isTrue();
    assertThat(t.withoutPassword().withPassword("x").needsPassword()).isFalse();
  }

  @Test
  void sameServerIgnoresTheCaseOfSchemeAndHostAndATrailingSlash() {
    ConnectionTarget a = ConnectionTarget.parse(URL, "None", "None", "anonymous", null, null);

    assertThat(a.sameServer(ConnectionTarget.parse("OPC.TCP://abhaygan-k:53530/OPCUA/SimulationServer/", "Basic256Sha256",
        "Sign", "anonymous", null, null))).isTrue();
    assertThat(a.sameServer(ConnectionTarget.parse("opc.tcp://ABHAYGAN-K:53530/opcua/simulationserver", "None", "None",
        "anonymous", null, null))).as("the path is case-sensitive").isFalse();
    assertThat(a.sameServer(ConnectionTarget.parse("opc.tcp://ABHAYGAN-K:4840/OPCUA/SimulationServer", "None", "None",
        "anonymous", null, null))).isFalse();
    assertThat(a.sameServer(null)).isFalse();
  }

  @Test
  void theStoreRemembersTheTargetWithoutItsPassword(@TempDir Path dir) throws Exception {
    ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
    Path file = dir.resolve("data").resolve("connection.json");
    ConnectionTargetStore store = new ConnectionTargetStore(mapper, file);
    assertThat(store.load()).isEmpty();

    store.save(ConnectionTarget.parse(URL, "Basic256Sha256", "Sign", "username", "operator", "s3cr3t-value"));

    String json = Files.readString(file);
    assertThat(json).contains(URL, "operator", "Basic256Sha256").doesNotContain("s3cr3t-value").doesNotContainIgnoringCase("password");
    ConnectionTarget loaded = store.load().orElseThrow();
    assertThat(loaded.endpointUrl()).isEqualTo(URL);
    assertThat(loaded.securityMode()).isEqualTo(MessageSecurityMode.Sign);
    assertThat(loaded.username()).isEqualTo("operator");
    assertThat(loaded.needsPassword()).isTrue();

    store.clear();
    assertThat(file).doesNotExist();
    assertThat(store.load()).isEmpty();
  }

  @Test
  void theStoreIgnoresAnUnreadableFile(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("connection.json");
    Files.writeString(file, "{ not json");

    assertThat(new ConnectionTargetStore(JsonMapper.builder().findAndAddModules().build(), file).load()).isEmpty();
    assertThat(new ConnectionTargetStore(JsonMapper.builder().findAndAddModules().build(), (Path) null).load()).isEmpty();
  }
}
