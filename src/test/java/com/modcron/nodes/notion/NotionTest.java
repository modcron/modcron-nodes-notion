// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** The Notion node on the stand-in Notion. */
class NotionTest {
  FakeNotion notion;
  FakeNotion.Db tasks;

  @BeforeEach
  void up() throws Exception {
    Gate.reset();
    notion = FakeNotion.start();
    notion.enforceRate = false; // the tests of the rate limit turn it on
    tasks = notion.db(FakeNotion.DB, "Tasks", "Name", "title", "Status", "select", "Hours", "number", "Done", "checkbox",
        "Tags", "multi_select", "Notes", "rich_text", "Total", "formula");
  }

  @AfterEach
  void down() {
    notion.close();
  }

  static JsonNode json(String s) {
    return FakeNotion.JSON.readTree(s);
  }

  void fill(int n) {
    for (int i = 0; i < n; i++) {
      notion.add(tasks, "Name", "task " + i, "Status", i % 2 == 0 ? "Open" : "Done", "Hours", i);
    }
  }

  static Message ask(NodeHarness h, String payload) {
    h.send(payload);
    return h.next("out");
  }

  static JsonNode result(Message m) {
    return m.payload().path("notion");
  }

  Map<String, Object> db(Object... more) {
    java.util.HashMap<String, Object> c = new java.util.HashMap<>();
    c.put("database", FakeNotion.DB);
    for (int i = 0; i < more.length; i += 2) {
      c.put((String) more[i], more[i + 1]);
    }
    return c;
  }

  List<FakeNotion.Seen> queries() {
    return notion.requests("POST").stream().filter(s -> s.path().endsWith("/query")).toList();
  }

  // ---------------------------------------------------------------- query

  @Test
  void aQueryFollowsNotionsPagesUpToTheLimit() {
    fill(250);
    try (NodeHarness h = Rig.node(notion, db("maxResults", 230)).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(230);
      assertThat(r.path("pages")).hasSize(230);
      assertThat(r.path("truncated").asBoolean()).isTrue();
      assertThat(r.path("pages").get(0).path("title").asString()).isEqualTo("task 0");
      assertThat(r.path("pages").get(229).path("properties").path("Name").asString()).isEqualTo("task 229");
      assertThat(r.path("pages").get(1).path("properties").path("Status").asString()).isEqualTo("Done");
      assertThat(queries()).hasSize(3);
      assertThat(queries().get(0).json().has("start_cursor")).isFalse();
      assertThat(queries().get(1).json().path("start_cursor").asString()).isEqualTo("cur:100");
      assertThat(queries().get(2).json().path("start_cursor").asString()).isEqualTo("cur:200");
    }
  }

  @Test
  void aWholeDatabaseIsNotSaidToBeCutAndTheDefaultIs100() {
    fill(150);
    try (NodeHarness h = Rig.node(notion, db("maxResults", 1000)).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(150);
      assertThat(r.path("truncated").asBoolean()).isFalse();
      assertThat(queries()).hasSize(2);
    }
    try (NodeHarness h = Rig.node(notion, db()).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(100);
      assertThat(r.path("truncated").asBoolean()).isTrue();
    }
  }

  @Test
  void aQueryAsksForAFilterASortAndTheDatabaseByItsAddress() {
    fill(10);
    Map<String, Object> c =
        db("database", "https://www.notion.so/Tasks-" + FakeNotion.DB.replace("-", "") + "?v=abc",
            "filter", Map.of("property", "Status", "select", Map.of("equals", "Open")),
            "sort", List.of(Map.of("by", "a property", "property", "Hours", "direction", "descending")));
    try (NodeHarness h = Rig.node(notion, c).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(5);
      assertThat(r.path("pages").get(0).path("title").asString()).isEqualTo("task 8");
      JsonNode sent = queries().get(0).json();
      assertThat(sent.path("filter").path("select").path("equals").asString()).isEqualTo("Open");
      assertThat(sent.path("sorts").get(0).path("property").asString()).isEqualTo("Hours");
      assertThat(sent.path("sorts").get(0).path("direction").asString()).isEqualTo("descending");
    }
    try (NodeHarness h = Rig.node(notion, db("sort", List.of(Map.of("by", "last edited time", "direction", "ascending")))).start()) {
      ask(h, "{}");
      assertThat(queries().getLast().json().path("sorts").get(0).path("timestamp").asString()).isEqualTo("last_edited_time");
    }
  }

  @Test
  void aFilterCanComeFromTheModcronMessage() {
    fill(6);
    try (NodeHarness h = Rig.node(notion, db("filterFrom", "payload.where")).start()) {
      assertThat(result(ask(h, "{\"where\":{\"property\":\"Hours\",\"number\":{\"greater_than\":3}}}")).path("count").asInt()).isEqualTo(2);
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(6); // nothing there: no filter
      h.send("{\"where\":\"Open\"}");
      assertThat(h.nextError().error().what()).isEqualTo("The filter at payload.where must be an object, not text");
    }
  }

  @Test
  void aFilterNotionRefusesIsSaidInWords() {
    fill(2);
    try (NodeHarness h = Rig.node(notion, db("filter", Map.of("property", "Nope", "select", Map.of("equals", "x")))).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .startsWith("Notion answered 400 (validation_error): Notion refused the content of the request")
          .contains("Notion says: Could not find property with name or id: Nope");
    }
  }

  @Test
  void asNotionGivesThemKeepsEveryPropertyInItsOwnForm() {
    fill(1);
    try (NodeHarness h = Rig.node(notion, db("values", "as Notion gives them")).start()) {
      JsonNode p = result(ask(h, "{}")).path("pages").get(0);
      assertThat(p.path("properties").path("Hours").path("number").asInt()).isEqualTo(0);
      assertThat(p.path("properties").path("Name").path("title").get(0).path("plain_text").asString()).isEqualTo("task 0");
      assertThat(p.path("parent").path("database_id").asString()).isEqualTo(FakeNotion.DB);
    }
  }

  @Test
  void aResultOverWhatTheNodeHoldsIsRefusedInWordsNotCut() {
    String big = "x".repeat(60_000);
    for (int i = 0; i < 100; i++) {
      notion.add(tasks, "Name", "t" + i, "Notes", big);
    }
    try (NodeHarness h = Rig.node(notion, db("maxResults", 1000)).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).startsWith("The result is over 3 MiB after ").contains("ask for fewer (Most results) or narrow the filter");
    }
  }

  // ---------------------------------------------------------------- get

  @Test
  void aPageIsGotByItsIdOrAddress() {
    var p = notion.add(tasks, "Name", "find me", "Hours", 4);
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "get page")).start()) {
      JsonNode r = result(ask(h, "{\"id\":\"" + p.id + "\"}"));
      assertThat(r.path("id").asString()).isEqualTo(p.id);
      assertThat(r.path("title").asString()).isEqualTo("find me");
      assertThat(r.path("properties").path("Hours").asInt()).isEqualTo(4);
      assertThat(r.path("created_time").asString()).isEqualTo("2026-12-08T10:00:00.000Z");
      assertThat(result(ask(h, "{\"id\":\"https://www.notion.so/find-me-" + p.id.replace("-", "") + "\"}")).path("id").asString()).isEqualTo(p.id);
    }
  }

  @Test
  void aPageThatIsNotThereOrNotAnIdIsSaidInWords() {
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "get page")).start()) {
      h.send("{\"id\":\"99999999-9999-4999-8999-999999999999\"}");
      assertThat(h.nextError().error().what())
          .contains("Notion answered 404 (object_not_found): there is nothing with that id that the integration can see")
          .contains("share the page or database with the integration");
      h.send("{\"id\":\"nonsense\"}");
      assertThat(h.nextError().error().what()).startsWith("'nonsense' is not a page id");
      h.send("{}");
      assertThat(h.nextError().error().what()).startsWith("There is no page (");
    }
  }

  // ---------------------------------------------------------------- create

  @Test
  void aPageIsCreatedFromSimpleValuesByTheDatabasesTypes() {
    try (NodeHarness h = Rig.node(notion, db("operation", "create page")).start()) {
      JsonNode r =
          result(ask(h, "{\"properties\":{\"Name\":\"Write docs\",\"Status\":\"Open\",\"Hours\":\"1.5\",\"Done\":false,\"Tags\":[\"a\",\"b\"],\"Notes\":\"hi\"}}"));
      assertThat(r.path("title").asString()).isEqualTo("Write docs");
      assertThat(r.path("properties").path("Hours").asDouble()).isEqualTo(1.5);
      assertThat(r.path("properties").path("Tags").toString()).isEqualTo("[\"a\",\"b\"]");
      assertThat(notion.pages).hasSize(1);
      JsonNode sent = notion.requests("POST").stream().filter(s -> s.path().equals("/v1/pages")).findFirst().orElseThrow().json();
      assertThat(sent.path("parent").path("database_id").asString()).isEqualTo(FakeNotion.DB);
      assertThat(sent.path("properties").path("Status").path("select").path("name").asString()).isEqualTo("Open");
      assertThat(sent.has("children")).isFalse();
      assertThat(notion.requests("GET").stream().filter(s -> s.path().equals("/v1/databases/" + FakeNotion.DB))).hasSize(1);
    }
  }

  @Test
  void valuesInNotionsOwnFormNeedNoLookOfTheDatabase() {
    try (NodeHarness h = Rig.node(notion, db("operation", "create page", "data", "payload.mine")).start()) {
      JsonNode r = result(ask(h, "{\"mine\":{\"Name\":{\"title\":[{\"text\":{\"content\":\"native\"}}]}}}"));
      assertThat(r.path("title").asString()).isEqualTo("native");
      assertThat(notion.requests("GET")).noneMatch(s -> s.path().startsWith("/v1/databases/"));
    }
  }

  @Test
  void whatCannotBeCreatedIsSaidInWordsAndNothingIsSent() {
    try (NodeHarness h = Rig.node(notion, db("operation", "create page")).start()) {
      h.send("{\"properties\":{\"Colour\":\"red\"}}");
      assertThat(h.nextError().error().what()).startsWith("There is no property named 'Colour' in the database " + FakeNotion.DB + " (its properties: 'Name'");
      h.send("{\"properties\":{\"Total\":3}}");
      assertThat(h.nextError().error().what()).contains("'Total' is of the type formula");
      h.send("{\"properties\":{\"Hours\":\"lots\"}}");
      assertThat(h.nextError().error().what()).contains("must be a number, not text");
      h.send("{}");
      assertThat(h.nextError().error().what()).isEqualTo("There is nothing at payload.properties in the Modcron message");
      h.send("{\"properties\":[1]}");
      assertThat(h.nextError().error().what()).isEqualTo("payload.properties must be an object of properties, not a list");
      assertThat(notion.requests("POST")).isEmpty();
    }
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "create page", "database", FakeNotion.OTHER_DB)).start()) {
      notion.db(FakeNotion.OTHER_DB, "Hidden", "Name", "title");
      h.send("{\"properties\":{\"Name\":{\"title\":[]}}}");
      assertThat(h.nextError().error().what()).contains("Notion answered 404 (object_not_found)");
    }
  }

  @Test
  void aValueNotionRefusesIsSaidInWords() {
    try (NodeHarness h = Rig.node(notion, db("operation", "create page", "data", "payload.mine")).start()) {
      h.send("{\"mine\":{\"Status\":{\"url\":\"x\"}}}");
      assertThat(h.nextError().error().what()).startsWith("Notion answered 400 (validation_error)").contains("should be a select value");
      assertThat(notion.pages).isEmpty();
    }
  }

  @Test
  void aPageWithContentIsCreatedAndMoreThan100BlocksAreAppendedAfterIt() {
    try (NodeHarness h = Rig.node(notion, db("operation", "create page", "content", "payload.body")).start()) {
      StringBuilder body = new StringBuilder("[");
      for (int i = 0; i < 250; i++) {
        body.append(i > 0 ? "," : "").append("\"line ").append(i).append("\"");
      }
      body.append("]");
      JsonNode r = result(ask(h, "{\"properties\":{\"Name\":\"Long\"},\"body\":" + body + "}"));
      FakeNotion.Pg p = notion.pages.get(r.path("id").asString());
      assertThat(p.blocks).hasSize(250);
      assertThat(notion.requests("POST").stream().filter(s -> s.path().equals("/v1/pages")).findFirst().orElseThrow().json().path("children")).hasSize(100);
      assertThat(notion.requests("PATCH")).hasSize(2);
      assertThat(p.blocks.get(249).path("paragraph").path("rich_text").get(0).path("text").path("content").asString()).isEqualTo("line 249");
    }
  }

  @Test
  void aFailedAppendAfterACreateSaysThePageWasMade() {
    StringBuilder body = new StringBuilder("[");
    for (int i = 0; i < 150; i++) {
      body.append(i > 0 ? "," : "").append("\"line ").append(i).append("\"");
    }
    body.append("]");
    for (FakeNotion.Reply bad : List.of(FakeNotion.Reply.error(400, "validation_error", "Bad block."), FakeNotion.Reply.dropped())) {
      notion.pages.clear();
      notion.failOn("PATCH", "/children", bad);
      try (NodeHarness h = Rig.node(notion, db("operation", "create page", "content", "payload.body")).start()) {
        h.send("{\"properties\":{\"Name\":\"Long\"},\"body\":" + body + "}");
        String what = h.nextError().error().what();
        String id = notion.pages.keySet().iterator().next();
        assertThat(what).startsWith("The page " + id + " was made with its properties and the first 100 of 150 blocks; appending blocks 101 to 150 failed:");
        assertThat(what).endsWith(bad.drop() ? "(they may or may not have been appended)" : "(none of them was appended)");
        assertThat(notion.pages).hasSize(1);
        assertThat(notion.requests("PATCH").stream().filter(s -> s.path().endsWith("/children")).count()).isGreaterThanOrEqualTo(1);
      }
    }
  }

  // ---------------------------------------------------------------- update, archive

  @Test
  void anUpdateChangesOnlyThePropertiesGivenAndAnEmptyValueClears() {
    var p = notion.add(tasks, "Name", "keep", "Status", "Open", "Hours", 3);
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "update page")).start()) {
      JsonNode r = result(ask(h, "{\"id\":\"" + p.id + "\",\"properties\":{\"Status\":\"Done\"}}"));
      assertThat(r.path("properties").path("Status").asString()).isEqualTo("Done");
      assertThat(r.path("properties").path("Hours").asInt()).isEqualTo(3);
      assertThat(r.path("properties").path("Name").asString()).isEqualTo("keep");
      r = result(ask(h, "{\"id\":\"" + p.id + "\",\"properties\":{\"Hours\":null,\"Status\":\"\"}}"));
      assertThat(r.path("properties").path("Hours").isNull()).isTrue();
      assertThat(r.path("properties").path("Status").isNull()).isTrue();
      assertThat(notion.requests("PATCH")).hasSize(2);
      assertThat(notion.requests("PATCH").get(0).json().path("properties").path("Status").path("select").path("name").asString()).isEqualTo("Done");
    }
  }

  @Test
  void anUpdateWithNothingToChangeOrAWrongNameIsRefusedInWords() {
    var p = notion.add(tasks, "Name", "x");
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "update page")).start()) {
      h.send("{\"id\":\"" + p.id + "\",\"properties\":{}}");
      assertThat(h.nextError().error().what()).isEqualTo("There are no properties to change");
      h.send("{\"id\":\"" + p.id + "\",\"properties\":{\"Nope\":1}}");
      assertThat(h.nextError().error().what()).startsWith("There is no property named 'Nope' in the page " + p.id);
      assertThat(notion.requests("PATCH")).isEmpty();
    }
  }

  @Test
  void aPageIsArchivedAndIsNoLongerInTheQuery() {
    var p = notion.add(tasks, "Name", "gone soon");
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "archive page")).start()) {
      JsonNode r = result(ask(h, "{\"id\":\"" + p.id + "\"}"));
      assertThat(r.path("archived").asBoolean()).isTrue();
      assertThat(notion.requests("PATCH").getFirst().json().toString()).isEqualTo("{\"archived\":true}");
    }
    try (NodeHarness h = Rig.node(notion, db()).start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isZero();
    }
  }

  // ---------------------------------------------------------------- append

  @Test
  void textsAndBlocksAreAppendedAHundredToARequest() {
    var p = notion.add(tasks, "Name", "page");
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "append blocks")).start()) {
      StringBuilder body = new StringBuilder("[{\"type\":\"heading_2\",\"heading_2\":{\"rich_text\":[{\"type\":\"text\",\"text\":{\"content\":\"Title\"}}]}}");
      for (int i = 0; i < 205; i++) {
        body.append(",\"para ").append(i).append("\"");
      }
      body.append("]");
      JsonNode r = result(ask(h, "{\"id\":\"" + p.id + "\",\"blocks\":" + body + "}"));
      assertThat(r.path("count").asInt()).isEqualTo(206);
      assertThat(r.path("blocks")).hasSize(206);
      assertThat(notion.requests("PATCH")).hasSize(3);
      assertThat(p.blocks.get(0).path("type").asString()).isEqualTo("heading_2");
      assertThat(p.blocks.get(205).path("paragraph").path("rich_text").get(0).path("text").path("content").asString()).isEqualTo("para 204");
    }
  }

  @Test
  void aSingleTextOrALongTextIsAppendedInPiecesNotionTakes() {
    var p = notion.add(tasks, "Name", "page");
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "append blocks", "content", "payload.text")).start()) {
      ask(h, "{\"id\":\"" + p.id + "\",\"text\":\"" + "y".repeat(4100) + "\"}");
      assertThat(p.blocks).hasSize(1);
      assertThat(p.blocks.get(0).path("paragraph").path("rich_text")).hasSize(3);
    }
  }

  @Test
  void whatCannotBeAppendedIsSaidInWords() {
    var p = notion.add(tasks, "Name", "page");
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "append blocks")).start()) {
      h.send("{\"id\":\"" + p.id + "\"}");
      assertThat(h.nextError().error().what()).isEqualTo("There is nothing at payload.blocks in the Modcron message");
      h.send("{\"id\":\"" + p.id + "\",\"blocks\":[]}");
      assertThat(h.nextError().error().what()).isEqualTo("There are no blocks to append");
      h.send("{\"id\":\"" + p.id + "\",\"blocks\":[\"ok\",{\"x\":1}]}");
      assertThat(h.nextError().error().what()).startsWith("Item 1 of payload.blocks must be a text or a Notion block").contains("an object that is not a block");
      h.send("{\"id\":\"" + p.id + "\",\"blocks\":[5]}");
      assertThat(h.nextError().error().what()).contains("not a number");
      assertThat(notion.requests("PATCH")).isEmpty();
    }
  }

  @Test
  void aRequestThatFailsSaysWhatWasAppendedAndWhatWasNot() {
    var p = notion.add(tasks, "Name", "page");
    StringBuilder body = new StringBuilder("[");
    for (int i = 0; i < 250; i++) {
      body.append(i > 0 ? "," : "").append("\"b").append(i).append("\"");
    }
    body.append("]");
    ObjectNode ok = FakeNotion.F.objectNode();
    ok.put("object", "list").putArray("results").addObject().put("id", "x");
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "append blocks")).start()) {
      notion.failNext(FakeNotion.Reply.json(200, ok), FakeNotion.Reply.error(400, "validation_error", "Bad block."));
      h.send("{\"id\":\"" + p.id + "\",\"blocks\":" + body + "}");
      assertThat(h.nextError().error().what())
          .startsWith("100 of 250 blocks were appended; the request for blocks 101 to 200 failed:")
          .contains("Notion says: Bad block.")
          .contains("None of those blocks was appended.")
          .contains("Blocks 201 to 250 were not tried.");
      assertThat(notion.requests("PATCH")).hasSize(2);
    }
  }

  // ---------------------------------------------------------------- search

  @Test
  void aSearchFindsPagesOrDatabasesByTitleAndOrder() {
    notion.add(tasks, "Name", "Alpha plan");
    notion.tick(120_000);
    notion.add(tasks, "Name", "Beta plan");
    notion.add(tasks, "Name", "Other");
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "search", "searchText", "{{payload.q}}")).start()) {
      JsonNode r = result(ask(h, "{\"q\":\"plan\"}"));
      assertThat(r.path("results")).hasSize(2);
      assertThat(r.path("results").get(0).path("object").asString()).isEqualTo("page");
      assertThat(r.path("truncated").asBoolean()).isFalse();
      assertThat(notion.requests("POST").getLast().json().path("filter").path("value").asString()).isEqualTo("page");
    }
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "search", "searchText", "task", "lookFor", "databases")).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("results")).hasSize(1);
      assertThat(r.path("results").get(0).path("object").asString()).isEqualTo("database");
      assertThat(r.path("results").get(0).path("title").asString()).isEqualTo("Tasks");
    }
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "search", "lookFor", "pages and databases", "order", "last edited first")).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("results")).hasSize(4);
      assertThat(r.path("results").get(0).path("title").asString()).isIn("Beta plan", "Other");
      JsonNode sent = notion.requests("POST").getLast().json();
      assertThat(sent.has("filter")).isFalse();
      assertThat(sent.path("sort").path("direction").asString()).isEqualTo("descending");
    }
  }

  // ---------------------------------------------------------------- trouble

  @Test
  void aTokenNotionRefusesRaisesTheAlarmAndIsNeverInAnError() {
    String wrong = "ntn_WRONGWRONGWRONG0123456789wrongwrongwrongwrong";
    try (NodeHarness h =
        NodeHarness.of(Notion.class)
            .config(Map.of("account", "acct", "database", FakeNotion.DB))
            .service("acct", new NotionAccount(wrong, notion.base(), null))
            .start()) {
      assertThat(h.awaitAlarm()).isNotNull();
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).startsWith("Notion answered 401 (unauthorized): the integration token was not accepted");
      assertThat(what).doesNotContain(wrong).doesNotContain("WRONGWRONG");
      assertThat(String.join("\n", h.log())).doesNotContain(wrong).doesNotContain("WRONGWRONG");
      assertThat(h.alarm().text()).doesNotContain(wrong).doesNotContain("WRONGWRONG");
    }
  }

  @Test
  void aTokenWithASpaceInItIsSaidInWordsWithoutTheToken() {
    try (NodeHarness h =
        NodeHarness.of(Notion.class)
            .config(Map.of("account", "acct", "database", FakeNotion.DB))
            .service("acct", new NotionAccount("ntn_has a space", notion.base(), null))
            .start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("has a space or a control character in it").doesNotContain("ntn_has");
    }
  }

  @Test
  void aThrottleIsWaitedOutAsRetryAfterSaysAndTriedAgain() throws Exception {
    fill(3);
    notion.failNext(FakeNotion.Reply.rateLimit(7));
    try (NodeHarness h = Rig.node(notion, db()).start()) {
      h.send("{}");
      Rounds.until(() -> h.log().stream().anyMatch(l -> l.contains("429") && l.contains("waiting 7 s")));
      assertThat(queries()).hasSize(1); // it is waiting
      h.advance(Duration.ofSeconds(7));
      assertThat(result(h.next("out")).path("count").asInt()).isEqualTo(3);
      assertThat(queries()).hasSize(2);
    }
  }

  @Test
  void aLongerWaitThanACallWaitsIsSaidInWordsAndHoldsTheIntegrationsGate() {
    fill(1);
    notion.failNext(FakeNotion.Reply.rateLimit(600));
    try (NodeHarness h = Rig.node(notion, db()).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("Notion answered 429 (rate_limited)").contains("it asked us to wait 10 min");
      assertThat(queries()).hasSize(1); // not waited out for ten minutes, not asked again
      h.send("{}"); // the gate is on hold: the next call does not walk into the limit
      Rounds.sleep(500);
      assertThat(queries()).hasSize(1);
    }
  }

  @Test
  void aCreateIsNeverSentAgainOnceItMayHaveReachedNotion() {
    for (FakeNotion.Reply lost : List.of(FakeNotion.Reply.dropped(), FakeNotion.Reply.error(502, "bad_gateway", "Bad gateway"))) {
      notion.failNext(lost);
      int before = notion.requests("POST").size();
      try (NodeHarness h = Rig.node(notion, db("operation", "create page", "data", "payload.mine")).start()) {
        h.send("{\"mine\":{\"Name\":{\"title\":[]}}}");
        String what = h.nextError().error().what();
        assertThat(what).contains("may or may not have been carried out");
        assertThat(notion.requests("POST").size() - before).as(what).isEqualTo(1);
        assertThat(notion.pages).isEmpty();
      }
    }
  }

  @Test
  void anUpdateAndAnAppendAreNeverSentAgainEither() {
    var p = notion.add(tasks, "Name", "x");
    for (String[] c : List.of(new String[] {"update page", "{\"id\":\"" + p.id + "\",\"properties\":{\"Name\":{\"title\":[]}}}"}, new String[] {"append blocks", "{\"id\":\"" + p.id + "\",\"blocks\":[\"a\"]}"})) {
      notion.failNext(FakeNotion.Reply.dropped());
      int before = notion.requests("PATCH").size();
      try (NodeHarness h = Rig.node(notion, Map.of("operation", c[0])).start()) {
        h.send(c[1]);
        assertThat(h.nextError().error().what()).contains("may or may not have been carried out");
        assertThat(notion.requests("PATCH").size() - before).isEqualTo(1);
      }
    }
  }

  @Test
  void aQueryWhoseAnswerIsLostIsAskedAgainAsItChangesNothing() {
    fill(2);
    notion.failNext(FakeNotion.Reply.dropped());
    try (NodeHarness h = Rig.node(notion, db()).start()) {
      h.send("{}");
      Rounds.until(() -> queries().size() == 1);
      for (int i = 0; i < 40 && h.received("out").isEmpty(); i++) {
        Rounds.sleep(50);
        h.advance(Duration.ofSeconds(1));
      }
      assertThat(result(h.next("out")).path("count").asInt()).isEqualTo(2);
      assertThat(queries()).hasSize(2);
    }
  }

  @Test
  void anOutageIsSaidInWordsAfterTheKitsFiveTriesOfAQuery() {
    for (int i = 0; i < 5; i++) {
      notion.failNext(FakeNotion.Reply.error(503, "service_unavailable", "Service unavailable"));
    }
    try (NodeHarness h = Rig.node(notion, db()).start()) {
      h.send("{}");
      for (int i = 0; i < 60 && h.received("error").isEmpty(); i++) {
        Rounds.sleep(50);
        h.advance(Duration.ofSeconds(5));
      }
      assertThat(queries()).hasSize(5);
      assertThat(h.nextError().error().what()).contains("Notion answered 503 (service_unavailable): Notion is having trouble; this is not a problem with the request.");
    }
  }

  @Test
  void theRateLimitIsKeptToThreeRequestsASecond() {
    notion.enforceRate = true;
    fill(3);
    try (NodeHarness h = Rig.node(notion, db()).start()) {
      for (int i = 0; i < 9; i++) {
        h.send("{}");
      }
      for (int i = 0; i < 9; i++) {
        assertThat(result(h.next("out", Duration.ofSeconds(20))).path("count").asInt()).isEqualTo(3);
      }
      assertThat(queries()).hasSize(9);
      assertThat(notion.mostInASecond()).isLessThanOrEqualTo(3);
    }
  }

  // ---------------------------------------------------------------- simulate

  @Test
  void simulatedNothingIsChangedAndAReadIsMade() {
    var p = notion.add(tasks, "Name", "keep", "Status", "Open");
    try (NodeHarness h = Rig.node(notion, db("operation", "create page")).simulating(true).start()) {
      JsonNode r = result(ask(h, "{\"properties\":{\"Name\":\"x\",\"Status\":\"Open\"}}"));
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("request").path("properties").path("Name").path("title").get(0).path("text").path("content").asString()).isEqualTo("x");
      assertThat(r.path("request").path("parent").path("database_id").asString()).isEqualTo(FakeNotion.DB);
      assertThat(notion.requests("POST")).isEmpty();
      assertThat(notion.pages).hasSize(1);
    }
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "update page")).simulating(true).start()) {
      JsonNode r = result(ask(h, "{\"id\":\"" + p.id + "\",\"properties\":{\"Status\":\"Done\"}}"));
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("page").asString()).isEqualTo(p.id);
      assertThat(notion.requests("PATCH")).isEmpty();
      assertThat(p.properties.path("Status").path("select").path("name").asString()).isEqualTo("Open");
    }
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "archive page")).simulating(true).start()) {
      assertThat(result(ask(h, "{\"id\":\"" + p.id + "\"}")).path("simulated").asBoolean()).isTrue();
      assertThat(p.archived).isFalse();
    }
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "append blocks")).simulating(true).start()) {
      JsonNode r = result(ask(h, "{\"id\":\"" + p.id + "\",\"blocks\":[\"a\",\"b\"]}"));
      assertThat(r.path("blocks").asInt()).isEqualTo(2);
      assertThat(r.path("requests").asInt()).isEqualTo(1);
      assertThat(r.path("first")).hasSize(2);
      assertThat(notion.requests("PATCH")).isEmpty();
    }
    try (NodeHarness h = Rig.node(notion, db()).simulating(true).start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(1); // a read changes nothing
    }
  }

  @Test
  void theResultGoesWhereTheResultPathSays() {
    fill(1);
    try (NodeHarness h = Rig.node(notion, db("resultPath", "payload.found")).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("found").path("count").asInt()).isEqualTo(1);
    }
  }

  @Test
  void blocksOverLargestInputAreRefusedInWordsBeforeAnythingIsSent() {
    var p = notion.add(tasks, "Name", "page");
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "append blocks", "largestInput", 1)).start()) {
      StringBuilder body = new StringBuilder("[");
      for (int i = 0; i < 30; i++) {
        body.append(i > 0 ? "," : "").append("\"").append("q".repeat(50_000)).append("\"");
      }
      h.send("{\"id\":\"" + p.id + "\",\"blocks\":" + body + "]}");
      assertThat(h.nextError().error().what()).startsWith("The blocks come to more than Largest input (1 MiB): nothing was sent");
      assertThat(notion.requests("PATCH")).isEmpty();
    }
  }

  @Test
  void aRefusalOfWorkingMemoryBetweenRequestsSaysTheNextRequestWasNotSent() {
    var p = notion.add(tasks, "Name", "page");
    StringBuilder body = new StringBuilder("[");
    for (int i = 0; i < 250; i++) {
      body.append(i > 0 ? "," : "").append("\"b").append(i).append("\"");
    }
    body.append("]");
    Notion.growHook = i -> {
      if (i == 100) {
        throw new com.modcron.node.Overloaded("no room");
      }
    };
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "append blocks")).start()) {
      h.send("{\"id\":\"" + p.id + "\",\"blocks\":" + body + "}");
      assertThat(h.nextError().error().what()).contains("100 of 250 blocks were appended, and the request for blocks 101 to 200 was not sent");
      assertThat(notion.requests("PATCH")).hasSize(1);
      assertThat(p.blocks).hasSize(100);
    } finally {
      Notion.growHook = i -> {};
    }
  }
}
