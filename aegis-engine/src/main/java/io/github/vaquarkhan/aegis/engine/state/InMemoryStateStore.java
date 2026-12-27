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
package io.github.vaquarkhan.aegis.engine.state;

import io.github.vaquarkhan.aegis.engine.spi.HighWaterStateStore;
import io.github.vaquarkhan.aegis.engine.spi.StateStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single-replica {@link StateStore}. Entry mutations that must be single-winner ({@link
 * #putIfAbsent}, {@link #compareAndSet}, {@link #put}, {@link #take}) take {@link #entryLock} so a
 * conditional write cannot report success twice under contention. Rate windows still use {@link
 * ConcurrentHashMap#compute}. Bounded: when {@code maxEntries} is reached, expired entries are
 * evicted and, if still full, new keys are refused (put-if-absent returns false, which callers
 * treat as a denial), so an attacker cannot grow memory without bound.
 */
public final class InMemoryStateStore implements HighWaterStateStore {

  /** Identity-based so map CAS/replace never confuses two entries that only agree on value. */
  private static final class Entry {
    private final String value;
    private final Instant expiresAt;

    Entry(String value, Instant expiresAt) {
      this.value = value;
      this.expiresAt = expiresAt;
    }

    String value() {
      return value;
    }

    boolean live(Instant now) {
      return expiresAt == null || now.isBefore(expiresAt);
    }
  }

  /**
   * A fixed counting window. {@code length} is recorded per window so a capacity sweep can tell an
   * expired one-minute rate window from a live one-hour budget window; sweeping by the acquiring
   * key's window length would reset every caller's hourly budget sixty seconds after it started.
   */
  private record Window(long start, long used, long length) {
    boolean expired(long nowMs) {
      return start + length <= nowMs;
    }
  }

  private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

  /** Guards entry create / conditional replace / take against a double success under contention. */
  private final Object entryLock = new Object();

  private final Clock clock;
  private final int maxEntries;
  private final AtomicInteger writesSinceSweep = new AtomicInteger();

  public InMemoryStateStore(Clock clock, int maxEntries) {
    this.clock = clock;
    this.maxEntries = maxEntries <= 0 ? 1_000_000 : maxEntries;
  }

  public InMemoryStateStore() {
    this(Clock.systemUTC(), 1_000_000);
  }

  @Override
  public boolean putIfAbsent(String key, String value, Instant expiresAt) {
    Instant now = clock.instant();
    if (!capacityFor(key, now)) {
      return false;
    }
    synchronized (entryLock) {
      Entry cur = entries.get(key);
      if (cur != null && cur.live(now)) {
        return false;
      }
      entries.put(key, new Entry(value, expiresAt));
      return true;
    }
  }

  @Override
  public void put(String key, String value, Instant expiresAt) {
    Instant now = clock.instant();
    if (!capacityFor(key, now)) {
      throw new IllegalStateException("state store is full");
    }
    synchronized (entryLock) {
      entries.put(key, new Entry(value, expiresAt));
    }
  }

  @Override
  public boolean compareAndSet(String key, String expected, String newValue, Instant expiresAt) {
    if (expected == null || newValue == null) {
      return false;
    }
    Instant now = clock.instant();
    // One monitor for the read and conditional write (same idea as DerbyStateStore). Do not use a
    // side-effect flag inside ConcurrentHashMap.compute: a remapping retry can leave that flag
    // true after a discarded attempt.
    synchronized (entryLock) {
      Entry cur = entries.get(key);
      if (cur == null || !cur.live(now) || !expected.equals(cur.value())) {
        return false;
      }
      entries.put(key, new Entry(newValue, expiresAt));
      return true;
    }
  }

  @Override
  public Optional<String> get(String key) {
    Entry e;
    synchronized (entryLock) {
      e = entries.get(key);
      if (e == null) {
        return Optional.empty();
      }
      if (!e.live(clock.instant())) {
        entries.remove(key, e);
        return Optional.empty();
      }
    }
    return Optional.of(e.value());
  }

  @Override
  public Optional<String> take(String key) {
    synchronized (entryLock) {
      Entry e = entries.remove(key);
      if (e == null || !e.live(clock.instant())) {
        return Optional.empty();
      }
      return Optional.of(e.value());
    }
  }

  @Override
  public Map<String, String> scan(String prefix, int limit) {
    Instant now = clock.instant();
    TreeMap<String, String> out = new TreeMap<>();
    for (Map.Entry<String, Entry> e : entries.entrySet()) {
      if (e.getKey().startsWith(prefix) && e.getValue().live(now)) {
        out.put(e.getKey(), e.getValue().value());
        if (out.size() >= limit) {
          break;
        }
      }
    }
    return out;
  }

  @Override
  public long updateHighWaterMark(String key, long candidate) {
    if (candidate < 0) {
      throw new IllegalArgumentException("high-water candidate must not be negative");
    }
    Instant now = clock.instant();
    AtomicLong result = new AtomicLong();
    entries.compute(
        key,
        (k, current) -> {
          long existing =
              current == null || !current.live(now) ? 0 : parseHighWater(current.value());
          long next = Math.max(existing, candidate);
          if (next > 0) {
            result.set(next);
            return new Entry(Long.toString(next), null);
          }
          result.set(0);
          return current != null && current.live(now) ? current : null;
        });
    return result.get();
  }

  private static long parseHighWater(String value) {
    try {
      long parsed = Long.parseLong(value);
      if (parsed < 1) {
        throw new NumberFormatException();
      }
      return parsed;
    } catch (NumberFormatException e) {
      throw new IllegalStateException("state store holds an unreadable high-water mark", e);
    }
  }

  @Override
  public boolean tryAcquire(String key, long cost, long capacity, Duration window, Instant now) {
    if (cost < 0 || capacity < 0 || window == null || window.isZero() || window.isNegative()) {
      return false;
    }
    long w;
    try {
      w = window.toMillis();
    } catch (ArithmeticException e) {
      return false;
    }
    if (w <= 0) {
      return false;
    }
    long nowMs = now.toEpochMilli();
    long start = nowMs - Math.floorMod(nowMs, w);
    if (!windows.containsKey(key) && windows.size() >= maxEntries) {
      sweepWindows(nowMs);
      if (windows.size() >= maxEntries) {
        return false;
      }
    }
    AtomicBoolean admitted = new AtomicBoolean(false);
    windows.compute(
        key,
        (k, cur) -> {
          Window base = (cur == null || cur.start() != start) ? new Window(start, 0, w) : cur;
          long used = base.used();
          if (used < 0 || used > capacity || cost > capacity - used) {
            return base;
          }
          admitted.set(true);
          return new Window(start, used + cost, w);
        });
    return admitted.get();
  }

  private boolean capacityFor(String key, Instant now) {
    if (writesSinceSweep.incrementAndGet() >= 1024) {
      writesSinceSweep.set(0);
      sweep(now);
    }
    if (entries.size() < maxEntries || entries.containsKey(key)) {
      return true;
    }
    sweep(now);
    return entries.size() < maxEntries;
  }

  private void sweep(Instant now) {
    Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
    while (it.hasNext()) {
      if (!it.next().getValue().live(now)) {
        it.remove();
      }
    }
  }

  /** Removes only windows that have ended by their own length. */
  private void sweepWindows(long nowMs) {
    windows.entrySet().removeIf(e -> e.getValue().expired(nowMs));
  }

  public int size() {
    return entries.size();
  }
}
