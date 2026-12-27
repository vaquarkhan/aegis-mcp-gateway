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
package io.github.vaquarkhan.aegis.engine.model;

import java.util.Locale;
import java.util.Optional;

/**
 * A request id chosen by the system in front of the gateway (a model gateway's prompt-log id, a
 * portal's request id), carried for the duration of one request so the audit record and the
 * exported span can be joined to that system's own record.
 *
 * <p>Where it comes from: the HTTP header the operator named in {@code server.correlationHeader}
 * when it carries a valid value, else the MCP request's {@code params._meta} under {@link
 * #META_KEY}. The front door binds it on the thread that runs the governance chain (the chain is
 * synchronous) and unbinds it when the request ends.
 *
 * <p>It is an identifier, not a credential and not an authorisation input: no control reads it. It
 * is written to the audit record as {@code correlationId} and exported as the span attribute {@code
 * aegis.correlation_id}. Because it is client-chosen text that ends up in a journal, only a short,
 * plain token is accepted (see {@link #accept}); anything else is ignored, exactly as an invalid
 * {@code traceparent} is.
 *
 * <p>Relation to the trace id: a W3C {@code traceparent} always wins. Only when the request carries
 * no valid {@code traceparent} and the correlation id is a UUID or 32 hex characters is it also
 * used as the trace id ({@link #traceId}), so a system that only has a UUID request id still gets
 * one id on its record, the Aegis journal and the span.
 */
public final class CorrelationId {

  /**
   * {@code params._meta} key; used when no header is configured or the configured header carries no
   * valid value. A valid configured header wins.
   */
  public static final String META_KEY = ControlTokens.META_PREFIX + "correlationId";

  /** Longest accepted value. */
  public static final int MAX_LENGTH = 128;

  private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();
  private static final String ZERO_TRACE = "0".repeat(32);

  private CorrelationId() {}

  /**
   * The value when it is an acceptable correlation id, else null: a string of 1 to {@value
   * #MAX_LENGTH} characters from {@code A-Z a-z 0-9 . _ : -}. Surrounding whitespace is removed.
   * Anything else (another type, control characters, spaces, quotes) is ignored, not repaired.
   */
  public static String accept(Object raw) {
    if (!(raw instanceof String s)) {
      return null;
    }
    String v = s.strip();
    if (v.isEmpty() || v.length() > MAX_LENGTH) {
      return null;
    }
    for (int i = 0; i < v.length(); i++) {
      char c = v.charAt(i);
      boolean ok =
          (c >= 'A' && c <= 'Z')
              || (c >= 'a' && c <= 'z')
              || (c >= '0' && c <= '9')
              || c == '.'
              || c == '_'
              || c == ':'
              || c == '-';
      if (!ok) {
        return null;
      }
    }
    return v;
  }

  /**
   * The W3C trace id this correlation id maps to: 32 lower-case hex characters when the id is a
   * UUID ({@code 8-4-4-4-12}) or 32 hex characters and not all zero; otherwise empty.
   */
  public static Optional<String> traceId(String correlationId) {
    if (correlationId == null) {
      return Optional.empty();
    }
    String v = correlationId;
    if (v.length() == 36) {
      if (v.charAt(8) != '-' || v.charAt(13) != '-' || v.charAt(18) != '-' || v.charAt(23) != '-') {
        return Optional.empty();
      }
      v =
          v.substring(0, 8)
              + v.substring(9, 13)
              + v.substring(14, 18)
              + v.substring(19, 23)
              + v.substring(24);
    }
    if (v.length() != 32) {
      return Optional.empty();
    }
    String hex = v.toLowerCase(Locale.ROOT);
    for (int i = 0; i < hex.length(); i++) {
      char c = hex.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
        return Optional.empty();
      }
    }
    return ZERO_TRACE.equals(hex) ? Optional.empty() : Optional.of(hex);
  }

  /**
   * Binds {@code id} until the returned scope is closed; the previous value is restored. A value
   * that {@link #accept} would refuse binds nothing.
   */
  public static Scope bind(String id) {
    String previous = CURRENT.get();
    String accepted = accept(id);
    if (accepted == null) {
      CURRENT.remove();
    } else {
      CURRENT.set(accepted);
    }
    return new Scope(previous);
  }

  /** The correlation id bound for the current request, if the front door received a valid one. */
  public static Optional<String> current() {
    return Optional.ofNullable(CURRENT.get());
  }

  /** Restores what was bound before; use with try-with-resources. */
  public static final class Scope implements AutoCloseable {
    private final String previous;
    private boolean closed;

    private Scope(String previous) {
      this.previous = previous;
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      if (previous == null) {
        CURRENT.remove();
      } else {
        CURRENT.set(previous);
      }
    }
  }
}
