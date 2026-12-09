package com.example.opcuademo.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;

/**
 * Runs the {@link DemoOpcUaServer} as a small (non-web) Spring Boot application, so it can be
 * configured with {@code demo.*} properties, environment variables or command-line arguments.
 *
 * <p>The configuration file is {@code demo-server.yml} (not {@code application.yml}) so it never
 * clashes with the client's configuration when both are on one classpath (integration tests).
 */
@SpringBootApplication
@EnableConfigurationProperties(DemoServerSettings.class)
public class DemoServerApplication {

  public static void main(String[] args) {
    new SpringApplicationBuilder(DemoServerApplication.class)
        .web(WebApplicationType.NONE)
        .properties("spring.config.name=demo-server")
        .run(args);
  }

  @Bean
  SmartLifecycle demoServerLifecycle(DemoServerSettings settings) {
    return new SmartLifecycle() {
      private final Logger log = LoggerFactory.getLogger(DemoServerApplication.class);
      private volatile DemoOpcUaServer server;

      @Override
      public void start() {
        try {
          DemoOpcUaServer s = new DemoOpcUaServer(settings);
          s.start();
          server = s;
        } catch (Exception e) {
          throw new IllegalStateException("Could not start the demo OPC UA server: " + e.getMessage(), e);
        }
      }

      @Override
      public void stop() {
        DemoOpcUaServer s = server;
        server = null;
        if (s != null) {
          log.info("Shutting down demo OPC UA server");
          s.stop();
        }
      }

      @Override
      public boolean isRunning() {
        return server != null;
      }
    };
  }
}
