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
package io.github.vaquarkhan.aegis.engine.control;

import io.github.vaquarkhan.aegis.engine.catalog.GovernedTool;
import io.github.vaquarkhan.aegis.engine.catalog.ToolCatalog;
import io.github.vaquarkhan.aegis.engine.json.JsonPointer;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.engine.model.Action;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.spi.StateStore;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Per-caller cumulative quantity caps for specific tools (for example total partitions per hour).
 * Charged atomically in {@link StateStore} only for non-dry-run calls after automated controls and
 * approval/VRP verification, before single-use controls are consumed.
 */
public final class ValueBudget {

    public static final ValueBudget DISABLED = new ValueBudget(List.of());

    /**
     * One configured value-budget rule.
     *
     * @param tool exposed tool name (including any source {@code namePrefix})
     * @param pointer RFC 6901 JSON Pointer into the backend tool arguments
     * @param maxPerHour maximum cumulative quantity allowed per caller per fixed hour window
     * @param missingCost cost charged when the optional argument is absent ({@code null} means fail
     *     closed with {@link DenyCodes#INVALID_INPUT})
     */
    public record Rule(String tool, JsonPointer pointer, long maxPerHour, Long missingCost) {
        public Rule {
            if (tool == null || tool.isBlank()) {
                throw new IllegalArgumentException("valueBudgets.tool must not be blank");
            }
            if (pointer == null || pointer.tokens().isEmpty()) {
                throw new IllegalArgumentException(
                        "valueBudgets.pointer must be a non-empty JSON pointer");
            }
            if (maxPerHour < 1) {
                throw new IllegalArgumentException("valueBudgets.maxPerHour must be positive");
            }
            if (missingCost != null && missingCost < 0) {
                throw new IllegalArgumentException("valueBudgets.missingCost must not be negative");
            }
        }
    }

    /** Outcome of evaluating and charging a value budget. */
    public record Verdict(boolean allowed, String denyCode, String reason) {
        public static Verdict allow() {
            return new Verdict(true, null, null);
        }

        public static Verdict deny(String code, String reason) {
            return new Verdict(false, code, reason);
        }
    }

    private final Map<String, Rule> rulesByTool;

    public ValueBudget(List<Rule> rules) {
        if (rules == null || rules.isEmpty()) {
            this.rulesByTool = Map.of();
            return;
        }
        Map<String, Rule> map = new LinkedHashMap<>();
        for (Rule r : rules) {
            if (map.putIfAbsent(r.tool(), r) != null) {
                throw new IllegalArgumentException(
                        "duplicate valueBudgets entry for tool '" + r.tool() + "'");
            }
        }
        this.rulesByTool = Collections.unmodifiableMap(map);
    }

    public boolean isEmpty() {
        return rulesByTool.isEmpty();
    }

    public Optional<Rule> ruleFor(String exposedToolName) {
        return Optional.ofNullable(rulesByTool.get(exposedToolName));
    }

    /**
     * Startup validation against the loaded {@link ToolCatalog}: every rule must target an exposed
     * tool, its JSON pointer must resolve within that tool's effective input schema, and the target
     * schema node must be integer-compatible.
     */
    public void validateAgainstCatalog(ToolCatalog catalog) {
        for (Rule rule : rulesByTool.values()) {
            Optional<ToolCatalog.Entry> entry = catalog.lookup(rule.tool());
            if (entry.isEmpty()) {
                throw new IllegalArgumentException(
                        "rateLimits.valueBudgets references unknown exposed tool '" + rule.tool() + "'");
            }
            GovernedTool tool = entry.get().tool();
            Map<String, Object> rootSchema = tool.effectiveInputSchema();
            String problem = validateSchemaPointer(rootSchema, rule.pointer());
            if (problem != null) {
                throw new IllegalArgumentException(
                        "rateLimits.valueBudgets for tool '"
                                + rule.tool()
                                + "' pointer '"
                                + rule.pointer()
                                + "': "
                                + problem);
            }
        }
    }

    /**
     * Charges the caller's hourly value budget for {@code action} when a rule matches. Does nothing
     * for tools without a configured rule.
     */
    public Verdict charge(
            StateStore state,
            CallerIdentity caller,
            Action action,
            Map<String, Object> backendArgs,
            Instant now) {
        Rule rule = rulesByTool.get(action.tool());
        if (rule == null) {
            return Verdict.allow();
        }
        Optional<Object> resolved = rule.pointer().resolve(backendArgs);
        long cost;
        if (resolved.isEmpty()) {
            if (rule.missingCost() == null) {
                return Verdict.deny(
                        DenyCodes.INVALID_INPUT,
                        "required value-budget argument at " + rule.pointer() + " is missing");
            }
            cost = rule.missingCost();
        } else {
            Long integral = JsonValues.integral(resolved.get());
            if (integral == null || integral < 0) {
                return Verdict.deny(
                        DenyCodes.INVALID_INPUT,
                        "value-budget argument at " + rule.pointer() + " must be a non-negative integer");
            }
            cost = integral;
        }

        String key =
                "vbudget:hour:" + caller.issuer() + "\0" + caller.actor() + "\0" + action.tool();
        boolean admitted = state.tryAcquire(key, cost, rule.maxPerHour(), Duration.ofHours(1), now);
        if (!admitted) {
            return Verdict.deny(
                    DenyCodes.BUDGET_EXCEEDED,
                    "hourly value budget exceeded for " + action.tool() + " (" + rule.pointer() + ")");
        }
        return Verdict.allow();
    }

    private static String validateSchemaPointer(
            Map<String, Object> rootSchema, JsonPointer pointer) {
        if (rootSchema == null || rootSchema.isEmpty()) {
            return "tool inputSchema is empty";
        }
        Map<String, Object> cur = rootSchema;
        Set<Map<String, Object>> visitedRefs = Collections.newSetFromMap(new IdentityHashMap<>());
        cur = deref(rootSchema, cur, visitedRefs);
        if (cur == null) {
            return "schema has an unresolvable or cyclic $ref";
        }

        for (String token : pointer.tokens()) {
            Map<String, Object> props = JsonValues.object(cur, "properties");
            if (props != null && props.containsKey(token)) {
                Map<String, Object> next = JsonValues.asObject(props.get(token));
                if (next == null) {
                    return "schema property '" + token + "' is not an object schema";
                }
                cur = deref(rootSchema, next, Collections.newSetFromMap(new IdentityHashMap<>()));
                if (cur == null) {
                    return "schema property '" + token + "' has an unresolvable or cyclic $ref";
                }
                continue;
            }
            Map<String, Object> items = JsonValues.object(cur, "items");
            if (items != null && isArrayIndex(token)) {
                cur = deref(rootSchema, items, Collections.newSetFromMap(new IdentityHashMap<>()));
                if (cur == null) {
                    return "array items schema has an unresolvable or cyclic $ref";
                }
                continue;
            }
            return "path does not exist in tool inputSchema";
        }

        return isIntegerCompatible(cur)
                ? null
                : "target schema node is not integer-compatible (expected type \"integer\" or integer const/enum)";
    }

    private static boolean isArrayIndex(String token) {
        return !token.isEmpty()
                && token.chars().allMatch(Character::isDigit)
                && (token.length() == 1 || token.charAt(0) != '0');
    }

    private static boolean isIntegerCompatible(Map<String, Object> schema) {
        Object type = schema.get("type");
        if ("integer".equals(type)) {
            return true;
        }
        List<Object> types = JsonValues.asList(type);
        if (types != null && !types.isEmpty()) {
            boolean hasInteger = false;
            for (Object t : types) {
                if ("integer".equals(t)) {
                    hasInteger = true;
                } else if (!"null".equals(t)) {
                    return false;
                }
            }
            if (hasInteger) {
                return true;
            }
        }
        if (schema.containsKey("const")) {
            return isIntegralValue(schema.get("const"));
        }
        List<Object> enumVals = JsonValues.asList(schema.get("enum"));
        if (enumVals != null && !enumVals.isEmpty()) {
            for (Object v : enumVals) {
                if (!isIntegralValue(v)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean isIntegralValue(Object v) {
        return v instanceof Long
                || v instanceof Integer
                || (v instanceof BigDecimal bd && bd.stripTrailingZeros().scale() <= 0);
    }

    private static Map<String, Object> deref(
            Map<String, Object> root, Map<String, Object> node, Set<Map<String, Object>> visited) {
        Map<String, Object> cur = node;
        while (cur != null && cur.containsKey("$ref")) {
            if (!visited.add(cur)) {
                return null;
            }
            Object ref = cur.get("$ref");
            if (!(ref instanceof String refText) || !refText.startsWith("#")) {
                return null;
            }
            cur = resolveLocalRef(root, refText);
        }
        return cur;
    }

    private static Map<String, Object> resolveLocalRef(Map<String, Object> root, String ref) {
        String fragment = ref.substring(1);
        if (fragment.isEmpty()) {
            return root;
        }
        if (!fragment.startsWith("/")) {
            return null;
        }
        String decoded;
        try {
            decoded = URLDecoder.decode(fragment.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Object node = root;
        for (String token : decoded.substring(1).split("/", -1)) {
            String key = token.replace("~1", "/").replace("~0", "~");
            if (node instanceof Map<?, ?> m) {
                node = m.get(key);
            } else if (node instanceof List<?> l && key.matches("0|[1-9][0-9]{0,8}")) {
                int i = Integer.parseInt(key);
                node = i < l.size() ? l.get(i) : null;
            } else {
                return null;
            }
            if (node == null) {
                return null;
            }
        }
        return JsonValues.asObject(node);
    }
}