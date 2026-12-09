package com.example.opcuademo.client.connection;

import org.springframework.context.ApplicationEvent;

/**
 * The client was told to connect elsewhere or differently (Connect dialog of the web page). It is
 * published on the connection thread after the old session is closed and before the new one is
 * opened, so listeners can drop what belongs to the old session first.
 *
 * @see #isServerChanged() true if the endpoint URL changed; then everything known about the old
 *     server's address space is stale. False if only security or identity changed.
 */
public class ConnectionTargetChangedEvent extends ApplicationEvent {

  private final ConnectionTarget previous;
  private final ConnectionTarget current;

  public ConnectionTargetChangedEvent(Object source, ConnectionTarget previous, ConnectionTarget current) {
    super(source);
    this.previous = previous;
    this.current = current;
  }

  public ConnectionTarget getPrevious() {
    return previous;
  }

  public ConnectionTarget getCurrent() {
    return current;
  }

  public boolean isServerChanged() {
    return !current.sameServer(previous);
  }
}
