// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeError;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Properties as simple values and as Notion has them. */
class PropsTest {
  static JsonNode json(String s) {
    return FakeNotion.JSON.readTree(s);
  }

  static final Map<String, String> TYPES =
      Map.ofEntries(
          Map.entry("Name", "title"), Map.entry("Notes", "rich_text"), Map.entry("Hours", "number"), Map.entry("Done", "checkbox"),
          Map.entry("Status", "status"), Map.entry("Kind", "select"), Map.entry("Tags", "multi_select"), Map.entry("Due", "date"),
          Map.entry("Link", "url"), Map.entry("Mail", "email"), Map.entry("Tel", "phone_number"), Map.entry("Parent", "relation"),
          Map.entry("Owner", "people"), Map.entry("Files", "files"), Map.entry("Total", "formula"));

  static ObjectNode make(String simple) throws NodeError {
    return Props.toNotion(json(simple), TYPES, "the test database");
  }

  @Test
  void everyKindOfPropertyIsMadeInToNotionsForm() throws Exception {
    String id = "0123abcd-4567-89ab-cdef-0123456789ab";
    ObjectNode n =
        make(
            "{\"Name\":\"Buy milk\",\"Notes\":\"two\",\"Hours\":\"2.5\",\"Done\":\"true\",\"Status\":\"Open\",\"Kind\":\"A\","
                + "\"Tags\":[\"x\",\"y\"],\"Due\":\"2026-12-31\",\"Link\":\"https://example.com\",\"Mail\":\"a@b.c\",\"Tel\":\"123\","
                + "\"Parent\":[\"" + id + "\"],\"Owner\":[\"" + id + "\"],\"Files\":[\"https://example.com/a/report.pdf?x=1\"]}");
    assertThat(n.path("Name").path("title").get(0).path("text").path("content").asString()).isEqualTo("Buy milk");
    assertThat(n.path("Notes").path("rich_text").get(0).path("text").path("content").asString()).isEqualTo("two");
    assertThat(n.path("Hours").path("number").decimalValue()).isEqualByComparingTo("2.5");
    assertThat(n.path("Done").path("checkbox").asBoolean()).isTrue();
    assertThat(n.path("Status").path("status").path("name").asString()).isEqualTo("Open");
    assertThat(n.path("Kind").path("select").path("name").asString()).isEqualTo("A");
    assertThat(n.path("Tags").path("multi_select").get(1).path("name").asString()).isEqualTo("y");
    assertThat(n.path("Due").path("date").path("start").asString()).isEqualTo("2026-12-31");
    assertThat(n.path("Link").path("url").asString()).isEqualTo("https://example.com");
    assertThat(n.path("Mail").path("email").asString()).isEqualTo("a@b.c");
    assertThat(n.path("Tel").path("phone_number").asString()).isEqualTo("123");
    assertThat(n.path("Parent").path("relation").get(0).path("id").asString()).isEqualTo(id);
    assertThat(n.path("Owner").path("people").get(0).path("object").asString()).isEqualTo("user");
    assertThat(n.path("Files").path("files").get(0).path("name").asString()).isEqualTo("report.pdf");
    assertThat(n.path("Files").path("files").get(0).path("external").path("url").asString()).isEqualTo("https://example.com/a/report.pdf?x=1");
  }

  @Test
  void anEmptyValueClearsAndANativeValueGoesAsItIs() throws Exception {
    ObjectNode n = make("{\"Hours\":null,\"Kind\":\"\",\"Due\":null,\"Link\":\"\",\"Tags\":[],\"Notes\":\"\",\"Parent\":[],\"Done\":null}");
    assertThat(n.path("Hours").path("number").isNull()).isTrue();
    assertThat(n.path("Kind").path("select").isNull()).isTrue();
    assertThat(n.path("Due").path("date").isNull()).isTrue();
    assertThat(n.path("Link").path("url").isNull()).isTrue();
    assertThat(n.path("Tags").path("multi_select")).isEmpty();
    assertThat(n.path("Notes").path("rich_text")).isEmpty();
    assertThat(n.path("Parent").path("relation")).isEmpty();
    assertThat(n.path("Done").path("checkbox").asBoolean(true)).isFalse();
    ObjectNode own = Props.toNotion(json("{\"Anything\":{\"select\":{\"name\":\"Open\"}}}"), null, "x");
    assertThat(own.path("Anything").path("select").path("name").asString()).isEqualTo("Open");
    assertThat(Props.allNative(json("{\"A\":{\"select\":null},\"B\":{\"url\":\"x\"}}"))).isTrue();
    assertThat(Props.allNative(json("{\"A\":{\"select\":null},\"B\":\"x\"}"))).isFalse();
    assertThat(make("{\"Due\":{\"start\":\"2026-12-01\",\"end\":\"2026-12-05\"}}").path("Due").path("date").path("end").asString()).isEqualTo("2026-12-05");
  }

  @Test
  void aLongTextIsCutIntoPiecesNotionTakes() throws Exception {
    ObjectNode n = make("{\"Notes\":\"" + "x".repeat(4500) + "\"}");
    assertThat(n.path("Notes").path("rich_text")).hasSize(3);
    assertThat(n.path("Notes").path("rich_text").get(0).path("text").path("content").asString()).hasSize(2000);
    assertThat(Props.plain(n.path("Notes").path("rich_text"))).hasSize(4500);
  }

  @Test
  void whatCannotBeWrittenIsSaidInWords() {
    assertThatThrownBy(() -> make("{\"Colour\":\"red\"}")).hasMessageStartingWith("There is no property named 'Colour' in the test database (its properties: ").hasMessageContaining("'Name'");
    assertThatThrownBy(() -> make("{\"Total\":3}")).hasMessageContaining("'Total' is of the type formula");
    assertThatThrownBy(() -> make("{\"Hours\":\"many\"}")).hasMessage("The value for the number property 'Hours' must be a number, not text");
    assertThatThrownBy(() -> make("{\"Done\":\"maybe\"}")).hasMessageContaining("true or false");
    assertThatThrownBy(() -> make("{\"Tags\":[1]}")).hasMessageContaining("a list of option names");
    assertThatThrownBy(() -> make("{\"Due\":5}")).hasMessageContaining("a date as text");
    assertThatThrownBy(() -> make("{\"Parent\":[\"nonsense\"]}")).hasMessageContaining("is not a page id");
    assertThatThrownBy(() -> make("{\"Status\":null}")).hasMessageContaining("cannot be cleared");
    assertThatThrownBy(() -> make("{\"Name\":{\"a\":1}}")).hasMessageContaining("must be text, not an object");
  }

  @Test
  void aPageIsGivenAsSimpleValuesOrAsNotionHasIt() {
    JsonNode page =
        json(
            "{\"object\":\"page\",\"id\":\"p1\",\"url\":\"u\",\"created_time\":\"c\",\"last_edited_time\":\"e\",\"archived\":false,"
                + "\"parent\":{\"type\":\"database_id\",\"database_id\":\"d\"},\"properties\":{"
                + "\"Name\":{\"type\":\"title\",\"title\":[{\"plain_text\":\"Buy \"},{\"plain_text\":\"milk\"}]},"
                + "\"Hours\":{\"type\":\"number\",\"number\":3},\"Kind\":{\"type\":\"select\",\"select\":null},"
                + "\"Status\":{\"type\":\"status\",\"status\":{\"name\":\"Open\"}},"
                + "\"Tags\":{\"type\":\"multi_select\",\"multi_select\":[{\"name\":\"a\"},{\"name\":\"b\"}]},"
                + "\"Due\":{\"type\":\"date\",\"date\":{\"start\":\"2026-12-31\",\"end\":null,\"time_zone\":null}},"
                + "\"Span\":{\"type\":\"date\",\"date\":{\"start\":\"2026-12-31\",\"end\":\"2027-01-02\",\"time_zone\":null}},"
                + "\"Parent\":{\"type\":\"relation\",\"relation\":[{\"id\":\"r1\"}]},"
                + "\"Total\":{\"type\":\"formula\",\"formula\":{\"type\":\"number\",\"number\":9}},"
                + "\"Sum\":{\"type\":\"rollup\",\"rollup\":{\"type\":\"array\",\"array\":[{\"type\":\"number\",\"number\":1}]}},"
                + "\"ID\":{\"type\":\"unique_id\",\"unique_id\":{\"prefix\":\"T\",\"number\":7}},"
                + "\"Files\":{\"type\":\"files\",\"files\":[{\"name\":\"f\",\"type\":\"external\",\"external\":{\"url\":\"https://x/f\"}}]},"
                + "\"By\":{\"type\":\"created_by\",\"created_by\":{\"id\":\"u1\"}},\"Fresh\":{\"type\":\"button\",\"button\":{}}}}");
    ObjectNode simple = Props.page(page, true);
    assertThat(simple.path("title").asString()).isEqualTo("Buy milk");
    JsonNode p = simple.path("properties");
    assertThat(p.path("Name").asString()).isEqualTo("Buy milk");
    assertThat(p.path("Hours").asInt()).isEqualTo(3);
    assertThat(p.path("Kind").isNull()).isTrue();
    assertThat(p.path("Status").asString()).isEqualTo("Open");
    assertThat(p.path("Tags").toString()).isEqualTo("[\"a\",\"b\"]");
    assertThat(p.path("Due").asString()).isEqualTo("2026-12-31");
    assertThat(p.path("Span").path("end").asString()).isEqualTo("2027-01-02");
    assertThat(p.path("Parent").toString()).isEqualTo("[\"r1\"]");
    assertThat(p.path("Total").asInt()).isEqualTo(9);
    assertThat(p.path("Sum").toString()).isEqualTo("[1]");
    assertThat(p.path("ID").asString()).isEqualTo("T-7");
    assertThat(p.path("Files").get(0).path("url").asString()).isEqualTo("https://x/f");
    assertThat(p.path("By").asString()).isEqualTo("u1");
    assertThat(p.path("Fresh").path("type").asString()).isEqualTo("button");
    ObjectNode raw = Props.page(page, false);
    assertThat(raw.path("properties").path("Hours").path("number").asInt()).isEqualTo(3);
    assertThat(raw.path("id").asString()).isEqualTo("p1");
  }

  @Test
  void theFingerprintSeesAnEditButNotAFormulaOrTheOrderOfKeys() {
    JsonNode a = json("{\"A\":{\"type\":\"number\",\"number\":1,\"id\":\"x\"},\"F\":{\"type\":\"formula\",\"formula\":{\"type\":\"number\",\"number\":5}}}");
    JsonNode same = json("{\"F\":{\"type\":\"formula\",\"formula\":{\"type\":\"number\",\"number\":6}},\"A\":{\"id\":\"x\",\"number\":1,\"type\":\"number\"}}");
    JsonNode edited = json("{\"A\":{\"type\":\"number\",\"number\":2,\"id\":\"x\"}}");
    assertThat(Props.fingerprint(a)).isEqualTo(Props.fingerprint(same)).isNotEqualTo(Props.fingerprint(edited));
    assertThat(Props.fingerprint(a)).hasSize(12);
  }

  @Test
  void textsAndBlocks() {
    assertThat(Props.text("")).isEmpty();
    assertThat(Props.paragraph("hi").path("paragraph").path("rich_text").get(0).path("text").path("content").asString()).isEqualTo("hi");
    assertThat(Props.types(json("{\"A\":{\"type\":\"title\"},\"B\":{\"type\":\"number\"}}"))).containsEntry("B", "number");
    assertThat(List.copyOf(Props.WRITABLE)).doesNotContain("formula");
  }
}
