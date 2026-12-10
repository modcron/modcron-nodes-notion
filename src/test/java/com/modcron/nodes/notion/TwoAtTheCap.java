// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.MemoryEstimate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The cap test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest server:
 * two queries at once, each over a database of just under the node's result cap ({@link
 * Notion#RESULT_CHARS} of text, so within what a node may hold), in a real engine with working
 * memory sized as a server sizes it ({@link SmallServer}).
 *
 * <p>Each query holds its gathered pages as parsed JSON, which {@link MemoryEstimate#jsonText}
 * counts at 12 times their text; a node must reserve what it really holds, so that the second
 * query waits for room or is refused in words, and neither ends in an exit.
 *
 * <p>Prints what arrived; exits 0 when each query gave all its pages or was refused in words
 * naming the working memory or the cap; 1 otherwise (an exit by out of memory is the test's red).
 */
public final class TwoAtTheCap {
  /** Pages whose text is just under the node's result cap (about 1.95 KB of kept text each). */
  static final int CAP_PAGES = (int) (Notion.RESULT_CHARS * 95 / 100 / 1_960);
  /** Pages that one query can hold alone but two cannot at once: {@link MemoryEstimate#jsonText} reserves about 10 MB for them, of the 16 MiB share. */
  static final int SHARE_PAGES = (int) (10_000_000 / MemoryEstimate.jsonText(1_960));
  static int PAGES = CAP_PAGES;
  static final Instant T0 = TwoAtTheLimit.T0;

  private TwoAtTheCap() {}

  public static void main(String[] args) throws Exception {
    boolean share = args.length > 0 && args[0].equals("share");
    PAGES = share ? SHARE_PAGES : CAP_PAGES;
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB, pages per query: " + PAGES);
    boolean ok;
    String[] db = {"11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222"};
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/v1/users/me", s -> Answer.json("{\"object\":\"user\",\"id\":\"33333333-3333-4333-8333-333333333333\",\"name\":\"Test integration\"}"));
      for (String d : db) {
        fake.on("POST", "/v1/databases/" + d + "/query", s -> TwoAtTheLimit.page(s, PAGES));
      }
      try (SmallServer server = SmallServer.start(Notion.class, NotionAccount.class, TwoAtTheLimit.Once.class, TwoAtTheLimit.Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service("acct", new NotionAccount(FakeNotion.TOKEN, fake.base(), null));
        for (int i = 0; i < 2; i++) {
          String t = "q" + i;
          server.node("once-" + t, "notion-limit-once", Map.of());
          server.node("query-" + t, "notion", Map.of("account", "acct", "database", db[i], "operation", "query database", "maxResults", 10_000, "resultPath", "payload." + t));
          server.node("words-" + t, "notion-limit-words", Map.of());
          server.wire("once-" + t, "out", "query-" + t).toSink("query-" + t, "out");
          server.wire("query-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        server.deploy(); // both start at once
        server.awaitArrived(2, Duration.ofSeconds(200));
        int given = 0;
        int refused = 0;
        boolean fine = true;
        for (SmallServer.Arrived a : server.arrived()) {
          if (a.payload().has("refused")) {
            String why = a.payload().path("refused").asString();
            System.out.println("refused in words: " + why);
            refused++;
            fine &= why.contains("working memory");
          } else {
            for (String t : List.of("q0", "q1")) {
              if (a.payload().has(t)) {
                int n = a.payload().path(t).path("count").asInt();
                System.out.println(t + " gave " + n + " pages");
                given++;
                fine &= n == PAGES && !a.payload().path(t).path("truncated").asBoolean();
              }
            }
          }
        }
        System.out.println("given " + given + ", refused " + refused);
        // the share holds one such query, not two: at least one is given whole, the other whole or refused in words
        ok = fine && given + refused == 2 && (!share || given >= 1);
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
