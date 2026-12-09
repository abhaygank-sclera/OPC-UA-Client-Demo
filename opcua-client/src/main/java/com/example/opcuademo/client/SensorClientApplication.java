package com.example.opcuademo.client;

import java.security.Security;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** OPC UA sensor client: connects, discovers sensors, subscribes and serves REST, SSE and a web page. */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class SensorClientApplication {

  static {
    // Milo uses BouncyCastle for certificate generation and the RSA-PSS security policies.
    if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
      Security.addProvider(new BouncyCastleProvider());
    }
  }

  public static void main(String[] args) {
    SpringApplication.run(SensorClientApplication.class, args);
  }
}
