package com.example.opcuademo.client.vdms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.ConnectionTarget;
import com.example.opcuademo.client.connection.ConnectionTargetChangedEvent;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.NodeRegistry;
import com.example.opcuademo.client.discovery.OnDemandSensors;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.handler.HandlerDispatcher;
import com.example.opcuademo.client.handler.HttpForwardHandler;
import com.example.opcuademo.client.handler.SensorHandler;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.vdms.VdmsLink.ConnectRequest;
import com.example.opcuademo.client.vdms.VdmsLink.Linked;
import com.example.opcuademo.client.vdms.VdmsLink.PointsRequest;
import com.example.opcuademo.client.vdms.VdmsLink.PointsResult;
import com.example.opcuademo.client.vdms.VdmsLink.Status;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** The link: several configurations over one connection, their handlers and claims, and ending one. */
class VdmsLinkTest {

  private static final String URL = "opc.tcp://plant:4840";
  private static final String DATA = "http://vdms:9090/api/opcua/data";

  private final OpcUaConnectionManager connection = mock(OpcUaConnectionManager.class);
  private final HandlerDispatcher dispatcher = mock(HandlerDispatcher.class);
  private final SensorRegistry sensors = mock(SensorRegistry.class);
  private final NodeRegistry nodes = mock(NodeRegistry.class);
  private final OnDemandSensors onDemand = mock(OnDemandSensors.class);
  /** The dispatcher is a mock, so the handlers it is given are never started: no sender threads. */
  private final VdmsLink link = new VdmsLink(connection, dispatcher, sensors, nodes, onDemand, new ObjectMapper(), props());

  private static SensorDefinition definition(String nodeId) {
    return new SensorDefinition(nodeId, nodeId, nodeId, List.of(), null, null, null, null, null, null, null, List.of(),
        null, DetectionRule.ON_DEMAND, "test");
  }

  private static ConnectionTarget target(String url) {
    return ConnectionTarget.parse(url, "None", "None", "Anonymous", null, null);
  }

  private static OpcUaClientProperties props() {
    return new Binder(new MapConfigurationPropertySource(Map.of("opcua.endpoint-url", URL)))
        .bindOrCreate("opcua", OpcUaClientProperties.class);
  }

  private static ConnectRequest request(String configurationId) {
    return new ConnectRequest(configurationId, "vdms-local", URL,
        "http://opcfoundation.org/UA/SecurityPolicy#None", "None", "Anonymous", null, null, DATA);
  }

  private void onServer(String url) {
    when(connection.getState()).thenReturn(ConnectionState.CONNECTED);
    when(connection.getTarget()).thenReturn(target(url));
  }

  private void definitionsForAll() {
    when(onDemand.definitions(any(), anyString(), anyBoolean())).thenAnswer(call -> {
      Collection<String> ids = call.getArgument(0);
      return new OnDemandSensors.Definitions(ids.stream().map(VdmsLinkTest::definition).toList(), Map.of());
    });
  }

  @Test
  void connectsOnlyWhenTheClientIsNotAlreadyThere() {
    when(connection.getState()).thenReturn(ConnectionState.DISCONNECTED);
    link.connect(request("cfg-1"));
    ArgumentCaptor<ConnectionTarget> target = ArgumentCaptor.forClass(ConnectionTarget.class);
    verify(connection).connectTo(target.capture());
    assertThat(target.getValue().endpointUrl()).isEqualTo(URL);

    onServer(URL + "/");
    Status two = link.connect(request("cfg-2"));

    verify(connection).connectTo(any());
    assertThat(two.connected()).isTrue();
    assertThat(two.configurations()).extracting(Linked::configurationId).containsExactly("cfg-1", "cfg-2");
    assertThat(two.configurations()).allSatisfy(l -> assertThat(l.onServer()).isTrue());
  }

  /** A configuration without the password keeps the session the client has with that user. */
  @Test
  void aRequestWithoutThePasswordKeepsTheClientsSession() {
    ConnectionTarget current = ConnectionTarget.parse(URL, "Basic256Sha256", "SignAndEncrypt", "username", "opcuser",
        "secret");
    ConnectionTarget asked = current.withoutPassword();
    assertThat(VdmsLink.sameConnection(asked, current)).isTrue();
    assertThat(VdmsLink.sameConnection(current, current)).isTrue();
    assertThat(VdmsLink.sameConnection(current.withPassword("other"), current)).isFalse();
    assertThat(VdmsLink.sameConnection(ConnectionTarget.parse(URL, "Basic256Sha256", "SignAndEncrypt", "username",
        "admin", null), current)).as("another user").isFalse();
    assertThat(VdmsLink.sameConnection(target(URL), current)).as("other security").isFalse();
    assertThat(VdmsLink.sameConnection(asked, null)).isFalse();

    // Disconnected (e.g. in the client's page): it reconnects with the client's own target and password.
    when(connection.getState()).thenReturn(ConnectionState.DISCONNECTED);
    when(connection.getTarget()).thenReturn(current);
    link.connect(new ConnectRequest("cfg-1", null, URL, "Basic256Sha256", "SignAndEncrypt", "UserName", "opcuser", "",
        DATA));
    verify(connection).connectTo(current);
  }

  /** Configurations on one server share the session: a push with other settings does not reconnect. */
  @Test
  void aPushNeverChangesTheSessionOnTheSameServer() {
    ConnectionTarget signedIn = ConnectionTarget.parse(URL, "Basic256Sha256", "SignAndEncrypt", "username", "opcuser",
        "secret");
    when(connection.getState()).thenReturn(ConnectionState.CONNECTED);
    when(connection.getTarget()).thenReturn(signedIn);

    link.connect(request("cfg-anonymous"));
    link.connect(new ConnectRequest("cfg-admin", null, URL, "Basic256Sha256", "SignAndEncrypt", "UserName", "admin",
        "pw", DATA));

    verify(connection, never()).connectTo(any());
    assertThat(link.status().configurations()).hasSize(2);

    // Disconnected from that server: full settings of another user are used, a request without a password is not.
    when(connection.getState()).thenReturn(ConnectionState.DISCONNECTED);
    link.connect(new ConnectRequest("cfg-admin", null, URL, "Basic256Sha256", "SignAndEncrypt", "UserName", "admin",
        "pw", DATA));
    verify(connection).connectTo(ConnectionTarget.parse(URL, "Basic256Sha256", "SignAndEncrypt", "username", "admin",
        "pw"));
    clearInvocations(connection);
    link.connect(new ConnectRequest("cfg-other", null, URL, "Basic256Sha256", "SignAndEncrypt", "UserName", "other",
        null, DATA));
    verify(connection).connectTo(signedIn);
  }

  @Test
  void eachConfigurationHasItsOwnHandlerAndClaim() {
    onServer(URL);
    definitionsForAll();
    when(sensors.nodeIds()).thenReturn(Set.of("nsu=urn:a;s=1", "nsu=urn:a;s=2"));
    link.connect(request("cfg-1"));
    link.connect(request("cfg-2"));

    PointsResult result = link.setPoints(new PointsRequest("cfg-1", List.of("nsu=urn:a;s=1", "nsu=urn:a;s=9", "nsu=urn:a;s=1")));
    link.setPoints(new PointsRequest("cfg-2", List.of("nsu=urn:a;s=1", "nsu=urn:a;s=2")));

    assertThat(result.accepted()).isEqualTo(1);
    assertThat(result.unknown()).containsExactly("nsu=urn:a;s=9");
    ArgumentCaptor<SensorHandler> handlers = ArgumentCaptor.forClass(SensorHandler.class);
    verify(dispatcher, org.mockito.Mockito.times(2)).register(handlers.capture());
    assertThat(handlers.getAllValues()).extracting(SensorHandler::name).containsExactly("vdms:cfg-1", "vdms:cfg-2");
    assertThat(handlers.getValue()).isInstanceOf(HttpForwardHandler.class);
    assertThat(handlers.getValue().status().target()).isEqualTo(DATA);
    assertThat(handlers.getValue().status().headers()).contains("X-Configuration-Id", "X-Vdms-Id");
    verify(sensors).acquire(eq("vdms:cfg-1"), any());
    verify(sensors).acquire(eq("vdms:cfg-2"), any());
    assertThat(link.activeNodeIds("cfg-1")).containsExactly("nsu=urn:a;s=1", "nsu=urn:a;s=9");
    assertThat(link.status().configurations()).extracting(Linked::activePoints).containsExactly(2, 2);

    link.setPoints(new PointsRequest("cfg-1", List.of()));

    verify(dispatcher).unregister(handlers.getAllValues().get(0));
    verify(sensors).releaseAll("vdms:cfg-1");
    assertThat(link.linked("cfg-1")).hasValueSatisfying(l -> assertThat(l.forwarding()).isNull());
    assertThat(link.activeNodeIds("cfg-2")).hasSize(2);
  }

  @Test
  void pointsOfAConfigurationNotServedAreRefused() {
    assertThatThrownBy(() -> link.setPoints(new PointsRequest("cfg-1", List.of("x"))))
        .isInstanceOf(VdmsNotLinkedException.class);
    onServer(URL);
    link.connect(request("cfg-1"));
    assertThatThrownBy(() -> link.setPoints(new PointsRequest("cfg-2", List.of("x"))))
        .isInstanceOf(VdmsNotLinkedException.class)
        .hasMessageContaining("cfg-2");
    verify(dispatcher, never()).register(any());
  }

  @Test
  void invalidRequestsAreRejected() {
    assertThatThrownBy(() -> link.connect(request(" "))).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> link.connect(new ConnectRequest("cfg-1", null, URL, "None", "None", "Anonymous", null, null,
        "ftp://vdms/data"))).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> link.connect(new ConnectRequest("cfg-1", null, URL, "None", "None", "Certificate", null, null,
        DATA))).isInstanceOf(IllegalArgumentException.class);
    verify(connection, never()).connectTo(any());
    assertThat(link.status().configurations()).isEmpty();
  }

  @Test
  void disconnectStopsServingOneConfigurationAndKeepsTheConnection() {
    onServer(URL);
    link.connect(request("cfg-1"));
    link.connect(request("cfg-2"));

    assertThat(link.disconnect("cfg-1").configurations()).extracting(Linked::configurationId).containsExactly("cfg-2");
    verify(sensors).releaseAll("vdms:cfg-1");
    assertThat(link.disconnect("cfg-9").configurations()).as("unknown counts as success").hasSize(1);
    assertThat(link.disconnect(null).configurations()).as("all of them").isEmpty();
    verify(connection, never()).disconnect();
  }

  /** The active points are claimed while the client is on the configuration's server, and given up elsewhere. */
  @Test
  void theClaimFollowsTheServer() {
    onServer(URL + "/");
    when(sensors.nodeIds()).thenReturn(Set.of());
    when(sensors.acquiredBy("vdms:cfg-1")).thenReturn(Set.of("nsu=urn:a;s=old"));
    when(onDemand.definitions(any(), anyString(), anyBoolean())).thenAnswer(call -> {
      Collection<String> ids = call.getArgument(0);
      return new OnDemandSensors.Definitions(ids.stream().map(VdmsLinkTest::definition).toList(),
          Map.of("nsu=urn:a;s=9", "Bad_NodeIdUnknown"));
    });
    link.connect(request("cfg-1"));

    PointsResult result = link.setPoints(new PointsRequest("cfg-1", List.of("nsu=urn:a;s=1", "nsu=urn:a;s=9")));

    verify(onDemand).definitions(eq(List.of("nsu=urn:a;s=1", "nsu=urn:a;s=9")), anyString(), eq(true));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Collection<SensorDefinition>> claimed = ArgumentCaptor.forClass(Collection.class);
    verify(sensors).acquire(eq("vdms:cfg-1"), claimed.capture());
    assertThat(claimed.getValue()).extracting(SensorDefinition::nodeId).containsExactly("nsu=urn:a;s=1", "nsu=urn:a;s=9");
    verify(sensors).release("vdms:cfg-1", Set.of("nsu=urn:a;s=old"));
    assertThat(result.notMonitored()).containsEntry("nsu=urn:a;s=9", "Bad_NodeIdUnknown");

    // The client is moved to another server in its own page: the claim goes, the points stay.
    clearInvocations(sensors);
    ConnectionTarget elsewhere = target("opc.tcp://other:4840");
    when(connection.getTarget()).thenReturn(elsewhere);
    link.onTargetChanged(new ConnectionTargetChangedEvent(this, target(URL), elsewhere));
    verify(sensors).releaseAll("vdms:cfg-1");
    assertThat(link.activeNodeIds("cfg-1")).hasSize(2);
    assertThat(link.linked("cfg-1")).hasValueSatisfying(l -> assertThat(l.onServer()).isFalse());
  }
}
