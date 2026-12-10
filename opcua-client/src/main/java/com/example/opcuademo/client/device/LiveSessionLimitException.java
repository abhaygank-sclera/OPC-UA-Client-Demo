package com.example.opcuademo.client.device;

/** Too many live streams of the Devices page are open at once (503). */
public class LiveSessionLimitException extends RuntimeException {

  public LiveSessionLimitException(int limit) {
    super("At most " + limit + " live device streams can be open at once; close a Devices page");
  }
}
