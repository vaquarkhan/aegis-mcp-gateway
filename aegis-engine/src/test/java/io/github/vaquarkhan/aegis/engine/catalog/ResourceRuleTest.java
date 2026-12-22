/*
 * Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.vaquarkhan.aegis.engine.catalog;

import static io.github.vaquarkhan.aegis.engine.catalog.ResourceRule.hygiene;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HygieneTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "foo..bar",
        "a/b..c/d",
        "report..2026.pdf",
        "dots...inside",
        "..leading",
        "trailing..",
        "a/..hidden/file",
        "a/file../b",
        "a.b.c"
      })
  void allowsDottedNamesThatAreNotTraversalSegments(String value) {
    assertNull(hygiene(value), () -> "Expected allowed: " + value);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "..",
        "../secret",
        "a/../b",
        "a/..",
        "..\\secret",
        "a\\..\\b",
        "a\\..",
        "a/..\\b",
        "a\\../b",
        "//..//",
        "a/b/../../c"
      })
  void deniesRealParentTraversalSegments(String value) {
    assertEquals("resource value contains '..' path segment", hygiene(value));
  }
}
