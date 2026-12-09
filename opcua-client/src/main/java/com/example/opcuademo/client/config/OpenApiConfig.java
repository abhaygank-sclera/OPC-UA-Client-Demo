package com.example.opcuademo.client.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** OpenAPI document at {@code /v3/api-docs}, Swagger UI at {@code /swagger-ui.html}. */
@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {

  @Bean
  OpenAPI sensorClientOpenApi() {
    return new OpenAPI()
        .info(new Info()
            .title("OPC UA Sensor Client")
            .version("1.0.0")
            .description("Discovers sensor variables on an OPC UA server, subscribes to them and serves the live values. "
                + "NodeIds in paths must be URL-encoded, e.g. nsu%3Durn%3Ademo%3Aopcua%3Asensors%3Bs%3DBACnet%2FDevice_1001%2FAHU1%2FSupplyTemp. "
                + "Errors carry the OPC UA StatusCode in 'opcUaStatus' when the server returned one."));
  }
}
