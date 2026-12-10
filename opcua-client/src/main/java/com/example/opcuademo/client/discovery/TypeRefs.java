package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.connection.NodeIdMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;

/**
 * ObjectTypes named in the configuration ({@code opcua.discovery.exclude-types},
 * {@code opcua.devices.types}), matched together with their subtypes.
 *
 * <p>An entry is a NodeId ({@code i=2004}, {@code nsu=http://example.com/;i=1001}) or a type's
 * BrowseName without namespace index ({@code PumpType}). Names are looked up in the server's
 * ObjectTypeTree; without the tree only the names themselves can be compared ({@link #matchesName}).
 * Subtypes are recognised only with the tree. NodeIds in a namespace the server does not have are
 * left out: no instance can have such a type.
 */
public final class TypeRefs {

  private static final TypeRefs NONE = new TypeRefs(Set.of(), Set.of(), null);

  private final Set<NodeId> types;
  private final Set<String> names;
  private final ObjectTypeTree tree;
  private final Map<NodeId, Boolean> answers = new ConcurrentHashMap<>();

  private TypeRefs(Set<NodeId> types, Set<String> names, ObjectTypeTree tree) {
    this.types = types;
    this.names = names;
    this.tree = tree;
  }

  public static TypeRefs none() {
    return NONE;
  }

  /** True when every entry that looks like a NodeId (it contains '=') parses as one. */
  public static boolean isValid(List<String> refs) {
    if (refs == null) {
      return true;
    }
    for (String ref : refs) {
      if (ref != null && isNodeId(ref)) {
        try {
          NodeIdMapper.parse(ref.trim());
        } catch (IllegalArgumentException e) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * @param namespaceTable the session's namespace table, to resolve {@code nsu=} NodeIds
   * @param tree the server's ObjectTypeTree, or null while it is not read: then names are compared
   *     as names, and subtypes are not recognised
   */
  public static TypeRefs resolve(List<String> refs, NamespaceTable namespaceTable, ObjectTypeTree tree) {
    if (refs == null || refs.isEmpty()) {
      return NONE;
    }
    Set<NodeId> types = new LinkedHashSet<>();
    Set<String> names = new LinkedHashSet<>();
    for (String raw : refs) {
      String ref = raw.trim();
      if (isNodeId(ref)) {
        try {
          types.add(NodeIdMapper.toNodeId(ref, namespaceTable));
        } catch (IllegalArgumentException e) {
          // a namespace this server does not have
        }
      } else {
        names.add(ref);
      }
    }
    if (tree != null && !names.isEmpty()) {
      List<NodeId> named = new ArrayList<>();
      tree.getRoot().traverse(type -> {
        if (type.getBrowseName() != null && names.contains(type.getBrowseName().name())) {
          named.add(type.getNodeId());
        }
      });
      types.addAll(named);
    }
    return new TypeRefs(Set.copyOf(types), Set.copyOf(names), tree);
  }

  public boolean isEmpty() {
    return types.isEmpty() && names.isEmpty();
  }

  /** The type is one of the configured types, or (with the type tree) a subtype of one. */
  public boolean matches(NodeId type) {
    if (type == null || type.isNull() || types.isEmpty()) {
      return false;
    }
    if (types.contains(type)) {
      return true;
    }
    if (tree == null) {
      return false;
    }
    return answers.computeIfAbsent(type, t -> types.stream().anyMatch(s -> tree.isSubtypeOf(t, s)));
  }

  /** The type's BrowseName is one of the configured names (for use without the type tree). */
  public boolean matchesName(String typeName) {
    return typeName != null && names.contains(typeName);
  }

  private static boolean isNodeId(String ref) {
    return ref.indexOf('=') > 0;
  }
}
