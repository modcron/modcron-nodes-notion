// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A single page that cannot be read is said in words that quote no answer cap. */
class SingleAnswerTooLargeTest {

  @BeforeEach
  void freshGate() {
    // the gate is shared by every test class in this JVM: an earlier class's turns would make this
    // call wait longer than the test waits for its error
    Gate.reset();
  }

  @Test
  void anAnswerOverTheStopIsRefusedInWords() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", x -> overTheStop(x, "{\"object\":\"list\",\"has_more\":false,\"results\":[{\"object\":\"page\",\"id\":\"22222222-2222-4222-8222-222222222222\",\"created_time\":\"2026-01-01T00:00:00.000Z\",\"last_edited_time\":\"2026-01-01T00:00:00.000Z\",\"properties\":{},\"url\":\"", "\"}]}"));
    server.start();
    try {
      var account = new NotionAccount(FakeNotion.TOKEN, "http://127.0.0.1:" + server.getAddress().getPort(), null);
      try (NodeHarness h =
          NodeHarness.of(Notion.class)
              .config(Map.of("account", "acct", "operation", "query database", "database", FakeNotion.DB))
              .service("acct", account)
              .start()) {
        h.send("{}");
        String what = h.nextError().error().what();
        assertThat(what)
            .contains("a single page cannot be read. The answer from Notion is larger than " + (NotionApi.ANSWER_STOP_BYTES >> 20) + " MB")
            .contains("Use a database with fewer or shorter properties: a single page cannot be read");
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aSinglePageTooLargeToReadAsksForAChangeInTheTrigger() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/v1/users/me", x -> {
      byte[] me = "{\"id\":\"u\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      x.getResponseHeaders().add("Content-Type", "application/json");
      x.sendResponseHeaders(200, me.length);
      x.getResponseBody().write(me);
      x.close();
    });
    server.createContext("/", x -> overTheStop(x, "{\"object\":\"list\",\"has_more\":false,\"results\":[{\"object\":\"page\",\"id\":\"22222222-2222-4222-8222-222222222222\",\"created_time\":\"2026-01-01T00:00:00.000Z\",\"last_edited_time\":\"2026-01-01T00:00:00.000Z\",\"properties\":{},\"url\":\"", "\"}]}"));
    server.start();
    try {
      var account = new NotionAccount(FakeNotion.TOKEN, "http://127.0.0.1:" + server.getAddress().getPort(), null);
      try (NodeHarness h = Rounds.started(NodeHarness.of(NotionIn.class).config(Map.of("account", "acct", "database", FakeNotion.DB)).service("acct", account))) {
        assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("a single page cannot be read");
      }
    } finally {
      server.stop(0);
    }
  }

  /** A well-formed answer one MB over the stop, whose length is not said, so only counting it can refuse it. */
  private static void overTheStop(com.sun.net.httpserver.HttpExchange x, String head, String tail) throws java.io.IOException {
    x.getResponseHeaders().add("Content-Type", "application/json");
    x.sendResponseHeaders(200, 0);
    try (var out = x.getResponseBody()) {
      out.write(head.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      byte[] text = new byte[1 << 20];
      java.util.Arrays.fill(text, (byte) 'x');
      for (int i = 0; i <= NotionApi.ANSWER_STOP_BYTES >> 20; i++) {
        out.write(text);
      }
      out.write(tail.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } catch (java.io.IOException gone) {
      // the client stopped reading
    }
  }
}
