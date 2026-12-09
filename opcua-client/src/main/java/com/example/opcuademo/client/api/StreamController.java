package com.example.opcuademo.client.api;

import com.example.opcuademo.client.web.SseBroadcaster;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/stream")
@Tag(name = "Stream", description = "Server-Sent Events")
public class StreamController {

  private final SseBroadcaster broadcaster;

  public StreamController(SseBroadcaster broadcaster) {
    this.broadcaster = broadcaster;
  }

  @GetMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  @Operation(summary = "Live stream: events snapshot, reading, connection, sensors, keepalive")
  public SseEmitter stream() {
    return broadcaster.register();
  }
}
