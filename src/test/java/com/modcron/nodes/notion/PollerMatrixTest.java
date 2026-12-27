// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.Sleeper;
import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.PollerMatrix;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The kit's poller matrix against Notion In: outage, refused sign-in, stuck, disabled, upgrade. */
class PollerMatrixTest {

  /** Notion In whose calls do not wait: the matrix's clock stands still while a call waits. */
  @NodeType(id = "notion-in-matrix", name = "Notion In", category = "notion")
  public static class MatrixIn extends NotionIn {
    @Override
    public Sleeper waits() {
      return d -> {};
    }
  }

  /** The stand-in's logic behind the kit's fake service: the same answers, on the matrix's server. */
  static Answer through(FakeNotion notion, FakeService.Seen s) {
    FakeNotion.Reply r = notion.handle(new FakeNotion.Seen(s.method(), s.path(), s.text(), System.nanoTime()), s.header("Authorization"), s.header("Notion-Version"));
    if (r.drop()) {
      return Answer.dropped();
    }
    Answer a = Answer.status(r.status(), r.body()).header("Content-Type", "application/json");
    for (Map.Entry<String, String> h : r.headers().entrySet()) {
      a = a.header(h.getKey(), h.getValue());
    }
    return a;
  }

  @AfterEach
  void noTurnsLeftAhead() {
    // the matrix's waits never wait, yet each call still moves the shared gate's next turn on: left
    // as it is, a later class's node in this JVM would really wait out those turns
    Gate.reset();
  }

  @Test
  void notionInPassesEveryRow() throws Exception {
    FakeNotion[] notion = new FakeNotion[1];
    String query = "/v1/databases/" + FakeNotion.DB + "/query";
    int[] n = {0};
    List<PollerMatrix.Row> rows =
        PollerMatrix.of(NotionIn.class)
            .harness(
                fake ->
                    NodeHarness.of(MatrixIn.class)
                        .config(Map.of("account", "acct", "database", FakeNotion.DB))
                        .service("acct", new NotionAccount(FakeNotion.TOKEN, fake.base(), null)))
            .script(
                fake -> {
                  try {
                    notion[0] = FakeNotion.start();
                  } catch (java.io.IOException e) {
                    throw new AssertionError(e);
                  }
                  notion[0].enforceRate = false;
                  var d = notion[0].db(FakeNotion.DB, "Tasks", "Name", "title");
                  notion[0].add(d, "Name", "already there");
                  fake.on("GET", "/v1/users/me", s -> through(notion[0], s));
                  fake.on("POST", query, s -> through(notion[0], s));
                })
            .pollCall("POST", query)
            .newItem(
                fake -> {
                  notion[0].tick(120_000);
                  var d = notion[0].dbs.get(FakeNotion.DB);
                  return notion[0].add(d, "Name", "item " + (n[0]++)).id;
                })
            .itemId(m -> m.payload().path("id").asString())
            .run();
    Files.createDirectories(Path.of("target"));
    Files.writeString(Path.of("target", "poller-matrix-notion-in.txt"), PollerMatrix.table(rows));
    assertThat(rows).isNotEmpty();
  }
}
