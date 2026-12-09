package com.example.opcuademo.client.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Statistics of one discovery run.
 *
 * @param nodesFound nodes of any NodeClass reached below the browse roots (the inventory, {@code GET
 *     /api/nodes})
 * @param nodesByClass the same nodes counted per NodeClass
 * @param sensorsFound Variables selected for monitoring by the detection rules
 * @param duplicateReferences references to nodes that were already visited (duplicates and cycles)
 * @param skippedNodes nodes not followed (Server, Types, Views, namespace 0, remote servers)
 * @param truncatedAtMaxDepth references not followed because of {@code max-depth}
 * @param excludedNodes nodes not followed because their browse path matches {@code exclude-paths}
 * @param notLive variables selected by the rules but left out by {@code live-values-only}: static values,
 *     or not a numeric/boolean scalar (0 when the option is off)
 * @param sensorsChanged sensors that were already known but whose definition changed (e.g. DataType)
 */
public record DiscoverySummary(
    String trigger,
    Instant startedAt,
    long durationMs,
    List<String> browseRoots,
    int nodesBrowsed,
    int referencesSeen,
    int variablesSeen,
    int nodesFound,
    Map<String, Integer> nodesByClass,
    int sensorsFound,
    int duplicateReferences,
    int skippedNodes,
    int excludedNodes,
    int notLive,
    int truncatedAtMaxDepth,
    int maxDepthReached,
    int browseCalls,
    int browseNextCalls,
    int sensorsAdded,
    int sensorsRemoved,
    int sensorsChanged,
    List<String> errors) {}
