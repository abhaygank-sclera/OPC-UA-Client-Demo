package com.example.opcuademo.client.connection;

import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.springframework.context.ApplicationEvent;

/**
 * A session became active.
 *
 * <p>Published on the connection thread; listeners must hand off any blocking work.
 *
 * @see #isReconnect() false for the first activation, true after a connection loss
 * @see #isSameSession() true if the previous session was re-activated on a new secure channel
 *     (then subscriptions continue untouched); false if a new session was created (then Milo
 *     tries to transfer the subscriptions to it)
 * @see #isServerRestarted() true after a reconnect to a server that restarted meanwhile (its
 *     ServerStatus.StartTime changed, or is unknown and a new session was needed): NodeIds may
 *     have changed and the server's subscriptions are gone
 */
public class OpcUaSessionActivatedEvent extends ApplicationEvent {

  private final transient OpcUaClient client;
  private final String sessionId;
  private final boolean reconnect;
  private final boolean sameSession;
  private final boolean serverRestarted;

  public OpcUaSessionActivatedEvent(
      Object source, OpcUaClient client, String sessionId, boolean reconnect, boolean sameSession, boolean serverRestarted) {
    super(source);
    this.client = client;
    this.sessionId = sessionId;
    this.reconnect = reconnect;
    this.sameSession = sameSession;
    this.serverRestarted = serverRestarted;
  }

  public OpcUaClient getClient() {
    return client;
  }

  public String getSessionId() {
    return sessionId;
  }

  public boolean isReconnect() {
    return reconnect;
  }

  public boolean isSameSession() {
    return sameSession;
  }

  public boolean isServerRestarted() {
    return serverRestarted;
  }
}
