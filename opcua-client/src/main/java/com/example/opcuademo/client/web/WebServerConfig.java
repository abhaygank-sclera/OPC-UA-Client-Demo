package com.example.opcuademo.client.web;

import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * NodeIds such as {@code nsu=urn:demo:opcua:sensors;s=BACnet/Device_1001/AHU1/SupplyTemp} contain
 * '/' and ';'. In a path variable they are sent URL-encoded ({@code %2F}, {@code %3B}). Tomcat
 * rejects an encoded '/' by default; "passthrough" keeps it encoded so Spring's PathPatternParser
 * treats it as part of one path segment and decodes it into the variable.
 */
@Configuration(proxyBeanMethods = false)
public class WebServerConfig {

  @Bean
  WebServerFactoryCustomizer<TomcatServletWebServerFactory> encodedSlashCustomizer() {
    return factory -> factory.addConnectorCustomizers(connector -> connector.setEncodedSolidusHandling("passthrough"));
  }
}
