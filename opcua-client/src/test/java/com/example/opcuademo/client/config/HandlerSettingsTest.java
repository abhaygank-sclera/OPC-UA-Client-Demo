package com.example.opcuademo.client.config;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** opcua.handlers: defaults, header names as written, validation, and masked header values. */
class HandlerSettingsTest {

  private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

  private static OpcUaClientProperties bind(Map<String, String> handlers) {
    Map<String, String> all = new HashMap<>(handlers);
    all.put("opcua.endpoint-url", "opc.tcp://test:4840");
    return new Binder(new MapConfigurationPropertySource(all)).bindOrCreate("opcua", OpcUaClientProperties.class);
  }

  private static Set<String> violations(OpcUaClientProperties props) {
    Set<ConstraintViolation<OpcUaClientProperties>> found = VALIDATOR.validate(props);
    return found.stream().map(ConstraintViolation::getMessage).collect(java.util.stream.Collectors.toSet());
  }

  @Test
  void noHandlersByDefault() {
    assertThat(bind(Map.of()).handlers()).isEmpty();
  }

  @Test
  void aHandlerBindsWithDefaultsAndItsHeaderNamesAsWritten() {
    OpcUaClientProperties props = bind(Map.of(
        "opcua.handlers[0].name", "historian",
        "opcua.handlers[0].paths[0]", "Objects/Boilers/Boiler #1/**",
        "opcua.handlers[0].forward.url", "http://historian.example.com/api/readings",
        "opcua.handlers[0].forward.headers.[X-Api-Key]", "secret"));

    OpcUaClientProperties.Handler handler = props.handlers().get(0);
    assertThat(handler.enabled()).isTrue();
    assertThat(handler.paths()).containsExactly("Objects/Boilers/Boiler #1/**");
    assertThat(handler.nodeIds()).isEmpty();
    assertThat(handler.forward().headers()).containsEntry("X-Api-Key", "secret");
    assertThat(handler.forward().batchSize()).isEqualTo(200);
    assertThat(handler.forward().flushIntervalMs()).isEqualTo(1000);
    assertThat(handler.forward().bufferCapacity()).isEqualTo(10000);
    assertThat(violations(props)).isEmpty();
    assertThat(props.toString()).contains("X-Api-Key=****").doesNotContain("secret");
  }

  @Test
  void invalidHandlersAreRejectedAtStartup() {
    OpcUaClientProperties props = bind(Map.of(
        "opcua.handlers[0].name", "a",
        "opcua.handlers[0].forward.url", "ftp://example.com/x",
        "opcua.handlers[1].name", "a",
        "opcua.handlers[1].paths[0]", "**",
        "opcua.handlers[1].forward.url", "http://example.com/x"));

    assertThat(violations(props)).contains(
        "a handler needs at least one entry in paths or node-ids",
        "forward.url must be an absolute http:// or https:// URL",
        "handlers must have unique names");
  }
}
