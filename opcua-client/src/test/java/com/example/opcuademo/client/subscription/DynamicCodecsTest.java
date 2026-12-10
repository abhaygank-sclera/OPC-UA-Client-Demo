package com.example.opcuademo.client.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.junit.jupiter.api.Test;

/**
 * Milo builds the dynamic codecs from the server's whole DataTypeTree and blocks every caller,
 * which takes minutes on a slow server: nobody may wait for them.
 */
class DynamicCodecsTest {

  @Test
  void whileTheCodecsAreBuiltNobodyWaitsAndTheyAreUsedOnceReady() throws Exception {
    OpcUaClient client = mock(OpcUaClient.class);
    EncodingContext context = mock(EncodingContext.class);
    CountDownLatch serverAnswers = new CountDownLatch(1);
    when(client.getDynamicEncodingContext()).thenAnswer(call -> {
      serverAnswers.await(10, TimeUnit.SECONDS);
      return context;
    });
    DataValueMapper.DynamicCodecs codecs = new DataValueMapper.DynamicCodecs(client);

    long start = System.nanoTime();
    assertThat(codecs.ifReady()).isNull();
    assertThat(codecs.ifReady()).isNull();
    assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1000);

    serverAnswers.countDown();
    EncodingContext ready = null;
    for (int i = 0; i < 100 && ready == null; i++) {
      Thread.sleep(20);
      ready = codecs.ifReady();
    }
    assertThat(ready).isSameAs(context);
    verify(client, times(1)).getDynamicEncodingContext(); // built once, not per call
  }

  @Test
  void aFailedBuildIsNotRetriedAtOnce() throws Exception {
    OpcUaClient client = mock(OpcUaClient.class);
    when(client.getDynamicEncodingContext()).thenThrow(new UaException(StatusCodes.Bad_Timeout));
    DataValueMapper.DynamicCodecs codecs = new DataValueMapper.DynamicCodecs(client);

    for (int i = 0; i < 20; i++) {
      assertThat(codecs.ifReady()).isNull();
      Thread.sleep(10);
    }
    verify(client, times(1)).getDynamicEncodingContext(); // the next attempt waits a minute
  }
}
