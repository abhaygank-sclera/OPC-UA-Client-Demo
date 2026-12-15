package io.sclera.mockvdms;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** A small stand-in for the VDMS edge server: the three OPC UA tables in MySQL and a page. */
@SpringBootApplication
@EnableScheduling
public class MockVdmsApplication {

  public static void main(String[] args) {
    SpringApplication.run(MockVdmsApplication.class, args);
  }
}
