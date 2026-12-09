package com.example.opcuademo.client.discovery;

import java.time.Instant;
import java.util.List;
import org.springframework.context.ApplicationEvent;

/**
 * The server reported that its address space changed: a model change event (BaseModelChangeEventType
 * or a subtype such as GeneralModelChangeEventType) arrived on the Server object. Discovery reacts
 * with a debounced rescan.
 */
public class AddressSpaceChangedEvent extends ApplicationEvent {

  private final String eventType;
  private final Instant time;
  private final List<String> changes;

  /**
   * @param eventType readable name of the event type, e.g. GeneralModelChangeEventType
   * @param time the event's Time field (when the server noticed the change), or null
   * @param changes the GeneralModelChangeEvent's Changes, e.g. "NodeAdded ns=3;i=1009"; empty when
   *     the server sends none
   */
  public AddressSpaceChangedEvent(Object source, String eventType, Instant time, List<String> changes) {
    super(source);
    this.eventType = eventType;
    this.time = time;
    this.changes = List.copyOf(changes);
  }

  public String getEventType() {
    return eventType;
  }

  public Instant getTime() {
    return time;
  }

  public List<String> getChanges() {
    return changes;
  }
}
