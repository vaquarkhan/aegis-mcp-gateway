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

import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** Deterministic JDBC identifier normalization, wildcard escaping, and post-filter matching. */
final class JdbcIdentifierSupport {

  enum CaseMode {
    UPPER,
    LOWER,
    PRESERVE
  }

  static final class MetadataRuleException extends Exception {
    MetadataRuleException(String message) {
      super(message);
    }
  }

  record RawIdentity(String catalog, String schema, String table) {}

  record CompiledNamePattern(String jdbcPattern, Pattern postFilter) {}

  private final CaseMode caseMode;
  private final Character usableEscape;

  JdbcIdentifierSupport(CaseMode caseMode, Character usableEscape) {
    this.caseMode = Objects.requireNonNull(caseMode, "caseMode");
    this.usableEscape = usableEscape;
  }

  static JdbcIdentifierSupport from(DatabaseMetaData md)
      throws SQLException, MetadataRuleException {
    boolean upper = md.storesUpperCaseIdentifiers();
    boolean lower = md.storesLowerCaseIdentifiers();
    boolean mixed = md.storesMixedCaseIdentifiers();
    int trueCount = (upper ? 1 : 0) + (lower ? 1 : 0) + (mixed ? 1 : 0);

    CaseMode mode;
    if (trueCount == 1) {
      if (upper) {
        mode = CaseMode.UPPER;
      } else if (lower) {
        mode = CaseMode.LOWER;
      } else {
        mode = CaseMode.PRESERVE;
      }
    } else if (trueCount == 0 && md.supportsMixedCaseIdentifiers()) {
      mode = CaseMode.PRESERVE;
    } else {
      throw new MetadataRuleException(
          "Refused: ambiguous or unsupported JDBC identifier case flags (upper="
              + upper
              + ", lower="
              + lower
              + ", mixed="
              + mixed
              + ", supportsMixed="
              + md.supportsMixedCaseIdentifiers()
              + ").");
    }

    Character escape = parseSearchEscape(md.getSearchStringEscape());
    return new JdbcIdentifierSupport(mode, escape);
  }

  static Character parseSearchEscape(String rawEscape) {
    if (rawEscape == null || rawEscape.length() != 1) {
      return null;
    }
    char ch = rawEscape.charAt(0);
    if (Character.isLetterOrDigit(ch) || Character.isISOControl(ch) || ch == '%' || ch == '_') {
      return null;
    }
    return ch;
  }

  CaseMode caseMode() {
    return caseMode;
  }

  Character usableEscape() {
    return usableEscape;
  }

  String normalize(String value) {
    if (value == null) {
      return null;
    }
    return switch (caseMode) {
      case UPPER -> value.toUpperCase(Locale.ROOT);
      case LOWER -> value.toLowerCase(Locale.ROOT);
      case PRESERVE -> value;
    };
  }

  /**
   * Prepares an exact schema or table filter for JDBC metadata calls:
   *
   * <ul>
   *   <li>{@code null} stays {@code null} (no narrowing)
   *   <li>{@code ""} stays {@code ""} (objects without schema)
   *   <li>non-empty values are normalized first, then {@code %}, {@code _}, and the driver's escape
   *       character are escaped. Fails closed if {@code %} or {@code _} is present and no usable
   *       escape exists.
   * </ul>
   */
  String prepareExactPatternField(String rawField, String fieldName) throws MetadataRuleException {
    if (rawField == null || rawField.isEmpty()) {
      return rawField;
    }
    String normalized = normalize(rawField);
    boolean hasWildcard = normalized.indexOf('%') >= 0 || normalized.indexOf('_') >= 0;
    boolean hasEscape = usableEscape != null && normalized.indexOf(usableEscape) >= 0;
    if (hasWildcard && usableEscape == null) {
      throw new MetadataRuleException(
          "Refused: "
              + fieldName
              + " contains JDBC wildcard characters (% or _) and the driver provides no usable search escape.");
    }
    if (!hasWildcard && !hasEscape) {
      return normalized;
    }
    char esc = usableEscape;
    StringBuilder sb = new StringBuilder(normalized.length() + 4);
    for (int i = 0; i < normalized.length(); i++) {
      char c = normalized.charAt(i);
      if (c == '%' || c == '_' || c == esc) {
        sb.append(esc);
      }
      sb.append(c);
    }
    return sb.toString();
  }

  /**
   * Compiles a {@code namePattern}: {@code %} matches any run, {@code _} matches one character,
   * explicit escape input is rejected, and only literal runs are case-normalized.
   */
  CompiledNamePattern compileNamePattern(String rawPattern) throws MetadataRuleException {
    String pattern = rawPattern == null ? "%" : rawPattern;
    if (usableEscape != null && pattern.indexOf(usableEscape) >= 0) {
      throw new MetadataRuleException(
          "Refused: namePattern must not contain the driver search escape character '"
              + usableEscape
              + "'.");
    }

    StringBuilder jdbcBuilder = new StringBuilder(pattern.length());
    StringBuilder regexBuilder = new StringBuilder("^");
    StringBuilder literalRun = new StringBuilder();

    for (int i = 0; i < pattern.length(); i++) {
      char c = pattern.charAt(i);
      if (c == '%' || c == '_') {
        flushLiteralRun(literalRun, jdbcBuilder, regexBuilder);
        jdbcBuilder.append(c);
        regexBuilder.append(c == '%' ? ".*" : ".");
      } else {
        literalRun.append(c);
      }
    }
    flushLiteralRun(literalRun, jdbcBuilder, regexBuilder);
    regexBuilder.append('$');

    return new CompiledNamePattern(
        jdbcBuilder.toString(), Pattern.compile(regexBuilder.toString(), Pattern.DOTALL));
  }

  private void flushLiteralRun(
      StringBuilder literalRun, StringBuilder jdbcBuilder, StringBuilder regexBuilder) {
    if (literalRun.isEmpty()) {
      return;
    }
    String normalizedRun = normalize(literalRun.toString());
    jdbcBuilder.append(normalizedRun);
    regexBuilder.append(Pattern.quote(normalizedRun));
    literalRun.setLength(0);
  }

  /**
   * Filter truth table:
   *
   * <ul>
   *   <li>requested {@code null} accepts any returned field
   *   <li>requested {@code ""} accepts returned {@code null} or {@code ""}
   *   <li>non-empty requested value compares under selected normalization
   * </ul>
   */
  boolean matchesExactField(String requested, String returned) {
    if (requested == null) {
      return true;
    }
    if (requested.isEmpty()) {
      return returned == null || returned.isEmpty();
    }
    if (returned == null) {
      return false;
    }
    return normalize(requested).equals(normalize(returned));
  }

  boolean matchesNamePattern(CompiledNamePattern compiled, String returnedTableName) {
    if (returnedTableName == null) {
      return false;
    }
    return compiled.postFilter().matcher(normalize(returnedTableName)).matches();
  }
}
