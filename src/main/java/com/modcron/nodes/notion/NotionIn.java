// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.kit.Page;
import com.modcron.kit.PollingTrigger;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Notion In: the pages of a database that are new or edited, one Modcron message per page, found by
 * asking Notion for the pages whose last edit is not older than the saved place (see {@link Place}).
 * The saved place moves on only after the messages of a page were sent, so a restart or an upgrade
 * loses and repeats nothing.
 */
@NodeType(
    id = "notion-in",
    name = "Notion In",
    category = "notion",
    icon = "brand-notion",
    takesOutsideInput = true,
    description =
        "Sends a Modcron message for each page of a Notion database that is new or has been edited, "
            + "found by polling: Notion's API has no way to tell a server that cannot be reached from "
            + "outside. It asks for the pages whose last edit is newer than where it read to. Each "
            + "Modcron message is {id, url, title, change (created or updated), created_time, "
            + "last_edited_time, database, properties}. A page edited several times between two polls is "
            + "sent once, as it is then. Notion gives a page's last edit to the minute, so the node also "
            + "compares the page's properties and sends a page edited twice inside one minute again; an "
            + "edit of the page's content (its blocks) that changes no property is seen only when it "
            + "moves the minute. A change is sent once and none is skipped, also across a restart or an "
            + "upgrade: the saved place moves on only after the Modcron messages were sent. On its first "
            + "start it sends nothing that is already there (or, if asked, every page first). Notion "
            + "allows about 3 requests a second to an integration: the node keeps to it. A trigger has no "
            + "error output, so it says what is wrong in the node's alarm. While Notion cannot be reached "
            + "or answers \"not now\", it keeps trying: at most a minute after the last try, or at most 15 "
            + "minutes for \"not now\". When Notion refuses what the node asks for (403, 404, a database "
            + "that is not shared with the integration, say) or a setting cannot be used, it keeps trying "
            + "at most every 5 minutes until that is put right. A longer interval of the node wins over "
            + "these times. Only a refused token (401) can make it end its polling. While the same token is refused it "
            + "tries less often, and after at least 5 refused sign-ins over a time that grows with the "
            + "node's interval (about 22 minutes at 60 seconds) it ends its polling, with its alarm raised, because "
            + "trying again can do harm. With an interval of 150 seconds or more it does not end its polling at all: it "
            + "tries at each interval. The node still shows as Enabled when it has ended its polling. Put the "
            + "token right: the node sees the change at its next look and goes on by itself, with no "
            + "reset. A reset of the node, a deploy that changes it, an enable, a server restart or an "
            + "update of the plugin starts it again too: while the token is still refused, it counts "
            + "from the start. Triggered by hand, it looks at once."
            + Help.NOT_TRIED)
public class NotionIn extends PollingTrigger<NotionIn.Config> {

  static final String NEW_AND_EDITED = "new and edited";
  static final String NEW = "new";
  static final String EDITED = "edited";

  static final String FROM_NOW = "from now on";
  static final String FROM_START = "every page first";

  static final int DEFAULT_SECONDS = 60;

  public record Config(
      @Field(
              label = "Integration",
              kind = FieldKind.SERVICE,
              serviceType = "notion-account",
              required = true,
              help = Help.ACCOUNT)
          String account,
      @Field(label = "Database", required = true, help = Help.DATABASE) String database,
      @Field(
              label = "Send",
              kind = FieldKind.SELECT,
              options = {NEW_AND_EDITED, NEW, EDITED},
              defaultValue = "\"" + NEW_AND_EDITED + "\"",
              help =
                  "Which pages: new ones (made since the node last read), edited ones (that existed before),"
                      + " or both. The Modcron message says which in change. A page made and edited between two"
                      + " polls is new.")
          String send,
      @Field(
              label = "Start",
              kind = FieldKind.SELECT,
              options = {FROM_NOW, FROM_START},
              defaultValue = "\"" + FROM_NOW + "\"",
              help =
                  "On the first start only (and when the database is changed): from now on sends nothing"
                      + " that is already in the database; every page first sends each page there is (as new),"
                      + " oldest edit first, then goes on from there.")
          String start,
      @Field(label = "Filter", kind = FieldKind.JSON, help = Help.FILTER
              + " A page that stops matching is not sent.")
          JsonNode filter,
      @Field(
              label = "Properties as",
              kind = FieldKind.SELECT,
              options = {Notion.SIMPLE, Notion.AS_NOTION},
              defaultValue = "\"" + Notion.SIMPLE + "\"",
              help = Help.VALUES)
          String values,
      @Field(
              label = "Check every (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help =
                  "How often to ask Notion, 5 to 86,400 seconds. Each look costs at least one request, of"
                      + " the 3 a second Notion allows an integration. Notion gives a page's last edit only to"
                      + " the minute, so the node re-reads the last 2 minutes each time and compares the pages'"
                      + " properties: a page edited twice inside one minute is sent twice.")
          Integer pollSeconds) {}

  private volatile NotionApi api;
  private volatile boolean checked;

  /** The pages asked for at a time: fewer if the answers are over the answer cap. */
  private final int[] pageSize = {NotionApi.PAGE};

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Integer s = c.pollSeconds();
    if (s != null && (s < 5 || s > 86_400)) {
      problems.add(Problem.error("pollSeconds", "From 5 to 86,400 seconds."));
    }
    Support.checkFilter(c.filter(), problems);
    if (!Support.blank(c.database()) && !Support.mayBeId(c.database())) {
      problems.add(Problem.error("database", "Not a database id or the address of a Notion database."));
    }
    return problems;
  }

  @Override
  protected Duration interval(Config c) {
    return Duration.ofSeconds(c.pollSeconds() == null ? DEFAULT_SECONDS : c.pollSeconds());
  }

  @Override
  protected String serviceName(Config c) {
    return NotionApi.SERVICE;
  }

  @Override
  protected void stopping(TriggerHost<Config> host) {
    NotionApi a = api;
    if (a != null) {
      a.close();
    }
  }

  @Override
  protected String describe(JsonNode place) {
    Place p = Place.read(place);
    return p == null
        ? "the first run"
        : p.from() == null ? "the start of the database" : "edits from " + Place.format(p.from());
  }

  /** The query that asks Notion for the edits in the window, with the user's own filter. */
  static ObjectNode query(Place bound, JsonNode user, boolean newestFirst) {
    ObjectNode body = Support.F.objectNode();
    ObjectNode mine = null;
    if (bound.from() != null) {
      mine = Support.F.objectNode();
      mine.put("timestamp", "last_edited_time");
      mine.putObject("last_edited_time").put("on_or_after", Place.format(bound.from()));
    }
    boolean hasUser = user != null && user.isObject() && !user.isEmpty();
    if (mine != null && hasUser) {
      ObjectNode both = Support.F.objectNode();
      ArrayNode and = both.putArray("and");
      if (user.path("and").isArray() && user.size() == 1) {
        and.add(mine);
        user.path("and").forEach(and::add); // Notion nests compound filters two deep at most
      } else {
        and.add(mine);
        and.add(user);
      }
      body.set("filter", both);
    } else if (mine != null) {
      body.set("filter", mine);
    } else if (hasUser) {
      body.set("filter", user);
    }
    body.putArray("sorts")
        .addObject()
        .put("timestamp", "last_edited_time")
        .put("direction", newestFirst ? "descending" : "ascending");
    return body;
  }

  // what the next poll signs in with: current() makes a new client when these settings differ
  @Override
  protected Record signsInWith(TriggerHost<Config> host) throws Exception {
    return NotionApi.settings(host, host.config().account());
  }

  @Override
  protected String credentialName(Config c) {
    return "integration token";
  }

  @Override
  protected Trouble trouble(Throwable e) {
    return e instanceof Unusable ? Trouble.OPERATOR_MUST_CHANGE : super.trouble(e);
  }

  @Override
  protected Page poll(Poll<Config> poll) throws Exception {
    TriggerHost<Config> host = poll.host();
    Config c = poll.config();
    // made here and not at start: an account that cannot be used must not fail the start
    NotionApi a = NotionApi.current(api, host, c.account(), waits());
    if (a != api) {
      api = a; // the service's token or server changed: asked again who the token is
      checked = false;
    }
    if (!checked) {
      JsonNode me = a.whoami();
      host.log().info("Reading Notion as the integration " + me.path("name").asString(me.path("id").asString("(unnamed)")));
      checked = true;
    }
    String database = Ids.of(c.database(), "database");
    Place place = poll.firstRun() ? null : Place.read(poll.place());
    if (place != null && !place.scope().equals(database)) {
      host.log().info("The database changed: reading from the start again, as on a first run");
      place = null;
    } else if (place == null && !poll.firstRun()) {
      host.log().warn("The saved place is not one this version understands: reading from the start again");
    }
    if (place == null) {
      if (!FROM_START.equals(c.start())) {
        return catchUp(poll, a, database, c);
      }
      place = Place.empty(database);
    }
    return read(poll, a, database, place);
  }

  /** From now on: finds the newest edit there is, sends nothing, and saves the place at it. */
  private Page catchUp(Poll<Config> poll, NotionApi a, String database, Config c) throws NodeError {
    ObjectNode q = query(Place.empty(database), c.filter(), true);
    Map<String, Place.Seen> newest = new LinkedHashMap<>();
    String cursor = null;
    Instant top = null;
    for (int pages = 0; pages < 20; pages++) { // until the window below the newest edit is covered
      poll.checkNotStopped();
      JsonNode body = a.queryPage(database, q, cursor, new int[] {NotionApi.PAGE}, false);
      Instant last = null;
      for (JsonNode r : body.path("results")) {
        Instant t = Place.parse(r.path("last_edited_time"));
        if (t != null) {
          newest.put(r.path("id").asString(), new Place.Seen(t, Props.fingerprint(r.path("properties"))));
          top = top == null || t.isAfter(top) ? t : top;
          last = t;
        }
      }
      cursor = body.path("has_more").asBoolean() ? body.path("next_cursor").asString(null) : null;
      if (cursor == null || last == null || top == null || last.isBefore(top.minus(Place.SLACK))) {
        break;
      }
    }
    return Page.last(List.of(), Place.empty(database).after(newest).toJson());
  }

  private Page read(Poll<Config> poll, NotionApi a, String database, Place place) throws Exception {
    TriggerHost<Config> host = poll.host();
    Config c = poll.config();
    // Every poll asks from the saved place and holds no cursor of Notion's between polls (a cursor
    // can go stale, and pages edited meanwhile move in the sort). Within a poll, pages are followed by
    // asking again from the time the last page ended at, not by a cursor, unless a whole page
    // shares one time (which, with Notion's minutes, a busy minute does).
    Instant lower = place.from();
    String cursor = null;
    List<JsonNode> news = new ArrayList<>();
    List<Instant> times = new ArrayList<>();
    List<String> prints = new ArrayList<>();
    int noTime = 0;
    boolean more = false;
    while (true) {
      poll.checkNotStopped();
      Place bound = new Place(place.scope(), lower, place.seen());
      ObjectNode q = query(bound, c.filter(), false);
      JsonNode body = a.queryPage(database, q, cursor, pageSize, false);
      Instant last = null;
      for (JsonNode rec : body.path("results")) {
        Instant t = Place.parse(rec.path("last_edited_time"));
        if (t == null) {
          noTime++;
          continue;
        }
        last = t;
        String print = Props.fingerprint(rec.path("properties"));
        if (place.emits(rec.path("id").asString(), t, print)) {
          news.add(rec);
          times.add(t);
          prints.add(print);
        }
      }
      String next = body.path("has_more").asBoolean() ? body.path("next_cursor").asString(null) : null;
      if (next == null) {
        break;
      }
      if (!news.isEmpty()) {
        more = true; // the next poll goes on from the place this page leaves, at once
        break;
      }
      if (last != null && (lower == null || last.isAfter(lower))) {
        lower = last; // a page of what was sent already: ask again from where it ended
        cursor = null;
      } else {
        cursor = next; // the whole page shares one time: only a cursor can go on
      }
    }
    if (noTime > 0) {
      host.log().warn(Support.count(noTime, "page") + " had no last edit time and were left out");
    }
    boolean simple = !Notion.AS_NOTION.equals(c.values());
    List<Page.Item> items = new ArrayList<>();
    Map<String, Place.Seen> sent = new LinkedHashMap<>();
    for (int i = 0; i < news.size(); i++) {
      JsonNode rec = news.get(i);
      String id = rec.path("id").asString();
      Instant t = times.get(i);
      sent.put(id, new Place.Seen(t, prints.get(i)));
      boolean created = !place.seen().containsKey(id) && isNew(rec, place);
      if (wanted(c.send(), created)) {
        ObjectNode p = Support.F.objectNode();
        p.put("id", id);
        p.set("url", rec.path("url"));
        p.put("title", Props.title(rec));
        p.put("change", created ? "created" : "updated");
        p.set("created_time", rec.path("created_time"));
        p.put("last_edited_time", Place.format(t));
        p.put("database", database);
        p.set("properties", simple ? Props.simple(rec.path("properties")) : rec.path("properties"));
        items.add(Page.Item.of(id + "@" + Place.format(t) + "@" + prints.get(i), p));
      }
    }
    JsonNode saved = sent.isEmpty() ? null : place.after(sent).toJson();
    return more ? Page.more(items, saved) : Page.last(items, saved);
  }

  /** A page not sent before is new if it was made inside the window (or the window is all of time). */
  private static boolean isNew(JsonNode rec, Place place) {
    if (place.from() == null) {
      return true;
    }
    Instant made = Place.parse(rec.path("created_time"));
    return made != null && !made.isBefore(place.from());
  }

  private static boolean wanted(String send, boolean created) {
    if (NEW.equals(send)) {
      return created;
    }
    if (EDITED.equals(send)) {
      return !created;
    }
    return true;
  }
}
