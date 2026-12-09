package com.example.opcuademo.client.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RingBufferTest {

  @Test
  void returnsNewestFirstAndOverwritesOldest() {
    RingBuffer<Integer> buffer = new RingBuffer<>(3);
    for (int i = 1; i <= 5; i++) {
      buffer.add(i);
    }
    assertThat(buffer.size()).isEqualTo(3);
    assertThat(buffer.latest(10)).containsExactly(5, 4, 3);
    assertThat(buffer.latest(2)).containsExactly(5, 4);
    assertThat(buffer.latest(0)).isEmpty();
  }

  @Test
  void partiallyFilledBuffer() {
    RingBuffer<String> buffer = new RingBuffer<>(500);
    buffer.add("a");
    buffer.add("b");
    assertThat(buffer.latest(100)).containsExactly("b", "a");
  }

  @Test
  void capacityMustBePositive() {
    assertThatThrownBy(() -> new RingBuffer<>(0)).isInstanceOf(IllegalArgumentException.class);
  }
}
