package com.example.opcuademo.client.model;

/** Simplified quality derived from the severity bits (top two bits) of an OPC UA StatusCode. */
public enum Quality {
  GOOD,
  UNCERTAIN,
  BAD
}
