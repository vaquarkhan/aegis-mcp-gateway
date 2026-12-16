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
package io.github.vaquarkhan.aegis.security.perimeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.config.ConfigException;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpRequest;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Direct tests for host-neutral own-listener admission and browser policy. */
class OwnServerPerimeterTest {

  @TempDir Path dir;

  private static final Map<String, String> ENV =
      Map.of("DEV_TOKEN", "development-token-0123456789");

  private OwnServerSecuritySettings settings() {
    return OwnServerSecuritySettings.parse(
        Json.parseObject(
            """
                {"listen":{"host":"127.0.0.1","port":0},
                 "identity":{"type":"static","static":{"tokens":[
                   {"tokenEnv":"DEV_TOKEN","actor":"dev","groups":["mcp-users"]}]}},
                 "routes":{"mcpGroups":["mcp-users"],"adminGroups":["mcp-admins"]},
                 "cors":{"allowedOrigins":["https://console.example"],"allowedMethods":["POST"],
                   "allowedHeaders":["Authorization","Content-Type"],"exposedHeaders":["Mcp-Session-Id"],
                   "maxAgeSeconds":300,"allowCredentials":true}}"""),
        dir,
        ENV::get,
        Clock.systemUTC());
  }

  private static McpHttpRequest bearer(String token) {
    return new McpHttpRequest(
        "POST", "", Map.of("Authorization", List.of("Bearer " + token)), new byte[0]);
  }

  @Test
  void routeAdmissionUsesIdentityAndRouteGroupBeforeAnyBodyIsNeeded() {
    OwnServerPerimeter p = new OwnServerPerimeter(settings());
    OwnServerPerimeter.Admission mcp =
        p.admit(OwnServerPerimeter.RouteGroup.MCP, bearer(ENV.get("DEV_TOKEN")));
    assertTrue(mcp.allowed());
    assertEquals("dev", mcp.caller().actor());
    assertFalse(
        p.admit(OwnServerPerimeter.RouteGroup.ADMIN, bearer(ENV.get("DEV_TOKEN"))).allowed());
    OwnServerPerimeter.Admission none =
        p.admit(
            OwnServerPerimeter.RouteGroup.MCP,
            new McpHttpRequest("POST", "", Map.of(), new byte[0]));
    assertFalse(none.allowed());
    assertEquals(401, none.status());
    assertTrue(none.headers().get("WWW-Authenticate").startsWith("Bearer"));
  }

  @Test
  void corsPolicyUsesExactOriginsAndHeaderNormalization() {
    OwnServerPerimeter p = new OwnServerPerimeter(settings());
    OwnServerPerimeter.Preflight ok =
        p.preflight("https://console.example", "post", "authorization, CONTENT-TYPE");
    assertTrue(ok.allowed());
    assertEquals("https://console.example", ok.headers().get("Access-Control-Allow-Origin"));
    assertEquals("true", ok.headers().get("Access-Control-Allow-Credentials"));
    assertTrue(
        p.responseCorsHeaders("https://console.example")
            .containsKey("Access-Control-Expose-Headers"));
    assertFalse(p.preflight("https://attacker.example", "POST", "Authorization").allowed());
    assertFalse(p.preflight("https://console.example", "DELETE", "Authorization").allowed());
    assertFalse(p.preflight("https://console.example", "POST", "X-Not-Allowed").allowed());
    assertTrue(p.responseCorsHeaders("https://attacker.example").isEmpty());
  }

  /** The policy of {@link #settings()}, limited to {@code routes} (a JSON list). */
  private OwnServerSecuritySettings scoped(String routes) {
    return OwnServerSecuritySettings.parse(
        Json.parseObject(
            """
                {"listen":{"host":"127.0.0.1","port":0},
                 "identity":{"type":"static","static":{"tokens":[
                   {"tokenEnv":"DEV_TOKEN","actor":"dev","groups":["mcp-users"]}]}},
                 "cors":{"allowedOrigins":["https://console.example"],"allowedMethods":["POST"],
                   "allowedHeaders":["Authorization","Content-Type"],"exposedHeaders":["Mcp-Session-Id"],
                   "maxAgeSeconds":300,"allowCredentials":true,"routes":%s}}"""
                .formatted(routes)),
        dir,
        ENV::get,
        Clock.systemUTC());
  }

  @Test
  void corsRoutesLimitTheAllowedOriginToTheListedRoutes() {
    String console = "https://console.example";
    OwnServerPerimeter everyRoute = new OwnServerPerimeter(settings());
    OwnServerPerimeter adminOnly = new OwnServerPerimeter(scoped("[\"admin\"]"));

    // On the admin route nothing changes.
    assertEquals(
        everyRoute.preflight(console, "POST", "Authorization"),
        adminOnly.preflight(OwnServerPerimeter.RouteGroup.ADMIN, console, "POST", "Authorization"));
    assertEquals(
        everyRoute.responseCorsHeaders(console),
        adminOnly.responseCorsHeaders(OwnServerPerimeter.RouteGroup.ADMIN, console));
    assertFalse(
        adminOnly.responseCorsHeaders(OwnServerPerimeter.RouteGroup.ADMIN, console).isEmpty());

    // On the MCP route the console origin gets exactly what an origin that is not allowed gets.
    OwnServerPerimeter.Preflight mcp =
        adminOnly.preflight(OwnServerPerimeter.RouteGroup.MCP, console, "POST", "Authorization");
    assertFalse(mcp.allowed());
    assertTrue(mcp.headers().isEmpty(), "no CORS header at all");
    assertEquals(
        adminOnly.preflight(
            OwnServerPerimeter.RouteGroup.ADMIN,
            "https://attacker.example",
            "POST",
            "Authorization"),
        mcp);
    assertTrue(adminOnly.responseCorsHeaders(OwnServerPerimeter.RouteGroup.MCP, console).isEmpty());
    // Health, readiness and metrics belong to no listed route.
    assertTrue(adminOnly.responseCorsHeaders(null, console).isEmpty());
    assertTrue(adminOnly.responseCorsHeaders(console).isEmpty());
    assertTrue(
        adminOnly.responseCorsHeaders(OwnServerPerimeter.RouteGroup.METRICS, console).isEmpty());
    assertFalse(adminOnly.preflight(console, "POST", "Authorization").allowed());
    assertFalse(
        adminOnly
            .preflight(OwnServerPerimeter.RouteGroup.METRICS, console, "POST", "Authorization")
            .allowed());
    // Another origin is refused on the listed route as before.
    assertTrue(
        adminOnly
            .responseCorsHeaders(OwnServerPerimeter.RouteGroup.ADMIN, "https://attacker.example")
            .isEmpty());

    OwnServerSecuritySettings.CorsPolicy policy = scoped("[\"admin\"]").cors();
    assertEquals(Set.of(OwnServerPerimeter.RouteGroup.ADMIN), policy.routes());
    assertTrue(policy.allowsOrigin(OwnServerPerimeter.RouteGroup.ADMIN, console));
    assertFalse(policy.allowsOrigin(OwnServerPerimeter.RouteGroup.MCP, console));
    assertFalse(policy.allowsOrigin(OwnServerPerimeter.RouteGroup.ADMIN, null));
    assertFalse(policy.appliesTo(null));

    // The other way round, and both routes named.
    OwnServerPerimeter mcpOnly = new OwnServerPerimeter(scoped("[\"mcp\"]"));
    assertTrue(
        mcpOnly
            .preflight(OwnServerPerimeter.RouteGroup.MCP, console, "POST", "Authorization")
            .allowed());
    assertFalse(
        mcpOnly
            .preflight(OwnServerPerimeter.RouteGroup.ADMIN, console, "POST", "Authorization")
            .allowed());
    OwnServerPerimeter both = new OwnServerPerimeter(scoped("[\"mcp\", \"admin\"]"));
    assertTrue(
        both.preflight(OwnServerPerimeter.RouteGroup.MCP, console, "POST", "Authorization")
            .allowed());
    assertTrue(
        both.preflight(OwnServerPerimeter.RouteGroup.ADMIN, console, "POST", "Authorization")
            .allowed());
    assertTrue(both.responseCorsHeaders(null, console).isEmpty(), "named routes only");
  }

  @Test
  void withoutCorsRoutesThePolicyCoversEveryRouteAsBefore() {
    String console = "https://console.example";
    OwnServerSecuritySettings unscoped = settings();
    assertTrue(unscoped.cors().routes().isEmpty());
    OwnServerPerimeter p = new OwnServerPerimeter(unscoped);
    OwnServerPerimeter.Preflight before = p.preflight(console, "POST", "Authorization");
    assertTrue(before.allowed());
    for (OwnServerPerimeter.RouteGroup route : OwnServerPerimeter.RouteGroup.values()) {
      assertEquals(before, p.preflight(route, console, "POST", "Authorization"), route.name());
      assertEquals(
          p.responseCorsHeaders(console), p.responseCorsHeaders(route, console), route.name());
      assertTrue(unscoped.cors().allowsOrigin(route, console), route.name());
      assertFalse(unscoped.cors().allowsOrigin(route, "https://attacker.example"), route.name());
    }
    assertEquals(p.responseCorsHeaders(console), p.responseCorsHeaders(null, console));
    assertFalse(p.responseCorsHeaders(null, console).isEmpty());
    // A policy built the way it was before the key existed covers every route too.
    OwnServerSecuritySettings.CorsPolicy old =
        new OwnServerSecuritySettings.CorsPolicy(
            Set.of(console), Set.of("POST"), Set.of("authorization"), Set.of(), 600, false);
    assertTrue(old.routes().isEmpty());
    assertTrue(old.appliesTo(OwnServerPerimeter.RouteGroup.MCP));
    assertTrue(old.appliesTo(null));
  }

  @Test
  void strictSettingsRejectWildcardAndUnknownSecurityKeys() {
    assertThrows(
        ConfigException.class,
        () ->
            OwnServerSecuritySettings.parse(
                Json.parseObject(
                    """
                {"identity":{"type":"static","static":{"tokens":[{"tokenEnv":"DEV_TOKEN","actor":"dev"}]}},
                 "cors":{"allowedOrigins":["*"]}}"""),
                dir,
                ENV::get,
                Clock.systemUTC()));
    assertThrows(
        ConfigException.class,
        () ->
            OwnServerSecuritySettings.parse(
                Json.parseObject(
                    """
                {"identity":{"type":"static","static":{"tokens":[{"tokenEnv":"DEV_TOKEN","actor":"dev"}]}},
                 "routes":{"mcpGrups":["mcp-users"]}}"""),
                dir,
                ENV::get,
                Clock.systemUTC()));
  }
}
