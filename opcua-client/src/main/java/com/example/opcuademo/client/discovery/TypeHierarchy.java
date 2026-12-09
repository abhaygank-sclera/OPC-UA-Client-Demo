package com.example.opcuademo.client.discovery;

import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;

/**
 * Answers "is type A the same as, or a (transitive) subtype of, type B?" by following HasSubtype
 * references. In production it is backed by Milo's VariableTypeTree, which is read from the server,
 * so vendor-specific subtypes of AnalogItemType etc. are recognised too.
 */
@FunctionalInterface
public interface TypeHierarchy {

  boolean isSameOrSubtypeOf(NodeId typeId, NodeId superTypeId);

  /** A hierarchy that only knows equality (used when the type tree cannot be read). */
  static TypeHierarchy equalityOnly() {
    return NodeId::equals;
  }
}
