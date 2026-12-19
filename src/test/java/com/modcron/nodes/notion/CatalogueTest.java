// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import com.modcron.node.Configs;
import com.modcron.node.DraftView;
import com.modcron.node.Problem;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of this plugin's types, and their draft checks. */
class CatalogueTest {

  /** A bare "message": not "Modcron message", and not part of a name. */
  static final Pattern BARE_MESSAGE =
      Pattern.compile("(?i)(?<!modcron )(?<![-._])\\bmessages?\\b(?![-._:]|Id)");

  static List<NodeTypeInfo> load() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(NotionIn.class, Notion.class, NotionAccount.class)
            .build();
    engine.start();
    try {
      return engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void everyTypeIsDescribedAndEveryFieldHasHelp() {
    List<NodeTypeInfo> types = load();
    assertThat(types).extracting(NodeTypeInfo::id).containsExactlyInAnyOrder("notion-in", "notion");
    for (NodeTypeInfo t : types) {
      assertThat(t.category()).as(t.id()).isEqualTo("notion");
      assertThat(t.icon()).as(t.id()).isEqualTo("brand-notion");
      assertThat(t.description()).as(t.id()).contains("Not yet tried against the real Notion");
      var account = t.fields().stream().filter(f -> f.name().equals("account")).findFirst().orElseThrow();
      assertThat(account.kind()).isEqualTo("service");
      assertThat(account.serviceType()).isEqualTo("notion-account");
      assertThat(account.required()).isTrue();
      for (var f : t.fields()) {
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        if (f.templates()) {
          assertThat(f.help()).as(t.id() + "." + f.name() + " says {{path}}").contains("{{path}}");
        }
      }
    }
  }

  @Test
  void notionInTakesOutsideInputAndIsATrigger() {
    NodeTypeInfo in = load().stream().filter(t -> t.id().equals("notion-in")).findFirst().get();
    assertThat(in.kind()).isEqualTo("trigger");
    assertThat(in.triggerable()).isTrue();
    var send = in.fields().stream().filter(f -> f.name().equals("send")).findFirst().get();
    assertThat(send.options()).containsExactly("new and edited", "new", "edited");
  }

  @Test
  void theServiceHoldsTheTokenAsASecret() {
    Engine engine = Engine.builder().classPathNodeTypes(false).nodeTypes(NotionAccount.class).build();
    engine.start();
    try {
      var s = engine.monitor().serviceTypes().stream().filter(x -> x.id().equals("notion-account")).findFirst().orElseThrow();
      assertThat(s.fields()).extracting("name").containsExactly("token", "apiServer", "apiVersion");
      assertThat(s.fields().get(0).kind()).isEqualTo("secret");
      assertThat(s.fields().get(0).required()).isTrue();
      assertThat(s.fields().get(1).defaultValue().asString()).isEqualTo(NotionAccount.NOTION);
      assertThat(s.fields().get(2).defaultValue().asString()).isEqualTo(NotionAccount.VERSION);
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
    assertThat(new NotionAccount(FakeNotion.TOKEN, null, null).toString())
        .doesNotContain(FakeNotion.TOKEN)
        .contains("https://api.notion.com");
  }

  @Test
  void textsSayWhichMessageTheyMean() {
    for (NodeTypeInfo t : load()) {
      check(t.id(), t.description());
      for (var f : t.fields()) {
        check(t.id() + "." + f.name(), f.label() + " / " + f.help());
        if (f.fields() != null) {
          for (var g : f.fields()) {
            check(t.id() + "." + f.name() + "." + g.name(), g.label() + " / " + g.help());
          }
        }
      }
    }
  }

  private static void check(String where, String text) {
    var m = BARE_MESSAGE.matcher(text);
    if (m.find()) {
      int at = m.start();
      throw new AssertionError(
          where + ": a bare 'message' (say Modcron message) in ..."
              + text.substring(Math.max(0, at - 40), Math.min(text.length(), at + 30)) + "...");
    }
  }

  // ---------------------------------------------------------------- draft checks

  static List<Problem> problems(Map<String, ?> config) {
    return new Notion().validate(Configs.build(Notion.Config.class, config), null);
  }

  @Test
  void theDraftCheckRefusesWhatCannotWork() {
    assertThat(problems(Map.of("account", "a", "database", FakeNotion.DB))).isEmpty();
    assertThat(problems(Map.of("account", "a", "maxResults", 0))).extracting(Problem::field).contains("maxResults");
    assertThat(problems(Map.of("account", "a", "maxResults", 10001))).extracting(Problem::field).contains("maxResults");
    assertThat(problems(Map.of("account", "a", "page", "{{bad", "resultPath", "flow.x"))).extracting(Problem::field).contains("page", "resultPath");
    assertThat(problems(Map.of("account", "a", "data", "not a path!", "content", "also not!", "filterFrom", "no no"))).extracting(Problem::field).contains("data", "content", "filterFrom");
    assertThat(problems(Map.of("account", "a", "sort", List.of(Map.of("by", "a property", "property", ""))))).extracting(Problem::field).contains("sort");
    assertThat(problems(Map.of("account", "a", "sort", List.of(Map.of("by", "created time"))))).isEmpty();
    assertThat(problems(Map.of("account", "a", "filter", "text"))).extracting(Problem::field).contains("filter");
    assertThat(problems(Map.of("account", "a", "largestInput", 0))).extracting(Problem::field).contains("largestInput");
    assertThat(problems(Map.of("account", "a", "largestInput", 65))).extracting(Problem::field).contains("largestInput");
    assertThat(problems(Map.of("account", "a", "operation", "delete everything"))).extracting(Problem::field).contains("operation");
  }

  @Test
  void aLargestInputBiggerThanTheServerCanHoldIsWarnedAbout() {
    var c = Configs.build(Notion.Config.class, Map.of("account", "a", "operation", "append blocks", "largestInput", 16));
    DraftView small = new DraftView() {
      @Override public long workingMemory() { return 16L << 20; }
      @Override public boolean variableExists(String name) { return true; }
      @Override public boolean outputWired(String output) { return true; }
      @Override public boolean secretExists(String name) { return true; }
      @Override public boolean reachableDownstream(String t) { return true; }
      @Override public boolean reachableUpstream(String t) { return true; }
    };
    assertThat(new Notion().validate(c, small)).anyMatch(p -> p.field().equals("largestInput") && p.message().contains("16 MB of working memory") );
    assertThat(new Notion().validate(Configs.build(Notion.Config.class, Map.of("account", "a", "operation", "append blocks")), small)).isEmpty();
  }

  @Test
  void theLicenceAndNoticeTravelInTheJar() throws Exception {
    for (String f : List.of("META-INF/LICENSE", "META-INF/NOTICE")) {
      java.nio.file.Path file = java.nio.file.Path.of("target", "classes", f); // what the jar is made from
      assertThat(file).as(f).exists();
      assertThat(java.nio.file.Files.readString(file)).as(f).contains(f.endsWith("LICENSE") ? "Apache License" : "Modcron plugin kit");
    }
  }

  @Test
  void sizesAreSaidInMbAndKbNeverMibOrKib() {
    for (NodeTypeInfo t : load()) {
      org.assertj.core.api.Assertions.assertThat(String.valueOf(t.description()))
          .as(t.id())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(t.id(), t.fields());
    }
  }

  private static void unitsOf(String where, java.util.List<com.modcron.engine.FieldInfo> fields) {
    if (fields == null) {
      return;
    }
    for (var f : fields) {
      org.assertj.core.api.Assertions.assertThat(f.label() + " / " + f.help())
          .as(where + "." + f.name())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(where + "." + f.name(), f.fields());
    }
  }
}
