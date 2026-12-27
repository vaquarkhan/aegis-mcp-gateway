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
package io.github.vaquarkhan.aegis.config.approval;

import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.spi.ApprovalNotifier;
import io.github.vaquarkhan.aegis.mcp.http.BoundedHttp;
import io.github.vaquarkhan.aegis.mcp.http.OutboundHttp;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * {@code approval.notify}: posts a small signed JSON event to one HTTPS endpoint when an approval
 * request opens and when it is decided.
 *
 * <p>Delivery is best effort and off the request path. An event is queued and sent by a small
 * bounded worker pool, tried twice, and then given up. A slow receiver does not block later events
 * while a worker is free. A full queue drops the event. None of this can change the outcome of a
 * tool call or of a decision; the result is only counted ({@code sent}, {@code failed}, {@code
 * dropped}) and logged.
 *
 * <p>The receiver checks {@code X-Aegis-Signature: sha256=<hex>}, an HMAC-SHA256 with the shared
 * key over {@code <X-Aegis-Timestamp>.<body>}, and refuses a timestamp that is too old. The event
 * names the request and carries a {@code deliveryId} of its own, which is the same on both
 * attempts, so a receiver can refuse a repeat or a replay. It holds no argument map, no preview and
 * no token.
 */
public final class ApprovalWebhook implements ApprovalNotifier, AutoCloseable {

  public static final String EVENT_HEADER = "X-Aegis-Event";
  public static final String TIMESTAMP_HEADER = "X-Aegis-Timestamp";
  public static final String SIGNATURE_HEADER = "X-Aegis-Signature";

  /** Events waiting to be sent; one more is dropped. */
  static final int MAX_QUEUE = 256;

  /** Concurrent deliveries so one slow receiver does not hold every later event. */
  static final int WORKERS = 4;

  private static final int MAX_RESPONSE_BYTES = 4096;
  private static final System.Logger LOG = System.getLogger(ApprovalWebhook.class.getName());

  private final URI url;
  private final byte[] key;
  private final Duration timeout;
  private final OutboundHttp http;
  private final Consumer<String> outcomes;
  private final Clock clock;
  private final ThreadPoolExecutor worker;

  /**
   * @param url where events are posted; the caller has already checked it against the egress rules
   * @param key shared HMAC key
   * @param timeout time allowed for one attempt
   * @param http transport that pins the destination through the egress guard
   * @param outcomes told {@code sent}, {@code failed} or {@code dropped} for each event; may be
   *     null
   */
  public ApprovalWebhook(
      URI url,
      byte[] key,
      Duration timeout,
      OutboundHttp http,
      Consumer<String> outcomes,
      Clock clock) {
    if (key == null || key.length < 32) {
      throw new IllegalArgumentException("the notification key must be at least 32 bytes");
    }
    this.url = url;
    this.key = key.clone();
    this.timeout = timeout;
    this.http = http;
    this.outcomes = outcomes == null ? r -> {} : outcomes;
    this.clock = clock;
    AtomicInteger next = new AtomicInteger();
    this.worker =
        new ThreadPoolExecutor(
            WORKERS,
            WORKERS,
            30L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_QUEUE),
            r -> {
              Thread t = new Thread(r, "aegis-approval-notify-" + next.incrementAndGet());
              t.setDaemon(true);
              return t;
            },
            new ThreadPoolExecutor.AbortPolicy());
    // No thread exists until the first event, and idle ones end by themselves.
    this.worker.allowCoreThreadTimeOut(true);
  }

  @Override
  public void notify(Map<String, Object> event) {
    byte[] body = Json.writeBytes(event);
    String name = String.valueOf(event.get("event"));
    try {
      worker.execute(() -> deliver(name, body));
    } catch (RejectedExecutionException e) {
      outcomes.accept("dropped");
      LOG.log(System.Logger.Level.WARNING, "approval notification dropped: the queue is full");
    }
  }

  private void deliver(String name, byte[] body) {
    for (int attempt = 1; attempt <= 2; attempt++) {
      try {
        String timestamp = Long.toString(clock.instant().getEpochSecond());
        HttpRequest request =
            HttpRequest.newBuilder(url)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header(EVENT_HEADER, name)
                .header(TIMESTAMP_HEADER, timestamp)
                .header(SIGNATURE_HEADER, "sha256=" + sign(key, timestamp, body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        BoundedHttp.Result response = http.send(request, MAX_RESPONSE_BYTES, timeout.toMillis());
        if (response.status() >= 200 && response.status() < 300) {
          outcomes.accept("sent");
          return;
        }
        LOG.log(
            System.Logger.Level.WARNING,
            "approval notification attempt " + attempt + " got HTTP " + response.status());
      } catch (Exception e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "approval notification attempt "
                + attempt
                + " failed ("
                + e.getClass().getSimpleName()
                + ")");
      }
    }
    outcomes.accept("failed");
  }

  /** The signature a receiver recomputes: HMAC-SHA256 over {@code timestamp + "." + body}. */
  public static String sign(byte[] key, String timestamp, byte[] body) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      mac.update(timestamp.getBytes(StandardCharsets.UTF_8));
      mac.update((byte) '.');
      return HexFormat.of().formatHex(mac.doFinal(body));
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException("HmacSHA256 is not available", e);
    }
  }

  /** Stops accepting events and waits briefly for the ones already queued. */
  @Override
  public void close() {
    worker.shutdown();
    try {
      if (!worker.awaitTermination(2, TimeUnit.SECONDS)) {
        worker.shutdownNow();
      }
    } catch (InterruptedException e) {
      worker.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }
}
