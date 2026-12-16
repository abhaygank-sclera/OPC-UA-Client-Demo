package com.example.opcuademo.client.config;

/** Which variables get a MonitoredItem: {@code opcua.subscription.monitor}. */
public enum MonitorSelection {
  /** Every variable discovery chose, plus those claimed on demand. */
  ALL,
  /**
   * Only claimed variables: the variables onboarded in VDMS (its configurations' active points) and the
   * variables an open Devices page shows. Discovery still runs, for the tree and VDMS's folder list.
   */
  CLAIMED
}
