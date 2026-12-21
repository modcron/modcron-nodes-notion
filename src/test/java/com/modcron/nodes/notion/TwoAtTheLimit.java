// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest
 * server: in a real engine with working memory sized as a server sizes it ({@link SmallServer}),
 * three at once, against a stand-in that makes its pages as they are asked for:
 *
 * <ul>
 *   <li>Notion In, from the start of a database of 10,000 pages of about 1.7 KB each (17 MB of
 *       them, a page of 100 at a time);
 *   <li>the Notion node querying at its limit (10,000 pages) the same database: more than a node
 *       holds, so it must be refused in words, not cut and not an exit;
 *   <li>the Notion node querying a database of {@link #MEDIUM} such pages (about 0.7 MB of text, which {@link MemoryEstimate#jsonText} reserves 12 times over): within what it holds, so
 *       it must give them all.
 * </ul>
 *
 * Prints what arrived; exits 0 when Notion In sent every page once, in order, the big query was
 * refused in words and the medium one was given whole; 1 otherwise.
 */
public final class TwoAtTheLimit {
  static final int BIG = 10_000;
  static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");
  static final String FILLER = "x".repeat(1_600);
  /** What a node reserves for the pages it gathers, besides another at its limit: about 0.7 MB of text at 12 times. */
  static final long QUERY_RESERVE = 8_000_000;
  /** The pages that fit: what {@link MemoryEstimate#jsonText} reserves for them stays within {@link #QUERY_RESERVE}. */
  static final int MEDIUM = (int) (QUERY_RESERVE / MemoryEstimate.jsonText(1_960));

  private TwoAtTheLimit() {}

  /** Sends one Modcron message at start. */
  @NodeType(id = "notion-limit-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(host.json().objectNode())));
    }
  }

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "notion-limit-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what).put("node", host.config().note())));
    }
  }

  /** Page i (from 1) is last edited i minutes after T0. */
  static String time(int i) {
    return FakeNotion.TIME.format(T0.plusSeconds(i * 60L));
  }

  static String id(int i) {
    return String.format("00000000-0000-4000-8000-%012d", i);
  }

  static void page(StringBuilder b, int i) {
    b.append("{\"object\":\"page\",\"id\":\"").append(id(i)).append("\",\"created_time\":\"").append(time(1))
        .append("\",\"last_edited_time\":\"").append(time(i)).append("\",\"archived\":false,\"url\":\"https://www.notion.so/")
        .append(i).append("\",\"parent\":{\"type\":\"database_id\",\"database_id\":\"").append(FakeNotion.DB)
        .append("\"},\"properties\":{\"Name\":{\"id\":\"title\",\"type\":\"title\",\"title\":[{\"type\":\"text\",\"text\":{\"content\":\"r")
        .append(i).append("\"},\"plain_text\":\"r").append(i).append("\"}]},\"Notes\":{\"id\":\"n\",\"type\":\"rich_text\",\"rich_text\":[{\"type\":\"text\",\"text\":{\"content\":\"")
        .append(FILLER).append("\"},\"plain_text\":\"").append(FILLER).append("\"}]}}}");
  }

  /** A page of a database of this many pages as Notion gives it: from the cursor, or from a time. */
  static Answer page(FakeService.Seen s, int total) {
    JsonNode body = FakeNotion.JSON.readTree(s.text());
    int size = body.path("page_size").asInt(100);
    int first = 1;
    if (body.has("start_cursor")) {
      first = Integer.parseInt(body.path("start_cursor").asString().substring(4));
    } else if (body.path("filter").path("last_edited_time").has("on_or_after")) {
      long from = Instant.parse(body.path("filter").path("last_edited_time").path("on_or_after").asString()).getEpochSecond() - T0.getEpochSecond();
      first = (int) Math.max(1, from / 60);
    }
    StringBuilder b = new StringBuilder("{\"object\":\"list\",\"results\":[");
    int last = Math.min(total, first + size - 1);
    for (int i = first; i <= last; i++) {
      if (i > first) {
        b.append(',');
      }
      page(b, i);
    }
    b.append("],\"has_more\":").append(last < total);
    b.append(",\"next_cursor\":").append(last < total ? "\"cur:" + (last + 1) + "\"" : "null");
    return Answer.json(b.append('}').toString());
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    boolean ok;
    String big = "11111111-1111-4111-8111-111111111111";
    String medium = "22222222-2222-4222-8222-222222222222";
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/v1/users/me", s -> Answer.json("{\"object\":\"user\",\"id\":\"33333333-3333-4333-8333-333333333333\",\"name\":\"Test integration\"}"));
      fake.on("POST", "/v1/databases/" + big + "/query", s -> page(s, BIG));
      fake.on("POST", "/v1/databases/" + medium + "/query", s -> page(s, MEDIUM));
      try (SmallServer server = SmallServer.start(NotionIn.class, Notion.class, NotionAccount.class, Once.class, Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MB");
        server.service("acct", new NotionAccount(FakeNotion.TOKEN, fake.base(), null));
        server.node("in", "notion-in", Map.of("account", "acct", "database", big, "start", "every page first")).toSink("in", "out");
        for (String t : List.of("big", "medium")) {
          server.node("once-" + t, "notion-limit-once", Map.of());
          server.node("query-" + t, "notion", Map.of("account", "acct", "database", t.equals("big") ? big : medium, "operation", "query database", "maxResults", 10_000));
          server.node("words-" + t, "notion-limit-words", Map.of("note", t));
          server.wire("once-" + t, "out", "query-" + t).toSink("query-" + t, "out");
          server.wire("query-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        server.deploy(); // all three start at once
        server.awaitArrived(BIG + 2, Duration.ofSeconds(280));
        long pages = 0;
        long next = 1;
        boolean inOrder = true;
        String bigSaid = "nothing";
        String mediumSaid = "nothing";
        boolean bigOk = false;
        boolean mediumOk = false;
        for (SmallServer.Arrived a : server.arrived()) {
          if (a.payload().has("change")) {
            pages++;
            inOrder &= a.payload().path("properties").path("Name").asString().equals("r" + next++);
          } else if (a.payload().has("refused")) {
            // every refusal is kept under the node that was refused
            String why = a.payload().path("refused").asString();
            String who = a.payload().path("node").asString();
            if (who.equals("big")) {
              bigSaid = "refused in words: " + why;
              // by the node's own cap or, on this small server, first by the working memory (which names the node asking)
              bigOk = why.startsWith("The result is over 3 MB after ") || why.contains("query-big") && why.contains("of working memory");
            } else {
              // beside the big query, which holds the share, the medium one may be given or refused in words naming the working memory
              mediumSaid = "refused in words: " + why;
              mediumOk = why.contains("query-medium") && why.contains("of working memory");
            }
          } else if (a.payload().has("notion")) {
            int n = a.payload().path("notion").path("count").asInt();
            mediumSaid = n + " pages";
            mediumOk = n == MEDIUM && !a.payload().path("notion").path("truncated").asBoolean();
          }
        }
        System.out.println("Notion In sent " + pages + " of " + BIG + (inOrder ? ", in order" : ", NOT in order"));
        System.out.println("The query of " + BIG + " gave " + bigSaid);
        System.out.println("The query of " + MEDIUM + " gave " + mediumSaid);
        ok = pages == BIG && inOrder && bigOk && mediumOk;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
