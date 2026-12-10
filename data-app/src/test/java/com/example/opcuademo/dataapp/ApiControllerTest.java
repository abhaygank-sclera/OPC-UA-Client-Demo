package com.example.opcuademo.dataapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** The API as the client's handlers and the page use it, with an API key required. */
@SpringBootTest(properties = {
    "dataapp.database-url=jdbc:h2:mem:api-test;DB_CLOSE_DELAY=-1",
    "dataapp.api-key=secret",
    "dataapp.max-batch=3"})
@AutoConfigureMockMvc
class ApiControllerTest {

  static final String BATCH = """
      {"handler": "data-app", "source": "SensorDemoClient", "sentAt": "2026-12-10T10:00:01Z", "readings": [
        {"server": "opc.tcp://test:4840", "nodeId": "nsu=urn:test;s=Temp", "path": "Objects/Boiler/Temp",
         "paths": ["Objects/Boiler/Temp"], "displayName": "Temp",
         "device": {"nodeId": "nsu=urn:test;s=Boiler", "displayName": "Boiler", "path": "Objects/Boiler"},
         "value": 71.5, "dataType": "Double", "unit": "°C", "quality": "GOOD",
         "statusCode": {"name": "Good", "hex": "0x00000000"}, "sourceTimestamp": "%s",
         "serverTimestamp": null, "receivedAt": "2026-12-10T10:00:00.5Z"}
      ]}
      """;

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;

  @Test
  void aBatchIsStoredAndShownWithItsHistory() throws Exception {
    String now = java.time.Instant.now().toString();
    mvc.perform(post("/api/readings").header("X-Api-Key", "secret").contentType(MediaType.APPLICATION_JSON)
            .content(BATCH.formatted(now)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.received").value(1))
        .andExpect(jsonPath("$.stored").value(1));

    String sensors = mvc.perform(get("/api/sensors")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    JsonNode temp = json.readTree(sensors).get(0);
    assertThat(temp.get("displayName").asText()).isEqualTo("Temp");
    assertThat(temp.get("value").asDouble()).isEqualTo(71.5);
    assertThat(temp.get("device").get("displayName").asText()).isEqualTo("Boiler");
    assertThat(temp.get("handler").asText()).isEqualTo("data-app");

    mvc.perform(get("/api/history").param("server", "opc.tcp://test:4840").param("nodeId", "nsu=urn:test;s=Temp")
            .param("minutes", "60"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.points.length()").value(1))
        .andExpect(jsonPath("$.points[0].numeric").value(71.5));

    mvc.perform(get("/api/stats"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.handlers.data-app.readings").value(1))
        .andExpect(jsonPath("$.sensors").value(1));
  }

  @Test
  void withoutTheApiKeyNothingIsStored() throws Exception {
    mvc.perform(post("/api/readings").contentType(MediaType.APPLICATION_JSON).content(BATCH.formatted("2026-12-10T10:00:00Z")))
        .andExpect(status().isUnauthorized());
    mvc.perform(post("/api/readings").header("X-Api-Key", "wrong").contentType(MediaType.APPLICATION_JSON)
            .content(BATCH.formatted("2026-12-10T10:00:00Z")))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void tooLargeOrInvalidBatchesAreRefused() throws Exception {
    String four = """
        {"handler": "h", "readings": [{"nodeId": "a"}, {"nodeId": "b"}, {"nodeId": "c"}, {"nodeId": "d"}]}""";
    mvc.perform(post("/api/readings").header("X-Api-Key", "secret").contentType(MediaType.APPLICATION_JSON).content(four))
        .andExpect(status().isPayloadTooLarge());
    String noNodeId = """
        {"handler": "h", "readings": [{"value": 1}]}""";
    mvc.perform(post("/api/readings").header("X-Api-Key", "secret").contentType(MediaType.APPLICATION_JSON).content(noNodeId))
        .andExpect(status().isBadRequest());
  }
}
