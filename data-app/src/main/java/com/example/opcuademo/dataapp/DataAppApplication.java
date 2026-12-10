package com.example.opcuademo.dataapp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * The data app: receives the readings the OPC UA client's handlers forward ({@code POST
 * /api/readings}), stores them in an H2 database and shows them live on its web page.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class DataAppApplication {

  public static void main(String[] args) {
    SpringApplication.run(DataAppApplication.class, args);
  }
}
