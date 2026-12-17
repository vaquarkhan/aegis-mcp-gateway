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
package io.github.vaquarkhan.aegis.engine;

import io.github.vaquarkhan.aegis.engine.spi.StateStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * A state store that runs a test's action once, just before or just after one operation on a key
 * with a given prefix. It places one operation between two steps of another without threads, so a
 * test of an interleaving is deterministic.
 */
final class HookedStateStore implements StateStore {

  enum Op {
    GET,
    PUT,
    PUT_IF_ABSENT,
    COMPARE_AND_SET
  }

  private final StateStore delegate;
  private Op op;
  private String prefix;
  private boolean before;
  private Runnable action;

  HookedStateStore(StateStore delegate) {
    this.delegate = delegate;
  }

  /** Runs {@code action} once, before the next {@code op} on a key that starts with the prefix. */
  void before(Op op, String prefix, Runnable action) {
    arm(op, prefix, true, action);
  }

  /** Runs {@code action} once, after the next {@code op} on a key that starts with the prefix. */
  void after(Op op, String prefix, Runnable action) {
    arm(op, prefix, false, action);
  }

  private void arm(Op op, String prefix, boolean before, Runnable action) {
    this.op = op;
    this.prefix = prefix;
    this.before = before;
    this.action = action;
  }

  /** The armed action when it applies to this operation; it is disarmed so it runs only once. */
  private Runnable take(Op now, String key, boolean beforeDelegate) {
    if (action == null || op != now || before != beforeDelegate || !key.startsWith(prefix)) {
      return () -> {};
    }
    Runnable armed = action;
    action = null;
    return armed;
  }

  @Override
  public boolean putIfAbsent(String key, String value, Instant expiresAt) {
    take(Op.PUT_IF_ABSENT, key, true).run();
    boolean stored = delegate.putIfAbsent(key, value, expiresAt);
    take(Op.PUT_IF_ABSENT, key, false).run();
    return stored;
  }

  @Override
  public void put(String key, String value, Instant expiresAt) {
    take(Op.PUT, key, true).run();
    delegate.put(key, value, expiresAt);
    take(Op.PUT, key, false).run();
  }

  @Override
  public boolean compareAndSet(String key, String expected, String newValue, Instant expiresAt) {
    take(Op.COMPARE_AND_SET, key, true).run();
    boolean stored = delegate.compareAndSet(key, expected, newValue, expiresAt);
    take(Op.COMPARE_AND_SET, key, false).run();
    return stored;
  }

  @Override
  public Optional<String> get(String key) {
    take(Op.GET, key, true).run();
    Optional<String> value = delegate.get(key);
    take(Op.GET, key, false).run();
    return value;
  }

  @Override
  public Optional<String> take(String key) {
    return delegate.take(key);
  }

  @Override
  public Map<String, String> scan(String prefix, int limit) {
    return delegate.scan(prefix, limit);
  }

  @Override
  public boolean tryAcquire(String key, long cost, long capacity, Duration window, Instant now) {
    return delegate.tryAcquire(key, cost, capacity, window, now);
  }
}
