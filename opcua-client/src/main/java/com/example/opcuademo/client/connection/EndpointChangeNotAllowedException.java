package com.example.opcuademo.client.connection;

/** Connecting elsewhere from the web page is turned off ({@code opcua.allow-endpoint-change=false}). */
public class EndpointChangeNotAllowedException extends RuntimeException {

  public EndpointChangeNotAllowedException() {
    super("Changing the server from the web page is turned off (opcua.allow-endpoint-change=false)");
  }
}
