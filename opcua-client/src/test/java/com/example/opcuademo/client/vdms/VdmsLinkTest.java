package com.example.opcuademo.client.vdms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.handler.HandlerDispatcher;
import com.example.opcuademo.client.handler.HttpForwardHandler;
import com.example.opcuademo.client.handler.SensorHandler;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.vdms.VdmsLink.ConnectRequest;
import com.example.opcuademo.client.vdms.VdmsLink.PointsRequest;
import com.example.opcuademo.client.vdms.VdmsLink.PointsResult;
import com.example.opcuademo.client.vdms.VdmsLink.Status;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** The link: idempotent connect, the forwarding handler for the active points, and disconnect. */
class VdmsLinkTest {

  private static final String URL = "opc.tcp://plant:4840";

  private final OpcUaConnectionManager connection = mock(OpcUaConnectionManager.class);
  private final HandlerDispatcher dispatcher = mock(HandlerDispatcher.class);
  private final SensorRegistry sensors = mock(SensorRegistry.class);
  /** The dispatcher is a mock, so the handlers it is given are never started: no sender threads. */
  private final VdmsLink link = new VdmsLink(connection, dispatcher, sensors, new ObjectMapper(), props());

  private static OpcUaClientProperties props() {
    return new Binder(new MapConfigurationPropertySource(Map.of("opcua.endpoint-url", URL)))
        .bindOrCreate("opcua", OpcUaClientProperties.class);
  }

  private static ConnectRequest request(String configurationId, String dataUrl) {
    return new ConnectRequest(configurationId, "vdms-local", URL,
        "http://opcfoundation.org/UA/SecurityPolicy#None", "None", "Anonymous", null, null, dataUrl);
  }

  @Test
  void connectsOnceForTheSameServerAndSettings() {
    when(connection.getState()).thenReturn(ConnectionState.DISCONNECTED);
    Status first = link.connect(request("cfg-1", "http://vdms:9090/api/opcua/data"));
    ArgumentCaptor<ConnectionTarget> target = ArgumentCaptor.forClass(ConnectionTarget.class);
    verify(connection).connectTo(target.capture());
    assertThat(target.getValue().endpointUrl()).isEqualTo(URL);
    assertThat(first.configurationId()).isEqualTo("cfg-1");
    assertThat(first.vdmsId()).isEqualTo("vdms-local");

    when(connection.getTarget()).thenReturn(target.getValue());
    when(connection.getState()).thenReturn(ConnectionState.CONNECTED);
    Status again = link.connect(request("cfg-1", "http://vdms:9090/api/opcua/data"));

    verify(connection).connectTo(any());
    assertThat(again.connected()).isTrue();
    assertThat(again.endpointUrl()).isEqualTo(URL);
  }

  @Test
  void theActivePointsGetAForwardingHandlerThatIsReplacedOnEachPush() {
    when(connection.getState()).thenReturn(ConnectionState.CONNECTED);
    when(sensors.nodeIds()).thenReturn(Set.of("nsu=urn:a;s=1", "nsu=urn:a;s=2"));
    link.connect(request("cfg-1", "http://vdms:9090/api/opcua/data"));

    PointsResult result = link.setPoints(new PointsRequest("cfg-1", List.of("nsu=urn:a;s=1", "nsu=urn:a;s=9", "nsu=urn:a;s=1")));

    assertThat(result.accepted()).isEqualTo(1);
    assertThat(result.unknown()).containsExactly("nsu=urn:a;s=9");
    ArgumentCaptor<SensorHandler> first = ArgumentCaptor.forClass(SensorHandler.class);
    verify(dispatcher).register(first.capture());
    assertThat(first.getValue()).isInstanceOf(HttpForwardHandler.class);
    assertThat(first.getValue().name()).isEqualTo(VdmsLink.HANDLER_NAME);
    assertThat(first.getValue().status().target()).isEqualTo("http://vdms:9090/api/opcua/data");
    assertThat(first.getValue().status().headers()).contains("X-Configuration-Id", "X-Vdms-Id");
    assertThat(link.status().activePoints()).isEqualTo(2);

    link.setPoints(new PointsRequest("cfg-1", List.of()));

    verify(dispatcher).unregister(first.getValue());
    assertThat(link.status().activePoints()).isZero();
    assertThat(link.status().forwarding()).isNull();
  }

  @Test
  void pointsForAnotherConfigurationAreRefused() {
    assertThatThrownBy(() -> link.setPoints(new PointsRequest("cfg-1", List.of("x"))))
        .isInstanceOf(VdmsNotLinkedException.class);
    when(connection.getState()).thenReturn(ConnectionState.CONNECTED);
    link.connect(request("cfg-1", "http://vdms:9090/api/opcua/data"));
    assertThatThrownBy(() -> link.setPoints(new PointsRequest("cfg-2", List.of("x"))))
        .isInstanceOf(VdmsNotLinkedException.class)
        .hasMessageContaining("cfg-1");
    verify(dispatcher, never()).register(any());
  }

  @Test
  void invalidRequestsAreRejected() {
    assertThatThrownBy(() -> link.connect(request(" ", "http://vdms:9090/api/opcua/data")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> link.connect(request("cfg-1", "ftp://vdms/data")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> link.connect(new ConnectRequest("cfg-1", null, URL, "None", "None", "Certificate", null, null,
        "http://vdms:9090/api/opcua/data")))
        .isInstanceOf(IllegalArgumentException.class);
    verify(connection, never()).connectTo(any());
  }

  @Test
  void disconnectEndsOnlyTheLinkedConfiguration() {
    when(connection.getState()).thenReturn(ConnectionState.CONNECTED);
    link.connect(request("cfg-1", "http://vdms:9090/api/opcua/data"));

    assertThat(link.disconnect("cfg-2").configurationId()).isEqualTo("cfg-1");
    verify(connection, never()).disconnect();

    assertThat(link.disconnect("cfg-1").configurationId()).isNull();
    verify(connection).disconnect();
    assertThat(link.disconnect("cfg-1").configurationId()).as("unknown counts as success").isNull();
  }
}
