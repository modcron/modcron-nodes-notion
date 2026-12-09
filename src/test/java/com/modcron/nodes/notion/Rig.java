// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.kit.Sleeper;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Harnesses for the two node types on the stand-in Notion. */
final class Rig {
  private Rig() {}

  /** The waits Notion In's calls were asked for (a short one is slept, a long one only noted). */
  static final List<Duration> WAITS = new CopyOnWriteArrayList<>();

  /** Notion In for tests: a wait of the rate limit is slept, a long one (a 429's) is only noted. */
  @NodeType(id = "notion-in-test", name = "Notion In", category = "notion")
  public static class TestIn extends NotionIn {
    @Override
    public Sleeper waits() {
      return d -> {
        if (d.compareTo(Duration.ofSeconds(1)) > 0) {
          WAITS.add(d);
        } else {
          Thread.sleep(d.toMillis());
        }
      };
    }
  }

  /** A harness for Notion In (the test subclass) with the service "acct". */
  static NodeHarness.Builder in(FakeNotion n, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("account", "acct");
    c.put("database", FakeNotion.DB);
    c.putAll(config);
    return NodeHarness.of(TestIn.class).config(c).service("acct", n.account());
  }

  /** A harness for the Notion node with the service "acct". */
  static NodeHarness.Builder node(FakeNotion n, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("account", "acct");
    c.putAll(config);
    return NodeHarness.of(Notion.class).config(c).service("acct", n.account());
  }
}
