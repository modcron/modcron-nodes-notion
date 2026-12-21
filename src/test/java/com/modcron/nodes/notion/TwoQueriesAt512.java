// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import java.time.Duration;
import java.util.Map;

/** A big query (BIGP pages, just under the node's own result cap) beside a medium one (MEDP pages), at once. Prints one line per query. */
public final class TwoQueriesAt512 {
  public static void main(String[] args) throws Exception {
    int bigP = 1_500, medP = 1_000;
    String big = "11111111-1111-4111-8111-111111111111", med = "22222222-2222-4222-8222-222222222222";
    boolean ok = false;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/v1/users/me", s -> Answer.json("{\"object\":\"user\",\"id\":\"33333333-3333-4333-8333-333333333333\",\"name\":\"Test integration\"}"));
      fake.on("POST", "/v1/databases/" + big + "/query", s -> TwoAtTheLimit.page(s, bigP));
      fake.on("POST", "/v1/databases/" + med + "/query", s -> TwoAtTheLimit.page(s, medP));
      try (SmallServer server = SmallServer.start(Notion.class, NotionAccount.class, TwoAtTheLimit.Once.class, TwoAtTheLimit.Words.class)) {
        System.out.println("Heap " + (Runtime.getRuntime().maxMemory() >> 20) + " MB, working memory " + (server.workBytes() >> 20) + " MB, big " + bigP + " pages, medium " + medP + " pages");
        server.service("acct", new NotionAccount(FakeNotion.TOKEN, fake.base(), null));
        for (String t : new String[] {"big", "medium"}) {
          server.node("once-" + t, "notion-limit-once", Map.of());
          server.node("query-" + t, "notion", Map.of("account", "acct", "database", t.equals("big") ? big : med, "operation", "query database", "maxResults", 10_000, "resultPath", "payload." + t));
          server.node("words-" + t, "notion-limit-words", Map.of("note", t));
          server.wire("once-" + t, "out", "query-" + t).toSink("query-" + t, "out");
          server.wire("query-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        server.deploy();
        server.awaitArrived(2, Duration.ofSeconds(60));
        Thread.sleep(1000);
        String b = "NOTHING", m = "NOTHING";
        for (SmallServer.Arrived a : server.arrived()) {
          var p = a.payload();
          if (p.has("big")) b = "GIVEN " + p.path("big").path("count").asInt();
          if (p.has("medium")) m = "GIVEN " + p.path("medium").path("count").asInt();
          if (p.has("refused")) {
            String w = p.path("refused").asString();
            if (w.contains("'query-medium'")) m = "REFUSED: " + w.substring(0, Math.min(110, w.length()));
            else if (w.contains("'query-big'")) b = "REFUSED: " + w.substring(0, Math.min(110, w.length()));
            else { if (b.equals("NOTHING")) b = "REFUSED(other): " + w.substring(0, Math.min(110, w.length())); }
          }
        }
        System.out.println("PAIR big=" + b + " | medium=" + m);
        ok = m.startsWith("GIVEN " + medP) && (b.startsWith("GIVEN") || b.startsWith("REFUSED"));
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
