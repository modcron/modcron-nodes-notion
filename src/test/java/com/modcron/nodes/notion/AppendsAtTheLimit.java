// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The limit test's work for appends, run by {@link LimitTest} in a JVM of its own at 128 MB: three
 * Notion nodes at once each append 5,000 blocks of 800 characters (about 4 MB a Modcron message)
 * to a stand-in that answers every request with the full block objects it was sent. Each must end
 * made (all 5,000 appended) or refused in words, and the server must stay up. Exits 0 when so.
 */
public final class AppendsAtTheLimit {
  static final int BLOCKS = 12_000;
  static final int ROUNDS = 3;
  static final String PAGE = "55555555-5555-4555-8555-555555555555";

  private AppendsAtTheLimit() {}

  /** Sends one Modcron message at start, with the blocks in its payload. */
  @NodeType(id = "notion-appends-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual().start(() -> {
        try {
          ObjectNode p = host.json().objectNode();
          ArrayNode blocks = p.putArray("blocks");
          String text = "z".repeat(800);
          for (int i = 0; i < BLOCKS; i++) {
            blocks.add(text + i);
          }
          p.put("id", PAGE);
          host.emit("out", host.newMessage(p));
        } catch (RuntimeException refused) {
          REFUSED_AT_START.incrementAndGet(); // the server had no room for the message itself: also a refusal
        }
      });
    }
  }

  static final AtomicInteger REFUSED_AT_START = new AtomicInteger();

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "notion-appends-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what)));
    }
  }

  static Answer echo(FakeService.Seen s) {
    JsonNode kids = FakeNotion.JSON.readTree(s.text()).path("children");
    ObjectNode o = FakeNotion.F.objectNode();
    o.put("object", "list");
    ArrayNode r = o.putArray("results");
    int i = 0;
    for (JsonNode k : kids) {
      ObjectNode b = ((ObjectNode) k).deepCopy();
      b.put("object", "block").put("id", String.format("66666666-6666-4666-8666-%012d", i++));
      r.add(b);
    }
    return Answer.json(o.toString());
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    boolean ok;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/v1/users/me", s -> Answer.json("{\"object\":\"user\",\"id\":\"33333333-3333-4333-8333-333333333333\",\"name\":\"Test integration\"}"));
      fake.on("PATCH", "/v1/blocks/" + PAGE + "/children", AppendsAtTheLimit::echo);
      try (SmallServer server = SmallServer.start(Notion.class, NotionAccount.class, Once.class, Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service("acct", new NotionAccount(FakeNotion.TOKEN, fake.base(), null));
        for (int k = 0; k < ROUNDS; k++) {
          server.node("once-" + k, "notion-appends-once", Map.of());
          server.node("append-" + k, "notion", Map.of("account", "acct", "operation", "append blocks", "largestInput", 16));
          server.node("words-" + k, "notion-appends-words", Map.of());
          server.wire("once-" + k, "out", "append-" + k).toSink("append-" + k, "out");
          server.wire("append-" + k, "error", "words-" + k).toSink("words-" + k, "out");
        }
        server.deploy(); // all three at once
        long end = System.nanoTime() + Duration.ofSeconds(240).toNanos();
        while (server.arrived().size() + REFUSED_AT_START.get() < ROUNDS && System.nanoTime() < end) {
          Thread.sleep(200);
        }
        int made = 0;
        int refused = 0;
        for (SmallServer.Arrived a : server.arrived()) {
          if (a.payload().has("refused")) {
            refused++;
            System.out.println("Refused in words: " + a.payload().path("refused").asString());
          } else if (a.payload().path("notion").path("count").asInt() == BLOCKS) {
            made++;
          }
        }
        System.out.println("Appended whole: " + made + ", refused in words: " + refused + ", refused at the start: " + REFUSED_AT_START.get());
        ok = made + refused + REFUSED_AT_START.get() == ROUNDS;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
