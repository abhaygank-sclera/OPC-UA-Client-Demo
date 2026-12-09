package com.example.opcuademo.client.api;

import com.example.opcuademo.client.activity.ActivityLogAppender;
import com.example.opcuademo.client.activity.LogEntry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/client-log")
@Validated
@Tag(name = "Client log", description = "The client's own recent log lines (INFO and above)")
public class ClientLogController {

  @GetMapping
  @Operation(
      summary = "Recent client log lines, oldest first",
      description = "Connection, discovery and subscription events of this client and Milo warnings. "
          + "New lines are also pushed as the SSE event 'log' on /api/stream.")
  public List<LogEntry> recent(
      @Parameter(description = "Number of lines (1-" + ActivityLogAppender.CAPACITY + ")")
      @RequestParam(defaultValue = "200") @Min(1) @Max(ActivityLogAppender.CAPACITY) int limit) {
    return ActivityLogAppender.latest(limit);
  }
}
