package com.example.opcuademo.client.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.DeviceService.DeviceRef;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.discovery.SensorsChangedEvent;
import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.Quality;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.model.StatusCodeInfo;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorReadingEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Which handlers get which readings, with a handler bean that records what it is given. */
class HandlerDispatcherTest {

  /** A handler bean like one you would write yourself. */
  static final class Recorder implements SensorHandler {
    final String name;
    final String pathPrefix;
    final List<ForwardedReading> received = new CopyOnWriteArrayList<>();

    Recorder(String name, String pathPrefix) {
      this.name = name;
      this.pathPrefix = pathPrefix;
    }

    @Override public String name() { return name; }
    @Override public boolean matches(SensorDefinition s) { return s.paths().stream().anyMatch(p -> p.startsWith(pathPrefix)); }
    @Override public void offer(ForwardedReading r) { received.add(r); }
    @Override public HandlerStatus status() {
      return new HandlerStatus(name, "test", null, List.of(), true, 0, received.size(), 0, 0, 0, 0, false, null, null, null);
    }
  }

  private final SensorRegistry registry = mock(SensorRegistry.class);
  private final ReadingStore store = mock(ReadingStore.class);
  private final DeviceService devices = mock(DeviceService.class);
  private final OpcUaConnectionManager connection = mock(OpcUaConnectionManager.class);
  private HandlerDispatcher dispatcher;

  @AfterEach
  void stop() {
    if (dispatcher != null) {
      dispatcher.stop();
    }
  }

  private static OpcUaClientProperties props() {
    return new Binder(new MapConfigurationPropertySource(Map.of("opcua.endpoint-url", "opc.tcp://test:4840")))
        .bindOrCreate("opcua", OpcUaClientProperties.class);
  }

  @SuppressWarnings("unchecked")
  private HandlerDispatcher dispatcher(SensorHandler... beans) {
    ObjectProvider<SensorHandler> provider = mock(ObjectProvider.class);
    when(provider.orderedStream()).thenAnswer(i -> Stream.of(beans));
    ConnectionTarget target = mock(ConnectionTarget.class);
    when(target.endpointUrl()).thenReturn("opc.tcp://test:4840");
    when(connection.getTarget()).thenReturn(target);
    return new HandlerDispatcher(props(), registry, store, devices, connection, new ObjectMapper(),
        new OpcUaMetrics(new SimpleMeterRegistry()), provider);
  }

  private static SensorReading reading(SensorDefinition sensor, double value) {
    return new SensorReading(sensor.nodeId(), sensor.displayName(), value, "Double", new StatusCodeInfo("Good", "0x0"),
        Quality.GOOD, Instant.now(), Instant.now(), Instant.now(), null);
  }

  @Test
  void eachReadingGoesToTheHandlersOfItsSensorOnlyWithItsDevice() {
    SensorDefinition boiler = HttpForwardHandlerTest.sensor("FTX001", "Objects/Boilers/Boiler #1/PipeX001/FTX001/Output");
    SensorDefinition scalar = HttpForwardHandlerTest.sensor("Double", "Objects/Data/Static/Scalar/DoubleValue");
    when(registry.all()).thenReturn(List.of(boiler, scalar));
    when(devices.devicesByVariable()).thenReturn(
        Map.of(boiler.nodeId(), new DeviceRef("nsu=urn:test;s=FTX001", "FTX001", "Objects/Boilers/Boiler #1/PipeX001/FTX001")));
    Recorder boilers = new Recorder("boilers", "Objects/Boilers/");
    Recorder everything = new Recorder("everything", "Objects/");
    dispatcher = dispatcher(boilers, everything);
    dispatcher.start();
    await().atMost(Duration.ofSeconds(5)).until(() -> dispatcher.status().get(0).matchedSensors() == 1);

    dispatcher.onReading(new SensorReadingEvent(this, reading(boiler, 1.5), null));
    dispatcher.onReading(new SensorReadingEvent(this, reading(scalar, 2.5), null));

    assertThat(boilers.received).extracting(ForwardedReading::nodeId).containsExactly(boiler.nodeId());
    assertThat(everything.received).extracting(ForwardedReading::nodeId).containsExactly(boiler.nodeId(), scalar.nodeId());
    ForwardedReading forwarded = boilers.received.get(0);
    assertThat(forwarded.path()).isEqualTo("Objects/Boilers/Boiler #1/PipeX001/FTX001/Output");
    assertThat(forwarded.device().displayName()).isEqualTo("FTX001");
    assertThat(forwarded.server()).isEqualTo("opc.tcp://test:4840");
    assertThat(dispatcher.status()).extracting(HandlerStatus::name, HandlerStatus::matchedSensors)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("boilers", 1), org.assertj.core.groups.Tuple.tuple("everything", 2));
  }

  @Test
  void aSensorAttachedLaterGetsItsCurrentValuePassedOn() {
    SensorDefinition first = HttpForwardHandlerTest.sensor("A", "Objects/Line/A");
    SensorDefinition later = HttpForwardHandlerTest.sensor("B", "Objects/Line/B");
    when(registry.all()).thenReturn(List.of(first));
    when(devices.devicesByVariable()).thenReturn(Map.of());
    when(store.latest(first.nodeId())).thenReturn(Optional.empty());
    Recorder line = new Recorder("line", "Objects/Line/");
    dispatcher = dispatcher(line);
    dispatcher.start();
    await().atMost(Duration.ofSeconds(5)).until(() -> dispatcher.status().get(0).matchedSensors() == 1);

    // discovery adds B, whose first value arrived before its route existed
    when(registry.all()).thenReturn(List.of(first, later));
    when(store.latest(later.nodeId())).thenReturn(Optional.of(reading(later, 7)));
    dispatcher.onSensorsChanged(new SensorsChangedEvent(this, List.of(first, later), List.of(later.nodeId()), List.of(),
        List.of(), "test"));

    await().atMost(Duration.ofSeconds(5)).until(() -> line.received.size() == 1);
    assertThat(line.received.get(0).nodeId()).isEqualTo(later.nodeId());
    assertThat(line.received.get(0).value()).isEqualTo(7.0);
  }

  @Test
  void aHandlerRegisteredAtRuntimeGetsCurrentValuesThenReadingsUntilItIsUnregistered() {
    SensorDefinition a = HttpForwardHandlerTest.sensor("A", "Objects/Line/A");
    SensorDefinition b = HttpForwardHandlerTest.sensor("B", "Objects/Other/B");
    when(registry.all()).thenReturn(List.of(a, b));
    when(devices.devicesByVariable()).thenReturn(Map.of());
    when(store.latest(a.nodeId())).thenReturn(Optional.of(reading(a, 3)));
    Recorder everything = new Recorder("everything", "Objects/");
    dispatcher = dispatcher(everything);
    dispatcher.start();
    await().atMost(Duration.ofSeconds(5)).until(() -> dispatcher.status().get(0).matchedSensors() == 2);
    everything.received.clear();

    Recorder page = new Recorder("devices-page", "Objects/Line/");
    dispatcher.register(page);

    await().atMost(Duration.ofSeconds(5)).until(() -> page.received.size() == 1);
    assertThat(page.received.get(0).value()).as("the current value of A, already routed to another handler").isEqualTo(3.0);
    assertThat(everything.received).as("the other handler does not get it again").isEmpty();

    dispatcher.onReading(new SensorReadingEvent(this, reading(a, 4), null));
    dispatcher.onReading(new SensorReadingEvent(this, reading(b, 5), null));
    assertThat(page.received).extracting(ForwardedReading::value).containsExactly(3.0, 4.0);

    dispatcher.unregister(page);
    await().atMost(Duration.ofSeconds(5)).until(() -> dispatcher.status().size() == 1);
    dispatcher.onReading(new SensorReadingEvent(this, reading(a, 6), null));
    await().atMost(Duration.ofSeconds(5)).until(() -> everything.received.size() == 3);
    assertThat(page.received).hasSize(2);
  }

  @Test
  void withoutHandlersNothingIsRouted() {
    dispatcher = dispatcher();
    dispatcher.start();
    dispatcher.onReading(new SensorReadingEvent(this,
        reading(HttpForwardHandlerTest.sensor("A", "Objects/A"), 1), null));
    assertThat(dispatcher.status()).isEmpty();
  }
}
