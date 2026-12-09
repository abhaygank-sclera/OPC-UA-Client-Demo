package com.example.opcuademo.client.api;

import com.example.opcuademo.client.discovery.AddressSpaceExplorer;
import com.example.opcuademo.client.model.BrowseEntry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/browse")
@Tag(name = "Browse", description = "Lazy address-space browsing")
public class BrowseController {

  private final AddressSpaceExplorer explorer;

  public BrowseController(AddressSpaceExplorer explorer) {
    this.explorer = explorer;
  }

  @GetMapping
  @Operation(summary = "Hierarchical children of a node (one level)")
  public List<BrowseEntry> browse(
      @Parameter(description = "NodeId, e.g. i=85 (Objects), i=84 (Root) or nsu=...;s=...")
          @RequestParam(defaultValue = "i=85")
          String nodeId) {
    return explorer.browse(nodeId);
  }
}
