// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Where Notion In has read to: the saved place. Notion gives a page's last edit as a time, to the
 * minute, so many pages share one time, a page edited twice inside one minute shows the same time
 * twice, and an edit can become visible a little after the time it carries. So the place is a
 * window, not a single time: {@code from} is the start of the window (nothing older is ever sent),
 * and {@code seen} lists the pages already sent whose edit is inside the window, with the time of the
 * edit sent and a fingerprint of the page's properties then. A page is sent when its edit is in the
 * window and is not in {@code seen} with that very time and fingerprint. The window reaches {@link
 * #SLACK} back from the newest edit sent, and never holds more than {@link #MOST_SEEN} pages, so the
 * place stays small however big a burst was.
 *
 * <p>Saved as {@code {"scope": "...", "from": "2026-12-08T10:00:00.000Z" or null, "seen": [[id, time,
 * fingerprint], ...]}}. The scope says which database it belongs to: a place of another is not used.
 */
record Place(String scope, Instant from, Map<String, Seen> seen) {
  /** How far before the newest edit sent an edit may still turn up late (a minute's rounding and a little more). */
  static final Duration SLACK = Duration.ofMinutes(2);

  /** The most pages the place remembers. */
  static final int MOST_SEEN = 1000;

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  /** An edit sent: its time and the fingerprint of the page's properties then. */
  record Seen(Instant time, String fingerprint) {}

  Place {
    seen = Map.copyOf(seen);
  }

  /** A place at the start of time: every edit is in the window. */
  static Place empty(String scope) {
    return new Place(scope, null, Map.of());
  }

  /** A time as Notion writes it, to the millisecond. */
  static String format(Instant t) {
    return TIME.format(t);
  }

  /** A time Notion wrote, or null if it is not one. */
  static Instant parse(JsonNode t) {
    if (t == null || !t.isString()) {
      return null;
    }
    try {
      return Instant.parse(t.asString());
    } catch (RuntimeException notATime) {
      return null;
    }
  }

  /** Whether a page's edit is to be sent: in the window, and not sent already as it is now. */
  boolean emits(String id, Instant edited, String fingerprint) {
    if (from != null && edited.isBefore(from)) {
      return false;
    }
    Seen s = seen.get(id);
    return s == null || !edited.equals(s.time()) || !fingerprint.equals(s.fingerprint());
  }

  /** The place after these edits (page id to its time and fingerprint) were sent. */
  Place after(Map<String, Seen> sent) {
    if (sent.isEmpty()) {
      return this;
    }
    Map<String, Seen> all = new HashMap<>(seen);
    for (Map.Entry<String, Seen> e : sent.entrySet()) {
      all.merge(e.getKey(), e.getValue(), (a, b) -> b.time().isBefore(a.time()) ? a : b);
    }
    Instant newest = all.values().stream().map(Seen::time).max(Instant::compareTo).orElseThrow();
    Instant start = newest.minus(SLACK);
    if (from != null && from.isAfter(start)) {
      start = from; // the window never moves back
    }
    final Instant windowStart = start;
    all.values().removeIf(s -> s.time().isBefore(windowStart));
    if (all.size() > MOST_SEEN) {
      List<Instant> times = new ArrayList<>(all.values().stream().map(Seen::time).toList());
      times.sort(Instant::compareTo);
      Instant oldestKept = times.get(times.size() - MOST_SEEN);
      Instant cut = oldestKept.plusMillis(1); // what is left out may share the oldest kept time
      if (!cut.isAfter(newest)) { // never past the newest edit: a mass of edits in one minute stays whole
        start = cut.isAfter(start) ? cut : start;
        final Instant narrowed = start;
        all.values().removeIf(s -> s.time().isBefore(narrowed));
      }
    }
    return new Place(scope, start, all);
  }

  JsonNode toJson() {
    ObjectNode o = JsonNodeFactory.instance.objectNode();
    o.put("scope", scope);
    if (from == null) {
      o.putNull("from");
    } else {
      o.put("from", format(from));
    }
    ArrayNode a = o.putArray("seen");
    seen.entrySet().stream()
        .sorted(Map.Entry.<String, Seen>comparingByValue((x, y) -> x.time().compareTo(y.time())).thenComparing(Map.Entry.comparingByKey()))
        .forEach(e -> a.addArray().add(e.getKey()).add(format(e.getValue().time())).add(e.getValue().fingerprint()));
    return o;
  }

  /** The place saved as JSON, or null if it is not one of this version's. */
  static Place read(JsonNode j) {
    if (j == null || !j.isObject() || !j.path("scope").isString() || !j.path("seen").isArray()) {
      return null;
    }
    Map<String, Seen> seen = new HashMap<>();
    for (JsonNode e : j.path("seen")) {
      Instant t = parse(e.path(1));
      if (!e.path(0).isString() || t == null || !e.path(2).isString()) {
        return null;
      }
      seen.put(e.path(0).asString(), new Seen(t, e.path(2).asString()));
    }
    Instant from = parse(j.path("from"));
    if (!j.path("from").isNull() && from == null) {
      return null;
    }
    return new Place(j.path("scope").asString(), from, seen);
  }
}
