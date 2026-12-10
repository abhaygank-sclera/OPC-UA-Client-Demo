package com.example.opcuademo.client.api;

import com.example.opcuademo.client.handler.HandlerDispatcher;
import com.example.opcuademo.client.handler.HandlerStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The per-sensor handlers ({@code opcua.handlers}) and what they have sent. Read-only. */
@RestController
@RequestMapping("/api/handlers")
@Tag(name = "Handlers", description = "Per-sensor handlers that forward readings to other applications")
public class HandlerController {

  private final HandlerDispatcher dispatcher;

  public HandlerController(HandlerDispatcher dispatcher) {
    this.dispatcher = dispatcher;
  }

  @GetMapping
  @Operation(summary = "Every handler: target, matched sensors, readings sent, dropped and buffered, last error")
  public List<HandlerStatus> list() {
    return dispatcher.status();
  }
}
