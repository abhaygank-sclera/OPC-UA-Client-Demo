package com.example.opcuademo.client.device;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** How devices are told apart while the server's ObjectTypeTree has not been read yet. */
class DeviceServiceTest {

  @Test
  void withoutTheTypeTreeFoldersAreRecognisedByName() {
    assertThat(DeviceService.isFolderTypeName("FunctionalGroupType")).isTrue(); // DI's Identification, ParameterSet
    assertThat(DeviceService.isFolderTypeName("MyFolderType")).isTrue();
    assertThat(DeviceService.isFolderTypeName("BaseObjectType")).isFalse();
    assertThat(DeviceService.isFolderTypeName("DeviceType")).isFalse();
    assertThat(DeviceService.isFolderTypeName(null)).isFalse();
  }

  @Test
  void withoutTheTypeTreeEventsAndStateMachinesAreRecognisedByName() {
    assertThat(DeviceService.isExcludedTypeName("ExclusiveLevelAlarmType")).isTrue();
    assertThat(DeviceService.isExcludedTypeName("AcknowledgeableConditionType")).isTrue();
    assertThat(DeviceService.isExcludedTypeName("FiniteStateMachineType")).isTrue();
    assertThat(DeviceService.isExcludedTypeName("BaseEventType")).isTrue();
    assertThat(DeviceService.isExcludedTypeName("BaseObjectType")).isFalse();
    assertThat(DeviceService.isExcludedTypeName(null)).isFalse();
  }
}
