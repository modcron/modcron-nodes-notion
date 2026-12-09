// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The saved place: its window, its size, its form on disk. */
class PlaceTest {
  static Instant t(String s) {
    return Instant.parse("2026-12-08T10:" + s + "Z");
  }

  static Map<String, Place.Seen> sent(String... idTimePrint) {
    Map<String, Place.Seen> m = new LinkedHashMap<>();
    for (int i = 0; i < idTimePrint.length; i += 3) {
      m.put(idTimePrint[i], new Place.Seen(t(idTimePrint[i + 1]), idTimePrint[i + 2]));
    }
    return m;
  }

  @Test
  void anEditIsSentOnceAndAgainWhenTheTimeOrThePropertiesChange() {
    Place p = Place.empty("db");
    assertThat(p.emits("a", t("01:00"), "f1")).isTrue();
    p = p.after(sent("a", "01:00", "f1"));
    assertThat(p.emits("a", t("01:00"), "f1")).isFalse();
    assertThat(p.emits("b", t("01:00"), "f1")).isTrue(); // another page at the same minute
    assertThat(p.emits("a", t("02:00"), "f1")).isTrue(); // the same page, edited in a later minute
    assertThat(p.emits("a", t("01:00"), "f2")).isTrue(); // edited again inside the same minute
    p = p.after(sent("a", "01:00", "f2"));
    assertThat(p.seen().get("a").fingerprint()).isEqualTo("f2");
    assertThat(p.emits("a", t("01:00"), "f2")).isFalse();
  }

  @Test
  void theWindowReachesBackTwoMinutesAndNeverMovesBack() {
    Place p = Place.empty("db").after(sent("a", "00:00", "x", "b", "10:00", "y"));
    assertThat(p.from()).isEqualTo(t("08:00"));
    assertThat(p.seen()).containsOnlyKeys("b"); // a is older than the window
    assertThat(p.emits("c", t("09:00"), "z")).isTrue(); // late, but inside the window
    assertThat(p.emits("c", t("07:59"), "z")).isFalse(); // before it: never
    Place q = p.after(sent("d", "09:00", "w")); // older than the newest: the window stays
    assertThat(q.from()).isEqualTo(t("08:00"));
    assertThat(q.seen()).containsOnlyKeys("b", "d");
  }

  @Test
  void aTimeEarlierThanTheOneKnownDoesNotReplaceIt() {
    Place p = Place.empty("db").after(sent("a", "05:00", "new"));
    p = p.after(sent("a", "04:00", "old"));
    assertThat(p.seen().get("a").fingerprint()).isEqualTo("new");
  }

  @Test
  void aBurstNeverMakesThePlaceBiggerThanAThousandPagesUnlessTheyShareOneTime() {
    Map<String, Place.Seen> burst = new LinkedHashMap<>();
    for (int i = 0; i < 1500; i++) {
      burst.put("p" + i, new Place.Seen(t("00:00").plusSeconds(i), "f"));
    }
    Place p = Place.empty("db").after(burst);
    assertThat(p.seen().size()).isLessThanOrEqualTo(Place.MOST_SEEN);
    assertThat(p.seen()).containsKey("p1499");
    Map<String, Place.Seen> same = new LinkedHashMap<>();
    for (int i = 0; i < 1500; i++) {
      same.put("q" + i, new Place.Seen(t("00:00"), "f"));
    }
    assertThat(Place.empty("db").after(same).seen()).hasSize(1500); // one time: all stay, none is lost
  }

  @Test
  void itIsSavedAndReadBackAndAnythingElseIsNotOneOfOurs() {
    Place p = Place.empty("db").after(sent("a", "01:00", "f1", "b", "01:30", "f2"));
    assertThat(Place.read(p.toJson())).isEqualTo(p);
    assertThat(Place.read(Place.empty("db").toJson())).isEqualTo(Place.empty("db"));
    assertThat(Place.read(FakeNotion.JSON.readTree("{\"after\":5}"))).isNull();
    assertThat(Place.read(FakeNotion.JSON.readTree("{\"scope\":\"x\",\"from\":null,\"seen\":[[\"a\",\"2026-12-08T10:00:00.000Z\"]]}"))).isNull();
    assertThat(Place.read(null)).isNull();
  }
}
