package com.example.opcuademo.client.vdms;

/** A request names a VDMS configuration the client is not linked to (409 Conflict). */
public class VdmsNotLinkedException extends RuntimeException {

  public VdmsNotLinkedException(String message) {
    super(message);
  }
}
