package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BrowsePathPatternTest {

  @ParameterizedTest(name = "{0} vs {1} -> {2}")
  @CsvSource({
    // literal: exactly that path
    "Objects/ComplianceNodes,          Objects/ComplianceNodes,                 true",
    "Objects/ComplianceNodes,          Objects/ComplianceNodes/Static,          false",
    "Objects/ComplianceNodes,          Objects/Simulation,                      false",
    // * stays within one segment
    "Objects/*Control,                 Objects/ServerControl,                   true",
    "Objects/*,                        Objects/Simulation/Counter,              false",
    "Objects/Simulation/*,             Objects/Simulation/Counter,              true",
    // ** spans segments, and **/ may match nothing
    "**/Alarms,                        Objects/Plant/Line2/Alarms,              true",
    "**/Alarms,                        Alarms,                                  true",
    "**/Alarms,                        Objects/Plant/Alarms/Active,             false",
    "Objects/**,                       Objects/A/B/C,                           true",
    "Objects/**/Value,                 Objects/Plant/TT-101/Value,              true",
    "Objects/**/Value,                 Objects/Value,                           true",
    // ? is one character, other regex characters are literal
    "Objects/Line?,                    Objects/Line3,                           true",
    "Objects/Line?,                    Objects/Line10,                          false",
    "Objects/TT-101.Value,             Objects/TT-101XValue,                    false",
    "Objects/(a)+,                     Objects/(a)+,                            true",
  })
  void matchesWholeBrowsePaths(String glob, String path, boolean expected) {
    assertThat(BrowsePathPattern.compile(glob).matches(path)).isEqualTo(expected);
  }

  @Test
  void blankPatternsAreRejected() {
    assertThatThrownBy(() -> BrowsePathPattern.compile(" ")).isInstanceOf(IllegalArgumentException.class);
  }
}
