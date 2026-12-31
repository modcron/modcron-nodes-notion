// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.PollingTrigger;
import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.node.NodeType;
import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Notion In on the stand-in Notion. */
class NotionInTest {
  static final Duration EVERY = Duration.ofSeconds(60);

  FakeNotion notion;
  FakeNotion.Db tasks;

  @BeforeEach
  void up() throws Exception {
    Gate.reset();
    Rig.WAITS.clear();
    notion = FakeNotion.start();
    notion.enforceRate = false;
    tasks = notion.db(FakeNotion.DB, "Tasks", "Name", "title", "Status", "select", "Hours", "number", "Total", "formula");
  }

  @AfterEach
  void down() {
    notion.close();
  }

  static JsonNode json(String s) {
    return FakeNotion.JSON.readTree(s);
  }

  FakeNotion.Pg add(String name) {
    return notion.add(tasks, "Name", name, "Status", "Open");
  }

  /** The next minute: Notion tells a page's time to the minute. */
  void minute() {
    notion.tick(60_000);
  }

  NodeHarness.Builder in(Map<String, ?> config) {
    return Rig.in(notion, config);
  }

  static List<String> names(NodeHarness h) {
    return h.received("out").stream().map(m -> m.payload().path("title").asString()).toList();
  }

  static List<String> changes(NodeHarness h) {
    return h.received("out").stream().map(m -> m.payload().path("change").asString()).toList();
  }

  static void poll(NodeHarness h) {
    Rounds.advance(h, EVERY);
  }

  List<FakeNotion.Seen> queries() {
    return notion.requests("POST").stream().filter(s -> s.path().endsWith("/query")).toList();
  }

  // ---------------------------------------------------------------- what it sends

  @Test
  void itSendsNothingThatIsAlreadyThereThenWhatIsNewAndWhatWasEdited() {
    var a = add("old a");
    add("old b");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      assertThat(h.received("out")).isEmpty();
      poll(h);
      assertThat(h.received("out")).isEmpty(); // nothing happened: nothing sent
      minute();
      add("new c");
      minute();
      notion.change(a, "Status", "Done");
      poll(h);
      assertThat(names(h)).containsExactly("new c", "old a");
      assertThat(changes(h)).containsExactly("created", "updated");
      JsonNode m = h.received("out").get(1).payload();
      assertThat(m.path("id").asString()).isEqualTo(a.id);
      assertThat(m.path("properties").path("Status").asString()).isEqualTo("Done");
      assertThat(m.path("last_edited_time").asString()).isEqualTo("2026-12-08T10:03:00.000Z");
      assertThat(m.path("created_time").asString()).isEqualTo("2026-12-08T10:00:00.000Z");
      assertThat(m.path("database").asString()).isEqualTo(FakeNotion.DB);
      assertThat(m.path("url").asString()).startsWith("https://www.notion.so/");
      poll(h);
      assertThat(h.received("out")).hasSize(2); // no edit since: nothing again
    }
  }

  @Test
  void aPageEditedSeveralTimesBetweenPollsIsSentOnceAsItIsThen() {
    var a = add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      for (int i = 1; i <= 3; i++) {
        minute();
        notion.change(a, "Status", "step " + i);
      }
      poll(h);
      assertThat(h.received("out")).hasSize(1);
      assertThat(h.received("out").get(0).payload().path("properties").path("Status").asString()).isEqualTo("step 3");
    }
  }

  @Test
  void aPageEditedAgainInsideTheMinuteItWasSentIsSentAgain() {
    var a = add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      notion.tick(10_000);
      notion.change(a, "Status", "first"); // 10:02:10, shown as 10:02
      poll(h);
      assertThat(h.received("out")).hasSize(1);
      notion.tick(30_000);
      notion.change(a, "Status", "second"); // 10:02:40, shown as 10:02 too
      poll(h);
      assertThat(h.received("out")).hasSize(2);
      assertThat(h.received("out").get(1).payload().path("properties").path("Status").asString()).isEqualTo("second");
      assertThat(changes(h)).containsExactly("updated", "updated");
      poll(h);
      assertThat(h.received("out")).hasSize(2); // as it is now: nothing again
    }
  }

  @Test
  void aFormulaThatChangesWithNoEditIsNotAnEdit() {
    var a = add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      notion.change(a, "Hours", 1);
      poll(h);
      assertThat(h.received("out")).hasSize(1);
      var f = FakeNotion.F.objectNode();
      f.putObject("formula").put("type", "number").put("number", 99);
      f.put("id", "t").put("type", "formula");
      a.properties.set("Total", f); // a formula's value moved with no edit
      poll(h);
      assertThat(h.received("out")).hasSize(1);
    }
  }

  @Test
  void aPageMadeAndEditedBetweenPollsIsNew() {
    add("seed");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      var b = add("b");
      minute();
      notion.change(b, "Status", "Done");
      poll(h);
      assertThat(names(h)).containsExactly("b");
      assertThat(changes(h)).containsExactly("created");
    }
  }

  @Test
  void newOnlyAndEditedOnlyKeepTheirOwnAndStillMoveOn() {
    var a = add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of("send", "new")))) {
      minute();
      add("b");
      minute();
      notion.change(a, "Status", "Done");
      poll(h);
      assertThat(names(h)).containsExactly("b");
      poll(h);
      assertThat(h.received("out")).hasSize(1); // the edit of a was passed over, not kept for later
    }
    try (NodeHarness h = Rounds.started(in(Map.of("send", "edited")))) {
      minute();
      add("c");
      minute();
      notion.change(a, "Status", "Open");
      poll(h);
      assertThat(names(h)).containsExactly("a");
      assertThat(changes(h)).containsExactly("updated");
    }
  }

  @Test
  void everyPageFirstSendsWhatThereIsOldestEditFirstThenGoesOn() {
    for (int i = 0; i < 5; i++) {
      add("p" + i);
      minute();
    }
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every page first")))) {
      assertThat(names(h)).containsExactly("p0", "p1", "p2", "p3", "p4");
      assertThat(changes(h)).containsOnly("created");
      add("p5");
      poll(h);
      assertThat(names(h)).containsExactly("p0", "p1", "p2", "p3", "p4", "p5");
      poll(h);
      assertThat(h.received("out")).hasSize(6);
    }
  }

  @Test
  void aFilterOfTheUsersIsAskedWithTheWindowAndANestedAndStaysTwoDeep() {
    notion.add(tasks, "Name", "seed", "Status", "Open", "Hours", 5);
    minute();
    var filter = Map.of("and", List.of(Map.of("property", "Status", "select", Map.of("equals", "Open")), Map.of("property", "Hours", "number", Map.of("greater_than", 1))));
    try (NodeHarness h = Rounds.started(in(Map.of("filter", filter)))) {
      minute();
      notion.add(tasks, "Name", "match", "Status", "Open", "Hours", 5);
      notion.add(tasks, "Name", "wrong status", "Status", "Done", "Hours", 5);
      notion.add(tasks, "Name", "too few", "Status", "Open", "Hours", 0);
      poll(h);
      assertThat(names(h)).containsExactly("match");
      JsonNode sent = queries().getLast().json().path("filter");
      assertThat(sent.path("and")).hasSize(3); // the time, and the user's two: flat, as Notion nests two deep at most
      assertThat(sent.path("and").get(0).path("timestamp").asString()).isEqualTo("last_edited_time");
    }
    try (NodeHarness h = Rounds.started(in(Map.of("filter", Map.of("property", "Status", "select", Map.of("equals", "Open")))))) {
      minute();
      add("another");
      poll(h);
      JsonNode sent = queries().getLast().json().path("filter");
      assertThat(sent.path("and")).hasSize(2);
      assertThat(names(h)).contains("another");
    }
  }

  @Test
  void thePropertiesComeAsSimpleValuesOrAsNotionGivesThem() {
    notion.change(add("seed"), "Hours", 1);
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of("values", "as Notion gives them")))) {
      minute();
      notion.add(tasks, "Name", "x", "Hours", 2.5);
      poll(h);
      Message m = h.received("out").get(0);
      assertThat(m.payload().path("properties").path("Hours").path("number").decimalValue()).isEqualByComparingTo("2.5");
      List<String> keys = new ArrayList<>();
      m.payload().propertyNames().forEach(keys::add);
      assertThat(keys).containsExactly("id", "url", "title", "change", "created_time", "last_edited_time", "database", "properties");
    }
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      notion.add(tasks, "Name", "y", "Hours", 2.5);
      poll(h);
      assertThat(h.received("out").get(0).payload().path("properties").path("Hours").decimalValue()).isEqualByComparingTo("2.5");
    }
  }

  // ---------------------------------------------------------------- no repeat, no loss

  @Test
  void aRestartLosesAndRepeatsNothing() {
    add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      add("b");
      add("c"); // the same minute as b
      poll(h);
      assertThat(names(h)).containsExactlyInAnyOrder("b", "c");
      h.restart(); // as a server restart or an upgrade does: node context stays
      Rounds.quiet();
      assertThat(h.received("out")).hasSize(2); // nothing again
      add("d"); // the same minute as b and c, after the restart
      minute();
      add("e");
      poll(h);
      assertThat(names(h)).containsExactlyInAnyOrder("b", "c", "d", "e");
      assertThat(new HashSet<>(names(h))).hasSize(4);
      poll(h);
      assertThat(h.received("out")).hasSize(4);
    }
  }

  @Test
  void editsWhileItWasStoppedAreSentWhenItStartsAgain() {
    add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      add("while stopped");
      minute();
      add("also while stopped");
      h.restart();
      Rounds.quiet();
      poll(h);
      assertThat(names(h)).containsExactly("while stopped", "also while stopped");
    }
  }

  @Test
  void manyPagesInOneMinuteAreAllSentOnceAcrossPages() {
    for (int i = 0; i < 230; i++) {
      add("same " + i); // the clock stands still: one time for all
    }
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every page first")))) {
      assertThat(names(h)).hasSize(230);
      assertThat(new HashSet<>(names(h))).hasSize(230);
      poll(h);
      assertThat(h.received("out")).hasSize(230);
      add("one more");
      minute();
      poll(h);
      assertThat(h.received("out")).hasSize(231);
    }
  }

  @Test
  void anEditThatBecomesVisibleLateIsStillSent() {
    add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      var late = add("late"); // made first, but Notion shows it only after the next one
      late.hidden = true;
      minute();
      add("visible");
      poll(h);
      assertThat(names(h)).containsExactly("visible");
      late.hidden = false;
      poll(h);
      assertThat(names(h)).containsExactly("visible", "late");
      poll(h);
      assertThat(h.received("out")).hasSize(2);
    }
  }

  @Test
  void aBurstTheRestOfWhichIsAskedForAfterAnInterruptedPollIsNotRepeated() {
    for (int i = 0; i < 130; i++) {
      notion.tick(10_000);
      add("r" + i);
    }
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every page first")))) {
      h.restart();
      Rounds.quiet();
      poll(h);
      assertThat(names(h)).hasSize(130);
      assertThat(new HashSet<>(names(h))).hasSize(130);
    }
  }

  @Test
  void timesGivenToTheMillisecondWorkAsWell() {
    notion.minutes = false;
    var a = add("a");
    notion.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      notion.tick(1000);
      add("b");
      notion.tick(1000);
      notion.change(a, "Status", "Done");
      poll(h);
      assertThat(names(h)).containsExactly("b", "a");
      poll(h);
      assertThat(h.received("out")).hasSize(2);
    }
  }

  /** A saved place as an earlier run wrote it, put in the node's context before it starts. */
  @NodeType(id = "notion-in-placed", name = "Notion In", category = "notion")
  public static class Placed extends Rig.TestIn {
    static volatile String place;

    @Override
    protected void started(TriggerHost<Config> host) throws Exception {
      if (place != null) {
        host.context(Context.Level.NODE).set(PollingTrigger.PLACE_KEY, FakeNotion.JSON.readTree(place));
      }
      super.started(host);
    }
  }

  @Test
  void aSavedPlaceIsReadAfterAnUpgradeAndOneOfAnotherDatabaseIsNot() {
    notion.at("2026-12-08T10:01:00Z");
    add("before the window");
    notion.at("2026-12-08T10:07:00Z");
    var sent = add("already sent");
    add("same minute, not sent yet");
    notion.at("2026-12-08T10:09:00Z");
    add("new");
    notion.at("2026-12-08T10:10:00Z");
    Placed.place =
        "{\"scope\":\"" + FakeNotion.DB + "\",\"from\":\"2026-12-08T10:05:00.000Z\","
            + "\"seen\":[[\"" + sent.id + "\",\"2026-12-08T10:07:00.000Z\",\"" + Props.fingerprint(notion.pageJson(sent).path("properties")) + "\"]]}";
    try (NodeHarness h = Rounds.started(NodeHarness.of(Placed.class).config(Map.of("account", "acct", "database", FakeNotion.DB)).service("acct", notion.account()))) {
      assertThat(names(h)).containsExactly("same minute, not sent yet", "new");
      assertThat(h.log()).noneMatch(l -> l.contains("reading from the start again"));
    } finally {
      Placed.place = null;
    }
    Placed.place = "{\"scope\":\"" + FakeNotion.OTHER_DB + "\",\"from\":\"2026-12-08T09:00:00.000Z\",\"seen\":[]}";
    try (NodeHarness h = Rounds.started(NodeHarness.of(Placed.class).config(Map.of("account", "acct", "database", FakeNotion.DB)).service("acct", notion.account()))) {
      assertThat(h.received("out")).isEmpty(); // read as a first run: from now on
      assertThat(h.log()).anyMatch(l -> l.contains("The database changed: reading from the start again, as on a first run"));
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).path("scope").asString()).isEqualTo(FakeNotion.DB);
    } finally {
      Placed.place = null;
    }
  }

  @Test
  void aPlaceItDoesNotUnderstandIsSaidAndReadAsAFirstRun() {
    add("a");
    minute();
    Placed.place = "{\"cursor\":\"abc\"}";
    try (NodeHarness h = Rounds.started(NodeHarness.of(Placed.class).config(Map.of("account", "acct", "database", FakeNotion.DB)).service("acct", notion.account()))) {
      assertThat(h.received("out")).isEmpty();
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).path("scope").asString()).isEqualTo(FakeNotion.DB);
    } finally {
      Placed.place = null;
    }
  }

  // ---------------------------------------------------------------- trouble, in words

  @Test
  void aDatabaseNotSharedWithTheIntegrationIsAnAlarmFromTheFirstPollAndKeptTrying() {
    add("a");
    notion.db(FakeNotion.OTHER_DB, "Hidden", "Name", "title");
    try (NodeHarness h = Rounds.started(in(Map.of("database", FakeNotion.OTHER_DB, "start", "every page first")))) {
      assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("404");
      int asked = queries().size();
      for (int i = 0; i < 30; i++) {
        poll(h);
      }
      assertThat(queries().size()).isGreaterThan(asked + PollingTrigger.GIVE_UP_AFTER);
      assertThat(String.join("\n", h.log()))
          .contains("Notion answered 404 (object_not_found): there is nothing with that id that the integration can see")
          .doesNotContain("before the trigger stops polling");
    }
  }

  @Test
  void aForbiddenAnswerKeepsItTryingUntilItIsAllowedAgain() {
    add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      add("b");
      for (int i = 0; i < 7; i++) { // more than the five that end a refused sign-in
        notion.failNext(FakeNotion.Reply.error(403, "restricted_resource", "Insufficient permissions"));
      }
      poll(h);
      assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("403");
      for (int i = 0; i < 20 && h.alarm() != null; i++) {
        Rounds.advance(h, Duration.ofMinutes(20));
      }
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("b");
      assertThat(String.join("\n", h.log())).doesNotContain("before the trigger stops polling");
    }
  }

  @Test
  void aRefusedTokenIsTriedFiveTimesOverTheSpanAndNoMoreUntilItIsPutRight() {
    add("a");
    String wrong = "ntn_WRONGWRONGWRONG0123456789wrongwrongwrongwrong";
    NodeHarness.Builder account = NodeHarness.of(Rig.TestIn.class).config(Map.of("account", "acct", "database", FakeNotion.DB, "start", "every page first")).service("acct", new NotionAccount(wrong, notion.base(), null));
    try (NodeHarness h = Rounds.started(account)) {
      for (int i = 0; i < 16; i++) {
        poll(h);
      }
      assertThat(notion.seen).hasSizeLessThan(PollingTrigger.GIVE_UP_AFTER); // the tries are spread
      for (int i = 0; i < 24; i++) {
        poll(h);
      }
      assertThat(notion.seen).hasSize(PollingTrigger.GIVE_UP_AFTER);
      for (int i = 0; i < 30; i++) {
        poll(h);
      }
      assertThat(notion.seen).hasSize(PollingTrigger.GIVE_UP_AFTER); // the same token is not sent again
      assertThat(h.alarm().text()).contains("refused the sign-in 5 times").contains("goes on by itself").contains("401");
      assertThat(h.alarm().text()).contains("Correct the integration token in Settings");
      account.service("acct", new NotionAccount(FakeNotion.TOKEN, notion.base(), null)); // secrets are read live
      poll(h);
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("a");
    }
  }

  @Test
  void aTokenPutRightBetweenTwoTriesIsUsedAtTheNextTick() {
    add("a");
    NodeHarness.Builder account = NodeHarness.of(Rig.TestIn.class).config(Map.of("account", "acct", "database", FakeNotion.DB, "start", "every page first")).service("acct", new NotionAccount("ntn_WRONGWRONGWRONG0123456789wrongwrongwrongwrong", notion.base(), null));
    try (NodeHarness h = Rounds.started(account)) {
      for (int i = 0; i < 4; i++) {
        poll(h);
      }
      assertThat(notion.seen).hasSize(2);
      account.service("acct", new NotionAccount(FakeNotion.TOKEN, notion.base(), null));
      poll(h);
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("a");
    }
  }

  /**
   * The node's own errors that only a change of settings ends: unsorted, they would be taken for a
   * service that answers "not now", and the alarm would not say that somebody has to act.
   */
  @Test
  void whatCannotBeUsedAsItIsSetAsksForAnOperatorsChange() {
    var soft = new org.assertj.core.api.SoftAssertions();
    asksForAChange(soft, "has no integration token", in(Map.of()).service("acct", new NotionAccount("", notion.base(), null)));
    asksForAChange(soft, "Paste the token alone: the token of the service 'acct' has a space or a control character", in(Map.of()).service("acct", new NotionAccount("ntn two words", notion.base(), null)));
    asksForAChange(soft, "The API server of the Notion integration service", in(Map.of()).service("acct", new NotionAccount(FakeNotion.TOKEN, "ftp://example.org", null)));
    soft.assertAll();
  }

  private static void asksForAChange(
      org.assertj.core.api.SoftAssertions soft, String said, NodeHarness.Builder node) {
    try (NodeHarness h = Rounds.started(node)) {
      soft.assertThat(h.awaitAlarm().text()).as(said).contains("needs a change by an operator").contains(said);
    }
  }

  @Test
  void anOutageRaisesTheAlarmAndTheNextPollThatWorksClearsIt() {
    add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      add("b");
      for (int i = 0; i < 5; i++) { // all the tries of one poll
        notion.failNext(FakeNotion.Reply.error(503, "service_unavailable", "Service unavailable"));
      }
      poll(h);
      assertThat(h.awaitAlarm().text()).contains("Notion");
      for (int i = 0; i < 8 && h.alarm() != null; i++) {
        Rounds.advance(h, Duration.ofMinutes(20));
      }
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("b");
    }
  }

  @Test
  void aThrottleIsWaitedOutAsRetryAfterSaysAndNothingIsLost() {
    add("a");
    minute();
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      minute();
      add("b");
      notion.failNext(FakeNotion.Reply.rateLimit(12));
      poll(h);
      assertThat(Rig.WAITS).contains(Duration.ofSeconds(12));
      assertThat(h.log()).anyMatch(l -> l.contains("429") && l.contains("waiting 12 s"));
      assertThat(names(h)).containsExactly("b");
    }
  }

  @Test
  void theTokenIsNeverInTheLogOrTheAlarm() {
    add("a");
    String wrong = "ntn_WRONGWRONGWRONG0123456789wrongwrongwrongwrong";
    try (NodeHarness h = Rounds.started(NodeHarness.of(Rig.TestIn.class).config(Map.of("account", "acct", "database", FakeNotion.DB)).service("acct", new NotionAccount(wrong, notion.base(), null)))) {
      String alarm = h.awaitAlarm().text();
      assertThat(alarm).contains("401").doesNotContain(wrong).doesNotContain("WRONGWRONG");
      assertThat(String.join("\n", h.log())).doesNotContain(wrong).doesNotContain("WRONGWRONG");
    }
  }

  @Test
  void theDraftCheckRefusesWhatCannotWork() {
    var bad = com.modcron.node.Configs.build(NotionIn.Config.class, Map.of("account", "a", "database", "not an id", "pollSeconds", 1, "filter", "text"));
    assertThat(new NotionIn().validate(bad, null)).extracting(com.modcron.node.Problem::field).containsExactlyInAnyOrder("pollSeconds", "database", "filter");
    var fine = com.modcron.node.Configs.build(NotionIn.Config.class, Map.of("account", "a", "database", FakeNotion.DB));
    assertThat(new NotionIn().validate(fine, null)).isEmpty();
  }

  @Test
  void pagesEditedWhileAPollPagesOnAreNotSkipped() {
    List<FakeNotion.Pg> pages = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      notion.tick(20_000); // a page of 100 spans more than the 2 minute window
      pages.add(add("r" + i));
    }
    int[] lists = {0};
    notion.afterQuery =
        s -> {
          if (!s.json().has("start_cursor") && ++lists[0] <= 2) { // after each of the first polls' first pages
            for (int k = 0; k < 15; k++) {
              notion.tick(1000);
              notion.change(pages.get(10 + k + lists[0] * 20), "Status", "moved " + lists[0]);
            }
          }
        };
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every page first")))) {
      for (int i = 0; i < 4; i++) {
        poll(h);
      }
      var last = new java.util.HashMap<String, String>();
      for (Message m : h.received("out")) {
        last.put(m.payload().path("id").asString(), m.payload().path("properties").path("Status").asString());
      }
      assertThat(last).hasSize(300);
      for (FakeNotion.Pg p : pages) {
        assertThat(last.get(p.id)).as(p.id).isEqualTo(p.properties.path("Status").path("select").path("name").asString());
      }
    }
  }
}
