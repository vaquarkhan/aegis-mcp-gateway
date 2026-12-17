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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.mcp.http.OutboundHttp;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The approval notification webhook: what it sends, how it signs, and that failure is contained.
 */
class ApprovalWebhookTest {

  private static final byte[] KEY = "w".repeat(40).getBytes(StandardCharsets.UTF_8);
  private static final OutboundHttp HTTP = OutboundHttp.jdk(HttpClient.newHttpClient());

  private static void await(List<String> outcomes, int count) throws Exception {
    long deadline = System.currentTimeMillis() + 15_000;
    while (outcomes.size() < count && System.currentTimeMillis() < deadline) {
      Thread.sleep(25);
    }
    assertEquals(count, outcomes.size(), outcomes.toString());
  }

  @Test
  void anEventIsPostedOnceWithASignatureTheReceiverCanCheck() throws Exception {
    List<String[]> received = Collections.synchronizedList(new ArrayList<>());
    HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    receiver.createContext(
        "/hook",
        ex -> {
          received.add(
              new String[] {
                ex.getRequestHeaders().getFirst(ApprovalWebhook.EVENT_HEADER),
                ex.getRequestHeaders().getFirst(ApprovalWebhook.TIMESTAMP_HEADER),
                ex.getRequestHeaders().getFirst(ApprovalWebhook.SIGNATURE_HEADER),
                new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
              });
          ex.sendResponseHeaders(204, -1);
          ex.close();
        });
    receiver.start();
    List<String> outcomes = Collections.synchronizedList(new ArrayList<>());
    URI url = URI.create("http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook");
    try (ApprovalWebhook webhook =
        new ApprovalWebhook(
            url, KEY, Duration.ofSeconds(2), HTTP, outcomes::add, Clock.systemUTC())) {
      webhook.notify(Map.of("event", "APPROVAL_REQUESTED", "approvalRequestId", "apr_1"));
      await(outcomes, 1);
      assertEquals(List.of("sent"), outcomes);
      assertEquals(1, received.size(), "delivered once, not once per attempt");
      String[] r = received.get(0);
      assertEquals("APPROVAL_REQUESTED", r[0]);
      assertEquals(
          "sha256=" + ApprovalWebhook.sign(KEY, r[1], r[3].getBytes(StandardCharsets.UTF_8)), r[2]);
      assertEquals("apr_1", Json.parseObject(r[3]).get("approvalRequestId"));
      // Another key or another body does not produce the same signature.
      assertTrue(
          !r[2].equals(
              "sha256="
                  + ApprovalWebhook.sign(
                      "x".repeat(40).getBytes(StandardCharsets.UTF_8),
                      r[1],
                      r[3].getBytes(StandardCharsets.UTF_8))));
    } finally {
      receiver.stop(0);
    }
  }

  @Test
  void aReceiverThatIsDownOrAnswersAnErrorIsCountedAndNothingIsThrown() throws Exception {
    // A port nothing listens on.
    HttpServer closed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int deadPort = closed.getAddress().getPort();
    closed.stop(0);
    List<String> outcomes = Collections.synchronizedList(new ArrayList<>());
    try (ApprovalWebhook webhook =
        new ApprovalWebhook(
            URI.create("http://127.0.0.1:" + deadPort + "/hook"),
            KEY,
            Duration.ofMillis(500),
            HTTP,
            outcomes::add,
            Clock.systemUTC())) {
      webhook.notify(Map.of("event", "APPROVAL_DECIDED"));
      await(outcomes, 1);
      assertEquals(List.of("failed"), outcomes);
    }

    AtomicInteger attempts = new AtomicInteger();
    HttpServer failing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    failing.createContext(
        "/hook",
        ex -> {
          attempts.incrementAndGet();
          ex.sendResponseHeaders(500, -1);
          ex.close();
        });
    failing.start();
    List<String> second = Collections.synchronizedList(new ArrayList<>());
    try (ApprovalWebhook webhook =
        new ApprovalWebhook(
            URI.create("http://127.0.0.1:" + failing.getAddress().getPort() + "/hook"),
            KEY,
            Duration.ofSeconds(2),
            HTTP,
            second::add,
            Clock.systemUTC())) {
      webhook.notify(Map.of("event", "APPROVAL_DECIDED"));
      await(second, 1);
      assertEquals(List.of("failed"), second);
      assertEquals(2, attempts.get(), "tried twice, then given up");
    } finally {
      failing.stop(0);
    }
  }

  @Test
  void aShortKeyIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ApprovalWebhook(
                URI.create("https://portal.example.org/hook"),
                "short".getBytes(StandardCharsets.UTF_8),
                Duration.ofSeconds(1),
                HTTP,
                null,
                Clock.systemUTC()));
  }

  @Test
  void aSlowReceiverDoesNotBlockALaterEvent() throws Exception {
    CountDownLatch firstEntered = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    AtomicInteger completed = new AtomicInteger();
    HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    // The JDK server is single-threaded unless an executor is set; without one the second
    // delivery could not run while the first handler was held.
    ExecutorService receiverPool = Executors.newCachedThreadPool();
    receiver.setExecutor(receiverPool);
    receiver.createContext(
        "/hook",
        ex -> {
          try {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("apr_slow")) {
              firstEntered.countDown();
              if (!releaseFirst.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("slow receiver was not released");
              }
            }
            completed.incrementAndGet();
            ex.sendResponseHeaders(204, -1);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ex.sendResponseHeaders(500, -1);
          } finally {
            ex.close();
          }
        });
    receiver.start();
    List<String> outcomes = Collections.synchronizedList(new ArrayList<>());
    URI url = URI.create("http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook");
    try (ApprovalWebhook webhook =
        new ApprovalWebhook(
            url, KEY, Duration.ofSeconds(5), HTTP, outcomes::add, Clock.systemUTC())) {
      webhook.notify(Map.of("event", "APPROVAL_REQUESTED", "approvalRequestId", "apr_slow"));
      assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "slow delivery should have started");
      webhook.notify(Map.of("event", "APPROVAL_REQUESTED", "approvalRequestId", "apr_fast"));
      await(outcomes, 1);
      assertEquals(List.of("sent"), outcomes);
      assertEquals(
          1, completed.get(), "the later event finished while the slow delivery was still held");
      releaseFirst.countDown();
      await(outcomes, 2);
      assertEquals(List.of("sent", "sent"), outcomes);
      assertEquals(2, completed.get());
    } finally {
      releaseFirst.countDown();
      receiver.stop(0);
      receiverPool.shutdownNow();
    }
  }
}
