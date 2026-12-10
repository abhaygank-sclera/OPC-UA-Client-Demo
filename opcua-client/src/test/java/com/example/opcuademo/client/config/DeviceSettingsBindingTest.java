package com.example.opcuademo.client.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** The settings that switch the device detection and the type exclusion on and off. */
class DeviceSettingsBindingTest {

  private static <T> T bind(String prefix, Class<T> type, Map<String, String> properties) {
    return new Binder(new MapConfigurationPropertySource(properties)).bindOrCreate(prefix, type);
  }

  @Test
  void defaultsAreTheStandardRulesAndTheInfrastructureTypes() {
    OpcUaClientProperties.Devices devices = bind("opcua.devices", OpcUaClientProperties.Devices.class, Map.of());
    OpcUaClientProperties.Discovery discovery = bind("opcua.discovery", OpcUaClientProperties.Discovery.class, Map.of());

    assertThat(devices.detection()).isEqualTo(DeviceDetection.STANDARD);
    assertThat(devices.rules()).containsExactly(DeviceRule.values());
    assertThat(devices.paths()).isEmpty();
    assertThat(devices.types()).isEmpty();
    assertThat(discovery.excludeTypes()).containsExactly("i=2004", "i=23456", "i=2041", "i=2299");
  }

  @Test
  void theOldBehaviourIsOneSettingAwayAndAnEmptyListTurnsTheTypeExclusionOff() {
    OpcUaClientProperties.Devices devices = bind("opcua.devices", OpcUaClientProperties.Devices.class,
        Map.of("opcua.devices.detection", "structure",
            "opcua.devices.rules", "configured,di-type,structure",
            "opcua.devices.paths[0]", "Objects/Channel1/*"));
    OpcUaClientProperties.Discovery discovery = bind("opcua.discovery", OpcUaClientProperties.Discovery.class,
        Map.of("opcua.discovery.exclude-types", ""));

    assertThat(devices.detection()).isEqualTo(DeviceDetection.STRUCTURE);
    assertThat(devices.rules()).containsExactly(DeviceRule.CONFIGURED, DeviceRule.DI_TYPE, DeviceRule.STRUCTURE);
    assertThat(devices.paths()).isEqualTo(List.of("Objects/Channel1/*"));
    assertThat(discovery.excludeTypes()).isEmpty();
  }
}
