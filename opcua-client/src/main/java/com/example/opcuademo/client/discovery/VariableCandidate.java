package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.model.ValueKind;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;

/**
 * The facts about one Variable that the sensor detection rules look at.
 *
 * @param name the BrowseName's name part (used by the name heuristic)
 * @param typeDefinition the target of the HasTypeDefinition reference (may be null)
 * @param typeDefinitionName readable name of the type definition (for the detection reason)
 * @param readable true if (User)AccessLevel contains CurrentRead
 * @param propertyNames BrowseNames of the Variable's HasProperty children, e.g. EngineeringUnits
 */
public record VariableCandidate(
    String nodeId,
    String name,
    NodeId typeDefinition,
    String typeDefinitionName,
    ValueKind valueKind,
    boolean readable,
    Set<String> propertyNames) {

  public VariableCandidate {
    propertyNames = propertyNames == null ? Set.of() : Set.copyOf(propertyNames);
  }
}
