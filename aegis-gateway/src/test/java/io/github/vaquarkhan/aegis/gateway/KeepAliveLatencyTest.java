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
package io.github.vaquarkhan.aegis.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.json.Json;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A call on a connection that stays open must not wait for a delayed acknowledgement.
 *
 * <p>The JDK HTTP server writes the response head and the response body as two segments. Without
 * TCP_NODELAY, Nagle's algorithm holds the second segment until the client acknowledges the first.
 * Linux delays that acknowledgement by about 40 ms, so every call on a kept-open connection took
 * about 50 ms, whatever the gateway did with it. {@link AegisServer#applyServerTimeLimits} sets
 * {@code sun.net.httpserver.nodelay} to prevent it.
 *
 * <p>The JDK reads that property once per JVM, when its server classes initialise. A test in this
 * JVM would depend on which test created a server first, so the second test starts the gateway in a
 * JVM of its own, as an operator does. On an operating system that does not delay acknowledgements
 * on loopback the timing check passes with or without the property.
 */
class KeepAliveLatencyTest {

  private static final String NODELAY = "sun.net.httpserver.nodelay";
  private static final int CALLS = 40;
  private static final int DISCARDED = 10;
  // The stall is 40 ms or more per call. A call to /healthz on loopback takes well under 5 ms.
  private static final long LIMIT_MILLIS = 20;

  @TempDir Path dir;

  @Test
  void theNoDelayPropertyIsSetAndAnOperatorsValueIsKept() {
    String before = System.getProperty(NODELAY);
    try {
      System.clearProperty(NODELAY);
      AegisServer.applyServerTimeLimits();
      assertEquals("true", System.getProperty(NODELAY), "set when the operator did not set it");

      System.setProperty(NODELAY, "false");
      AegisServer.applyServerTimeLimits();
      assertEquals("false", System.getProperty(NODELAY), "an operator's value is not replaced");
    } finally {
      if (before == null) {
        System.clearProperty(NODELAY);
      } else {
        System.setProperty(NODELAY, before);
      }
    }
  }

  @Test
  void aCallOnAKeptOpenConnectionDoesNotWaitForADelayedAcknowledgement() throws Exception {
    int port = freePort();
    Path config = dir.resolve("gateway.json");
    Files.writeString(config, Json.write(config(port)));
    Path log = dir.resolve("gateway.log");

    List<String> cmd =
        List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            Main.class.getName(),
            "--config",
            config.toString());
    ProcessBuilder pb =
        new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile());
    // The gateway under test must decide the property itself.
    pb.environment().remove("JAVA_TOOL_OPTIONS");
    pb.environment().remove("JDK_JAVA_OPTIONS");
    pb.environment().put("KEEPALIVE_TEST_TOKEN", "0123456789abcdef0123456789abcdef");
    Process gateway = pb.start();
    try {
      awaitListening(gateway, port, log);

      List<Long> nanos = new ArrayList<>();
      byte[] request =
          ("GET /healthz HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII);
      try (Socket socket = new Socket()) {
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(10_000);
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
        InputStream in = socket.getInputStream();
        for (int i = 0; i < CALLS; i++) {
          long start = System.nanoTime();
          socket.getOutputStream().write(request);
          socket.getOutputStream().flush();
          int status = readResponse(in);
          long took = System.nanoTime() - start;
          assertEquals(200, status, "/healthz on the kept-open connection, call " + i);
          if (i >= DISCARDED) {
            nanos.add(took);
          }
        }
      }
      Collections.sort(nanos);
      long medianMillis = nanos.get(nanos.size() / 2) / 1_000_000;
      assertTrue(
          medianMillis < LIMIT_MILLIS,
          "median of "
              + nanos.size()
              + " calls on one kept-open connection was "
              + medianMillis
              + " ms; a value near 40 to 50 ms means the response waits for a delayed"
              + " acknowledgement ("
              + NODELAY
              + " is not in force)");
    } finally {
      gateway.destroyForcibly();
      gateway.waitFor();
    }
  }

  private static Map<String, Object> config(int port) {
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("gateway", Map.of("name", "keepalive-latency-test"));
    config.put(
        "policy",
        Map.of(
            "rules",
            List.of(
                Map.of("id", "read", "groups", List.of("readers"), "classes", List.of("READ")))));
    config.put("egress", Map.of("allowCidrs", List.of("127.0.0.1/32")));
    config.put("audit", Map.of("file", "audit.jsonl"));
    config.put(
        "sources",
        List.of(
            Map.of(
                "id",
                "inventory",
                "type",
                "http",
                // Nothing listens here and nothing is called: the test only reads /healthz.
                "baseUrl",
                "http://127.0.0.1:9",
                "tools",
                List.of(
                    Map.of(
                        "name",
                        "list_items",
                        "description",
                        "List items.",
                        "class",
                        "READ",
                        "request",
                        Map.of("path", "/items"))))));
    config.put(
        "host",
        Map.of(
            "listen",
            Map.of("host", "127.0.0.1", "port", (long) port),
            "identity",
            Map.of(
                "type",
                "static",
                "static",
                Map.of(
                    "tokens",
                    List.of(
                        Map.of(
                            "tokenEnv",
                            "KEEPALIVE_TEST_TOKEN",
                            "actor",
                            "rita",
                            "groups",
                            List.of("readers")))))));
    return config;
  }

  private static int freePort() throws IOException {
    try (ServerSocket probe = new ServerSocket()) {
      probe.bind(new InetSocketAddress("127.0.0.1", 0));
      return probe.getLocalPort();
    }
  }

  private static void awaitListening(Process gateway, int port, Path log) throws Exception {
    long deadline = System.currentTimeMillis() + 60_000;
    while (System.currentTimeMillis() < deadline) {
      if (!gateway.isAlive()) {
        throw new IllegalStateException("the gateway exited: " + Files.readString(log));
      }
      try (Socket probe = new Socket()) {
        probe.connect(new InetSocketAddress("127.0.0.1", port), 500);
        return;
      } catch (IOException notYet) {
        Thread.sleep(200);
      }
    }
    throw new IllegalStateException("the gateway did not start: " + Files.readString(log));
  }

  /** Reads one response with a Content-Length and returns its status. */
  private static int readResponse(InputStream in) throws IOException {
    StringBuilder head = new StringBuilder();
    while (head.length() < 4 || !head.substring(head.length() - 4).equals("\r\n\r\n")) {
      int b = in.read();
      if (b < 0) {
        throw new IOException("the gateway closed the connection inside a response head");
      }
      head.append((char) b);
    }
    String[] lines = head.toString().split("\r\n");
    int status = Integer.parseInt(lines[0].split(" ")[1]);
    int length = 0;
    for (String line : lines) {
      int colon = line.indexOf(':');
      if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
        length = Integer.parseInt(line.substring(colon + 1).trim());
      }
    }
    if (in.readNBytes(length).length != length) {
      throw new IOException("the gateway closed the connection inside a response body");
    }
    return status;
  }
}
