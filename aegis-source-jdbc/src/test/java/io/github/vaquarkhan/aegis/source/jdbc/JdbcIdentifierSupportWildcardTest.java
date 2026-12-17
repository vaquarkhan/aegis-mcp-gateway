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
package io.github.vaquarkhan.aegis.source.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import org.junit.jupiter.api.Test;

final class JdbcIdentifierSupportWildcardTest {

  private static DatabaseMetaData metaData(
      boolean upper, boolean lower, boolean mixed, boolean supportsMixed, String escape) {
    return (DatabaseMetaData)
        Proxy.newProxyInstance(
            DatabaseMetaData.class.getClassLoader(),
            new Class<?>[] {DatabaseMetaData.class},
            (proxy, method, args) ->
                switch (method.getName()) {
                  case "storesUpperCaseIdentifiers" -> upper;
                  case "storesLowerCaseIdentifiers" -> lower;
                  case "storesMixedCaseIdentifiers" -> mixed;
                  case "supportsMixedCaseIdentifiers" -> supportsMixed;
                  case "getSearchStringEscape" -> escape;
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  @Test
  void escapesPercentAndUnderscoreWildcards() throws Exception {
    JdbcIdentifierSupport support =
        new JdbcIdentifierSupport(JdbcIdentifierSupport.CaseMode.UPPER, '\\');

    assertEquals("SALES\\_EU\\%1", support.prepareExactPatternField("sales_eu%1", "schema"));
    assertEquals(
        "ORDERS\\_2026\\%RAW", support.prepareExactPatternField("orders_2026%raw", "table"));
  }

  @Test
  void escapesDriverSearchEscapeCharacterItself() throws Exception {
    JdbcIdentifierSupport support =
        new JdbcIdentifierSupport(JdbcIdentifierSupport.CaseMode.LOWER, '!');

    assertEquals("app!_eu!!prod", support.prepareExactPatternField("APP_EU!PROD", "schema"));
    assertEquals(
        "app!_logs!%v1!!prod", support.prepareExactPatternField("APP_LOGS%V1!PROD", "table"));
  }

  @Test
  void failsClosedWhenWildcardsPresentWithoutDriverEscape() {
    JdbcIdentifierSupport support =
        new JdbcIdentifierSupport(JdbcIdentifierSupport.CaseMode.UPPER, null);

    JdbcIdentifierSupport.MetadataRuleException schemaEx =
        assertThrows(
            JdbcIdentifierSupport.MetadataRuleException.class,
            () -> support.prepareExactPatternField("sales_eu%1", "schema"));
    assertTrue(schemaEx.getMessage().contains("schema"));
    assertTrue(schemaEx.getMessage().contains("no usable search escape"));

    JdbcIdentifierSupport.MetadataRuleException tableEx =
        assertThrows(
            JdbcIdentifierSupport.MetadataRuleException.class,
            () -> support.prepareExactPatternField("aegis_orders%1", "table"));
    assertTrue(tableEx.getMessage().contains("table"));
    assertTrue(tableEx.getMessage().contains("no usable search escape"));
  }

  @Test
  void resolvesCaseModesAndRejectsAmbiguousMetadataFlags() throws Exception {
    JdbcIdentifierSupport upper =
        JdbcIdentifierSupport.from(metaData(true, false, false, false, "\\"));
    assertEquals(JdbcIdentifierSupport.CaseMode.UPPER, upper.caseMode());
    assertEquals('\\', upper.usableEscape());

    JdbcIdentifierSupport lower =
        JdbcIdentifierSupport.from(metaData(false, true, false, false, "/"));
    assertEquals(JdbcIdentifierSupport.CaseMode.LOWER, lower.caseMode());
    assertEquals('/', lower.usableEscape());

    JdbcIdentifierSupport mixed =
        JdbcIdentifierSupport.from(metaData(false, false, true, false, null));
    assertEquals(JdbcIdentifierSupport.CaseMode.PRESERVE, mixed.caseMode());
    assertNull(mixed.usableEscape());

    JdbcIdentifierSupport fallbackPreserve =
        JdbcIdentifierSupport.from(metaData(false, false, false, true, "\\"));
    assertEquals(JdbcIdentifierSupport.CaseMode.PRESERVE, fallbackPreserve.caseMode());

    assertThrows(
        JdbcIdentifierSupport.MetadataRuleException.class,
        () -> JdbcIdentifierSupport.from(metaData(true, true, false, false, "\\")));
    assertThrows(
        JdbcIdentifierSupport.MetadataRuleException.class,
        () -> JdbcIdentifierSupport.from(metaData(false, false, false, false, "\\")));
  }

  @Test
  void parsesSearchEscapeAndNormalizesEdgeInputs() throws Exception {
    assertNull(JdbcIdentifierSupport.parseSearchEscape(null));
    assertNull(JdbcIdentifierSupport.parseSearchEscape(""));
    assertNull(JdbcIdentifierSupport.parseSearchEscape("\\\\"));
    assertNull(JdbcIdentifierSupport.parseSearchEscape("a"));
    assertNull(JdbcIdentifierSupport.parseSearchEscape("\u0000"));
    assertNull(JdbcIdentifierSupport.parseSearchEscape("%"));
    assertNull(JdbcIdentifierSupport.parseSearchEscape("_"));
    assertEquals('\\', JdbcIdentifierSupport.parseSearchEscape("\\"));

    JdbcIdentifierSupport preserve =
        new JdbcIdentifierSupport(JdbcIdentifierSupport.CaseMode.PRESERVE, '\\');
    assertNull(preserve.normalize(null));
    assertEquals("MiXeD", preserve.normalize("MiXeD"));
    assertNull(preserve.prepareExactPatternField(null, "schema"));
    assertEquals("", preserve.prepareExactPatternField("", "schema"));
    assertEquals("PlainName", preserve.prepareExactPatternField("PlainName", "table"));
  }

  @Test
  void compilesAndMatchesNamePatternsAndExactFields() throws Exception {
    JdbcIdentifierSupport support =
        new JdbcIdentifierSupport(JdbcIdentifierSupport.CaseMode.UPPER, '\\');

    JdbcIdentifierSupport.CompiledNamePattern defaultAll = support.compileNamePattern(null);
    assertEquals("%", defaultAll.jdbcPattern());
    assertTrue(support.matchesNamePattern(defaultAll, "anything"));
    assertFalse(support.matchesNamePattern(defaultAll, null));

    JdbcIdentifierSupport.CompiledNamePattern scoped = support.compileNamePattern("ord_2026%");
    assertEquals("ORD_2026%", scoped.jdbcPattern());
    assertTrue(support.matchesNamePattern(scoped, "ords2026_eu"));
    assertFalse(support.matchesNamePattern(scoped, "ord_2025"));

    assertThrows(
        JdbcIdentifierSupport.MetadataRuleException.class,
        () -> support.compileNamePattern("ord\\_2026"));

    assertTrue(support.matchesExactField(null, "ANY"));
    assertTrue(support.matchesExactField("", null));
    assertTrue(support.matchesExactField("", ""));
    assertFalse(support.matchesExactField("", "PUBLIC"));
    assertFalse(support.matchesExactField("PUBLIC", null));
    assertTrue(support.matchesExactField("public", "PUBLIC"));
    assertFalse(support.matchesExactField("public", "PRIVATE"));
  }
}
