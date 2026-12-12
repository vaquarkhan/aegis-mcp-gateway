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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class JdbcIdentifierSupportWildcardTest {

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
}
