package com.example.opcuademo.client.discovery;

/** The server does not know the requested NodeId (Bad_NodeIdUnknown). */
public class NodeNotFoundException extends RuntimeException {

  public NodeNotFoundException(String nodeId) {
    super("The server has no node '" + nodeId + "'");
  }
}
