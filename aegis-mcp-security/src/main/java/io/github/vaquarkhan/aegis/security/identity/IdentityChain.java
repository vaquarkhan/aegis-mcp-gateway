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
package io.github.vaquarkhan.aegis.security.identity;

import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpRequest;
import java.util.ArrayList;
import java.util.List;

/**
 * Several identity resolvers tried in order; the first that authenticates the request decides.
 *
 * <p>Used for {@code host.identity.secondary}: tool calls arrive with tokens from one issuer and
 * people reach the admin API with tokens from another. Every resolver applies its own complete
 * check (issuer, audience, algorithm, key), so being listed here never makes a token acceptable to
 * a resolver that would refuse it alone. A request no resolver accepts is unauthenticated.
 */
public final class IdentityChain implements IdentityResolver {

  private final List<IdentityResolver> resolvers;

  public IdentityChain(List<IdentityResolver> resolvers) {
    if (resolvers == null || resolvers.size() < 2) {
      throw new IllegalArgumentException("an identity chain needs at least two resolvers");
    }
    this.resolvers = List.copyOf(resolvers);
  }

  public List<IdentityResolver> resolvers() {
    return resolvers;
  }

  @Override
  public CallerIdentity resolve(McpHttpRequest request) {
    Authenticated a = authenticate(request);
    return a == null ? null : a.caller();
  }

  @Override
  public Authenticated authenticate(McpHttpRequest request) {
    for (IdentityResolver r : resolvers) {
      Authenticated a = r.authenticate(request);
      if (a != null) {
        return a;
      }
    }
    return null;
  }

  @Override
  public boolean carriesScopes() {
    for (IdentityResolver r : resolvers) {
      if (r.carriesScopes()) {
        return true;
      }
    }
    return false;
  }

  /** Every JWT verifier in {@code resolver}, whether it is one, a chain, or neither. */
  public static List<JwtVerifier> jwtVerifiers(IdentityResolver resolver) {
    List<JwtVerifier> out = new ArrayList<>();
    if (resolver instanceof JwtVerifier jwt) {
      out.add(jwt);
    } else if (resolver instanceof IdentityChain chain) {
      for (IdentityResolver r : chain.resolvers) {
        out.addAll(jwtVerifiers(r));
      }
    }
    return out;
  }
}
