package com.example.opcuademo.client.model;

/** Coarse classification of a variable's DataType; decides whether a deadband filter is applied. */
public enum ValueKind {
  NUMERIC,
  BOOLEAN,
  STRING,
  OTHER
}
