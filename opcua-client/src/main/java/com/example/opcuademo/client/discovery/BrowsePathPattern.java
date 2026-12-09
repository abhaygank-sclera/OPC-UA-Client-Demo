package com.example.opcuademo.client.discovery;

import java.util.List;
import java.util.regex.Pattern;

/**
 * A glob over browse paths such as {@code Objects/Simulation/Counter}, used by {@code
 * opcua.discovery.exclude-paths}. The whole path must match:
 *
 * <ul>
 *   <li>{@code *} matches within one path segment (no {@code /}),
 *   <li>{@code **} matches any number of segments,
 *   <li>{@code ?} matches one character of a segment,
 *   <li>everything else is literal.
 * </ul>
 *
 * Examples: {@code Objects/ComplianceNodes} (that folder and, since it is skipped, everything below
 * it), {@code Objects/*Control} or <code>&#42;&#42;/Alarms</code> (a folder named Alarms at any
 * depth).
 */
public final class BrowsePathPattern {

  private final String glob;
  private final Pattern regex;

  private BrowsePathPattern(String glob, Pattern regex) {
    this.glob = glob;
    this.regex = regex;
  }

  /** @throws IllegalArgumentException if the pattern is blank */
  public static BrowsePathPattern compile(String glob) {
    if (glob == null || glob.isBlank()) {
      throw new IllegalArgumentException("Empty browse path pattern");
    }
    String trimmed = glob.strip();
    StringBuilder regex = new StringBuilder();
    for (int i = 0; i < trimmed.length(); i++) {
      char c = trimmed.charAt(i);
      if (c == '*' && i + 1 < trimmed.length() && trimmed.charAt(i + 1) == '*') {
        boolean slashFollows = i + 2 < trimmed.length() && trimmed.charAt(i + 2) == '/';
        regex.append(slashFollows ? "(?:.*/)?" : ".*"); // "**/x" also matches "x" at the start
        i += slashFollows ? 2 : 1;
      } else if (c == '*') {
        regex.append("[^/]*");
      } else if (c == '?') {
        regex.append("[^/]");
      } else {
        regex.append(Pattern.quote(String.valueOf(c)));
      }
    }
    return new BrowsePathPattern(trimmed, Pattern.compile(regex.toString()));
  }

  public static List<BrowsePathPattern> compileAll(List<String> globs) {
    return globs.stream().map(BrowsePathPattern::compile).toList();
  }

  public boolean matches(String browsePath) {
    return browsePath != null && regex.matcher(browsePath).matches();
  }

  @Override
  public String toString() {
    return glob;
  }
}
