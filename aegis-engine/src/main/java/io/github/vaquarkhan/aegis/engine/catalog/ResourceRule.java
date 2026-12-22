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

import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonPointer;
import io.github.vaquarkhan.aegis.engine.model.ToolResult;
import io.github.vaquarkhan.aegis.engine.spi.ToolExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Names exactly which argument carries a governed resource and what kind of resource it is.
 * Example: {@code {type: "iceberg:table", pointers: ["/namespace", "/table"], join: "."}} turns
 * {@code {"namespace":"sales","table":"orders"}} into {@code iceberg:table:sales.orders}.
 *
 * <p>Fixes 0.1 {@code Scope.resourceOf}, which took the first top-level argument and widened a
 * missing value to {@code *}. Here a missing required value is a denial, never a wildcard.
 *
 * @param type resource type prefix, e.g. {@code kafka:topic}
 * @param pointers one or more JSON pointers into the backend arguments; multiple values are joined
 * @param join separator between multiple pointer values
 * @param required when true, a missing value denies the call
 * @param lookup optional: a second resource read from the backend for the same call (see {@link
 *     Lookup}), or null
 */
public record ResourceRule(
    String type, List<JsonPointer> pointers, String join, boolean required, Lookup lookup) {

  /** A rule without a lookup. */
  public ResourceRule(String type, List<JsonPointer> pointers, String join, boolean required) {
    this(type, pointers, join, required, null);
  }

  public ResourceRule {
    if (type == null || type.isBlank()) {
      throw new IllegalArgumentException("resource type must be set");
    }
    if (pointers == null || pointers.isEmpty()) {
      throw new IllegalArgumentException("resource rule needs at least one pointer");
    }
    pointers = List.copyOf(pointers);
    join = join == null ? "." : join;
    if (lookup != null && pointers.size() != 1) {
      throw new IllegalArgumentException("a resource lookup needs a rule with exactly one pointer");
    }
    if (lookup != null && lookup.argument() == null) {
      // Unless the operator names it, the lookup tool takes the value under the name the call
      // used: the last segment of the rule's pointer.
      List<String> tokens = pointers.get(0).tokens();
      if (tokens.isEmpty() || tokens.get(tokens.size() - 1).isBlank()) {
        throw new IllegalArgumentException(
            "a resource lookup needs lookup.argument when the rule's pointer names no argument");
      }
      lookup =
          new Lookup(
              lookup.type(),
              lookup.tool(),
              lookup.pointer(),
              tokens.get(tokens.size() - 1),
              lookup.executor());
    }
  }

  /** This rule with the executor of its lookup tool filled in. */
  public ResourceRule withLookupExecutor(ToolExecutor executor) {
    return new ResourceRule(
        type,
        pointers,
        join,
        required,
        new Lookup(lookup.type(), lookup.tool(), lookup.pointer(), lookup.argument(), executor));
  }

  /**
   * A resource the call does not name but the backend knows: a stable attribute of the thing the
   * call names by id. Example: a Flink job id changes with every submission and its name does not,
   * so {@code {tool: flink_get_job, pointer: /name, type: "flink:job-name"}} on the {@code
   * flink:job} rule adds {@code flink:job-name:orders-enrichment} to the resources of the call, and
   * policy can name the job instead of an id that will not last.
   *
   * <p>The lookup is a READ tool of the same source, run by the gateway before policy is evaluated.
   * It receives one argument: the value the rule's pointer selected, under the name {@code
   * argument}. Nothing else of the call is sent. Its result is never returned to the caller, in a
   * result or in a denial. Any failure denies the call: a lookup that cannot be made, an answer
   * without the attribute, or a value that is not a plain resource value.
   *
   * <p>The attribute must not change for a given id. Policy decides on the attribute and the
   * backend acts on the id, so an attribute that can be changed between the two would let the
   * decision and the action disagree.
   *
   * @param type resource type of the looked-up value, different from the rule's own type
   * @param tool upstream name of the READ tool that is run
   * @param pointer JSON pointer to a string or integer in that tool's result
   * @param argument name of the lookup tool's argument that receives the value; null takes the last
   *     segment of the rule's pointer when the rule is built
   * @param executor the tool's executor; null until the source is bound
   */
  public record Lookup(
      String type, String tool, JsonPointer pointer, String argument, ToolExecutor executor) {

    /** A lookup whose tool takes the value under the name the call used. */
    public Lookup(String type, String tool, JsonPointer pointer, ToolExecutor executor) {
      this(type, tool, pointer, null, executor);
    }

    public Lookup {
      if (argument != null && argument.isBlank()) {
        throw new IllegalArgumentException("lookup argument must not be blank");
      }
      if (type == null || type.isBlank()) {
        throw new IllegalArgumentException("lookup resource type must be set");
      }
      if (tool == null || tool.isBlank()) {
        throw new IllegalArgumentException("lookup tool must be set");
      }
      if (pointer == null) {
        throw new IllegalArgumentException("lookup pointer must be set");
      }
    }

    /** The resource for a value supplied from outside (the offline policy test). */
    public Extraction resourceFor(String value) {
      if (value == null) {
        return new Extraction(List.of(), "resource attribute " + type + " has no value");
      }
      String err = hygiene(value);
      return err == null
          ? new Extraction(List.of(type + ":" + value), null)
          : new Extraction(List.of(), err + " in resource attribute " + type);
    }

    /** The resource read from the lookup tool's result, or the reason the call must be denied. */
    public Extraction resolve(ToolResult result) {
      if (result == null || result.isError() || result.inputRequired()) {
        return new Extraction(
            List.of(),
            "resource attribute " + type + " could not be looked up (the lookup failed)");
      }
      Object document = result.body().get("structuredContent");
      if (document == null) {
        document = textDocument(result);
      }
      if (document == null) {
        return new Extraction(
            List.of(),
            "resource attribute " + type + " could not be read (the lookup result is not JSON)");
      }
      Optional<Object> v = pointer.resolve(document);
      String s = v.map(ResourceRule::scalar).orElse(null);
      if (s == null) {
        return new Extraction(
            List.of(),
            "resource attribute " + type + " is missing from the lookup result at " + pointer);
      }
      return resourceFor(s);
    }

    private static Object textDocument(ToolResult result) {
      if (!(result.body().get("content") instanceof List<?> content) || content.size() != 1) {
        return null;
      }
      if (!(content.get(0) instanceof Map<?, ?> part)
          || !(part.get("text") instanceof String text)) {
        return null;
      }
      try {
        return Json.parse(text);
      } catch (RuntimeException e) {
        return null;
      }
    }
  }

  /** Outcome of extraction: resources, or a reason the call must be denied. */
  public record Extraction(List<String> resources, String error) {
    public boolean ok() {
      return error == null;
    }
  }

  /**
   * Extracts resources. A single pointer that resolves to an array yields one resource per element
   * (multi-valued arguments such as a list of topics are all governed, not just the first).
   */
  public Extraction extract(Map<String, Object> arguments) {
    if (pointers.size() == 1) {
      Optional<Object> v = pointers.get(0).resolve(arguments);
      if (v.isEmpty()) {
        return required
            ? new Extraction(List.of(), "missing resource argument " + pointers.get(0))
            : new Extraction(List.of(), null);
      }
      Object value = v.get();
      List<String> out = new ArrayList<>();
      if (value instanceof List<?> list) {
        if (list.isEmpty() && required) {
          return new Extraction(List.of(), "empty resource list at " + pointers.get(0));
        }
        for (Object item : list) {
          String s = scalar(item);
          if (s == null) {
            return new Extraction(List.of(), "non-scalar resource value at " + pointers.get(0));
          }
          String err = hygiene(s);
          if (err != null) {
            return new Extraction(List.of(), err + " at " + pointers.get(0));
          }
          out.add(type + ":" + s);
        }
        return new Extraction(out, null);
      }
      String s = scalar(value);
      if (s == null) {
        return new Extraction(List.of(), "non-scalar resource value at " + pointers.get(0));
      }
      String err = hygiene(s);
      if (err != null) {
        return new Extraction(List.of(), err + " at " + pointers.get(0));
      }
      return new Extraction(List.of(type + ":" + s), null);
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < pointers.size(); i++) {
      Optional<Object> v = pointers.get(i).resolve(arguments);
      String s = v.map(ResourceRule::scalar).orElse(null);
      if (s == null) {
        return required
            ? new Extraction(List.of(), "missing resource argument " + pointers.get(i))
            : new Extraction(List.of(), null);
      }
      String err = hygiene(s);
      if (err != null) {
        return new Extraction(List.of(), err + " at " + pointers.get(i));
      }
      if (!join.isEmpty() && s.contains(join)) {
        // Otherwise ("sales.secret", "x") and ("sales", "secret.x") would be the same resource.
        return new Extraction(
            List.of(), "resource part contains the separator '" + join + "' at " + pointers.get(i));
      }
      if (i > 0) {
        sb.append(join);
      }
      sb.append(s);
    }
    return new Extraction(List.of(type + ":" + sb), null);
  }

  private static String scalar(Object v) {
    if (v instanceof String s) {
      return s;
    }
    if (v instanceof Long || v instanceof Integer) {
      return v.toString();
    }
    return null;
  }

  /** Shared input hygiene for resource identifiers (0.1 {@code Inputs} rules). */
  static String hygiene(String s) {
    if (s.isEmpty()) {
      return "empty resource value";
    }
    if (s.length() > 512) {
      return "resource value too long";
    }
    if (hasParentTraversalSegment(s)) {
      return "resource value contains '..' path segment";
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 0x20 || c == 0x7f) {
        return "resource value contains a control character";
      }
    }
    if (s.contains("*") || s.contains("?")) {
      return "resource value contains a wildcard character";
    }
    return null;
  }

  private static boolean hasParentTraversalSegment(String s) {
    int start = 0;
    int len = s.length();
    for (int i = 0; i <= len; i++) {
      if (i == len || s.charAt(i) == '/' || s.charAt(i) == '\\') {
        if (i - start == 2 && s.charAt(start) == '.' && s.charAt(start + 1) == '.') {
          return true;
        }
        start = i + 1;
      }
    }
    return false;
  }
}
