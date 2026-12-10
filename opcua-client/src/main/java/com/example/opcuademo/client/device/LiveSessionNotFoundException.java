package com.example.opcuademo.client.device;

/** No live stream of the Devices page has this id: it was closed, or the client restarted (404). */
public class LiveSessionNotFoundException extends RuntimeException {

  public LiveSessionNotFoundException(String id) {
    super("No live device stream " + id + "; open GET /api/devices/live again");
  }
}
