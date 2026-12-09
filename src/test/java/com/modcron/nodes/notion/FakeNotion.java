// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stand-in for the Notion web API: a local server that answers as Notion documents it, with the
 * same shapes. It keeps databases with typed properties and pages, and answers:
 *
 * <ul>
 *   <li>{@code GET /v1/users/me}, {@code GET /v1/databases/{id}}, {@code GET /v1/pages/{id}};
 *   <li>{@code POST /v1/databases/{id}/query}: {@code filter} (timestamps, and title, text, select,
 *       status, number and checkbox properties, with and / or nested two deep at most), {@code sorts},
 *       {@code start_cursor}, {@code page_size} (at most 100); the answer is {@code {results,
 *       next_cursor, has_more}}; archived pages are not in it;
 *   <li>{@code POST /v1/search}: by title, with the object filter and the last edited sort;
 *   <li>{@code POST /v1/pages} (with up to 100 children), {@code PATCH /v1/pages/{id}} (properties,
 *       archived), {@code PATCH /v1/blocks/{id}/children} (up to 100 blocks);
 *   <li>Notion's errors: 401 unauthorized, 404 object_not_found, 400 validation_error, 429
 *       rate_limited with Retry-After when an integration asks more than 3 times in a second, 5xx.
 * </ul>
 *
 * Times are stamped by the stand-in's own clock, which a test moves with {@link #at}, to the minute
 * as Notion does (see {@link #minutes}). The real Notion is never called.
 */
final class FakeNotion implements AutoCloseable {
  /** A token of the shape Notion gives; not a real one. */
  static final String TOKEN = "ntn_TESTNOTREAL0123456789abcdefghijklmnopqrstuvwxyzABCD";

  static final String DB = "11111111-1111-4111-8111-111111111111";
  static final String OTHER_DB = "22222222-2222-4222-8222-222222222222";
  static final JsonNodeFactory F = JsonNodeFactory.instance;
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final java.time.format.DateTimeFormatter TIME =
      java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  /** One request as the stand-in saw it. */
  record Seen(String method, String path, String body, long nanos) {
    JsonNode json() {
      return JSON.readTree(body);
    }
  }

  /** What the stand-in answers: a status and a body, or a dropped connection. */
  record Reply(int status, String body, boolean drop, Map<String, String> headers) {
    static Reply json(int status, JsonNode body) {
      return new Reply(status, body.toString(), false, Map.of());
    }

    static Reply dropped() {
      return new Reply(0, "", true, Map.of());
    }

    static Reply error(int status, String code, String message) {
      ObjectNode e = F.objectNode();
      e.put("object", "error").put("status", status).put("code", code).put("message", message);
      return json(status, e);
    }

    static Reply rateLimit(int seconds) {
      ObjectNode e = F.objectNode();
      e.put("object", "error").put("status", 429).put("code", "rate_limited").put("message", "You have been rate limited. Please try again in a few minutes.");
      return new Reply(429, e.toString(), false, Map.of("Retry-After", Integer.toString(seconds)));
    }
  }

  /** A database: its title and the type of each property (the first is the title). */
  static final class Db {
    final String id;
    final String title;
    final Map<String, String> types = new LinkedHashMap<>();
    final Map<String, List<String>> options = new LinkedHashMap<>();
    Instant created;
    Instant edited;

    Db(String id, String title) {
      this.id = id;
      this.title = title;
    }
  }

  /** A page of a database, with its properties in Notion's form. */
  static final class Pg {
    final String id = UUID.randomUUID().toString();
    final Db db;
    final ObjectNode properties = F.objectNode();
    final List<JsonNode> blocks = new ArrayList<>();
    Instant created;
    Instant edited;
    boolean archived;

    /** Notion has not shown it yet (a late edit): left out of queries and searches. */
    boolean hidden;

    Pg(Db db) {
      this.db = db;
    }
  }

  private final HttpServer server;
  final Map<String, Db> dbs = new LinkedHashMap<>();
  final Map<String, Pg> pages = new LinkedHashMap<>();
  final List<Seen> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
  private final Queue<Reply> faults = new ConcurrentLinkedQueue<>();
  private final Deque<Long> recent = new ArrayDeque<>();
  private Instant clock = Instant.parse("2026-12-08T10:00:00Z");
  private long blocksMade;

  /** Whether the stand-in enforces the rate limit (a test of the limit counts instead). */
  volatile boolean enforceRate = true;

  /** Whether times are given to the minute, as Notion gives them. */
  volatile boolean minutes = true;

  /** Called after each query is answered (a test changes pages while a poll pages on). */
  volatile java.util.function.Consumer<Seen> afterQuery = x -> {};

  private FakeNotion() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 100);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::serve);
    server.start();
  }

  static FakeNotion start() throws IOException {
    return new FakeNotion();
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  NotionAccount account() {
    return new NotionAccount(TOKEN, base(), null);
  }

  // ---------------------------------------------------------------- building the data

  /** A database with these properties: name/type pairs, the first of type title. */
  synchronized Db db(String id, String title, String... namesAndTypes) {
    Db d = new Db(id, title);
    for (int i = 0; i < namesAndTypes.length; i += 2) {
      d.types.put(namesAndTypes[i], namesAndTypes[i + 1]);
    }
    d.created = stamp(clock);
    d.edited = d.created;
    dbs.put(id, d);
    return d;
  }

  synchronized void at(String instant) {
    clock = Instant.parse(instant);
  }

  synchronized Instant now() {
    return clock;
  }

  synchronized void tick(long millis) {
    clock = clock.plusMillis(millis);
  }

  private Instant stamp(Instant t) {
    return minutes ? t.truncatedTo(ChronoUnit.MINUTES) : t;
  }

  static String time(Instant t) {
    return TIME.format(t);
  }

  /** The Notion form of a simple value by the property's type (for a test's own pages). */
  static ObjectNode value(String type, Object v) {
    ObjectNode o = F.objectNode();
    switch (type) {
      case "title", "rich_text" -> {
        ArrayNode a = o.putArray(type);
        ObjectNode t = a.addObject();
        t.put("type", "text").putObject("text").put("content", (String) v);
        t.put("plain_text", (String) v);
      }
      case "number" -> o.put("number", ((Number) v).doubleValue());
      case "checkbox" -> o.put("checkbox", (Boolean) v);
      case "select", "status" -> o.putObject(type).put("name", (String) v);
      case "multi_select" -> {
        ArrayNode a = o.putArray("multi_select");
        for (Object s : (List<?>) v) {
          a.addObject().put("name", (String) s);
        }
      }
      case "date" -> o.putObject("date").put("start", (String) v);
      case "url", "email", "phone_number" -> o.put(type, (String) v);
      default -> throw new IllegalArgumentException(type);
    }
    return o;
  }

  /** Adds a page now, as a person does in Notion: name/value pairs, the values simple. */
  synchronized Pg add(Db d, Object... namesAndValues) {
    Pg p = new Pg(d);
    p.created = stamp(clock);
    p.edited = p.created;
    set(p, namesAndValues);
    pages.put(p.id, p);
    return p;
  }

  /** Changes a page now, as a person does. */
  synchronized void change(Pg p, Object... namesAndValues) {
    set(p, namesAndValues);
    p.edited = stamp(clock);
  }

  private void set(Pg p, Object[] nv) {
    for (int i = 0; i < nv.length; i += 2) {
      String name = (String) nv[i];
      String type = p.db.types.get(name);
      ObjectNode v = value(type, nv[i + 1]);
      v.put("id", Integer.toHexString(name.hashCode())).put("type", type);
      p.properties.set(name, v);
    }
  }

  /** The next requests (not the who-am-I) are answered with these, in order, before anything else. */
  synchronized void failNext(Reply... replies) {
    faults.addAll(List.of(replies));
  }

  private volatile String failMethod;
  private volatile String failEnd;
  private volatile Reply failWith;

  /** The next request with this method and a path ending so is answered with this reply (once). */
  void failOn(String method, String pathEnd, Reply reply) {
    failWith = reply;
    failEnd = pathEnd;
    failMethod = method;
  }

  List<Seen> requests(String method) {
    return seen.stream().filter(s -> s.method().equals(method)).toList();
  }

  /** The most requests in any one second, by the times they arrived. */
  int mostInASecond() {
    List<Long> times = seen.stream().filter(s -> !s.path().equals("/v1/users/me")).map(Seen::nanos).sorted().toList();
    int most = 0;
    for (int i = 0; i < times.size(); i++) {
      int n = 0;
      for (int j = i; j < times.size() && times.get(j) - times.get(i) < 1_000_000_000L; j++) {
        n++;
      }
      most = Math.max(most, n);
    }
    return most;
  }

  // ---------------------------------------------------------------- the server

  private void serve(HttpExchange x) throws IOException {
    byte[] body = x.getRequestBody().readAllBytes();
    Seen s = new Seen(x.getRequestMethod(), x.getRequestURI().getRawPath(), new String(body, StandardCharsets.UTF_8), System.nanoTime());
    seen.add(s);
    Reply r;
    try {
      r = handle(s, x.getRequestHeaders().getFirst("Authorization"), x.getRequestHeaders().getFirst("Notion-Version"));
    } catch (RuntimeException e) {
      r = Reply.error(500, "internal_server_error", "The stand-in failed: " + e);
    }
    if (r.drop()) {
      x.close();
      return;
    }
    x.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
    r.headers().forEach((k, v) -> x.getResponseHeaders().add(k, v));
    byte[] out = r.body().getBytes(StandardCharsets.UTF_8);
    x.sendResponseHeaders(r.status(), out.length == 0 ? -1 : out.length);
    try (var o = x.getResponseBody()) {
      o.write(out);
    } catch (IOException gone) {
      // the caller stopped reading
    }
  }

  /** The stand-in's answer to one request (also used by tests that run it on another server). */
  synchronized Reply handle(Seen s, String auth, String version) {
    boolean me = s.path().equals("/v1/users/me");
    if (!faults.isEmpty() && !me) {
      return faults.poll();
    }
    Reply planned = failWith;
    if (planned != null && s.method().equals(failMethod) && s.path().endsWith(failEnd)) {
      failWith = null;
      return planned;
    }
    if (!("Bearer " + TOKEN).equals(auth)) {
      return Reply.error(401, "unauthorized", "API token is invalid.");
    }
    if (version == null || !version.matches("\\d{4}-\\d{2}-\\d{2}")) {
      return Reply.error(400, "invalid_request", "Notion-Version header failed validation.");
    }
    if (enforceRate && !me) {
      long now = s.nanos();
      while (!recent.isEmpty() && now - recent.peekFirst() >= 1_000_000_000L) {
        recent.pollFirst();
      }
      if (recent.size() >= 3) {
        return Reply.rateLimit(1);
      }
      recent.addLast(now);
    }
    String[] p = s.path().substring(1).split("/");
    String m = s.method();
    if (p.length < 2 || !p[0].equals("v1")) {
      return Reply.error(404, "invalid_request_url", "Invalid request URL.");
    }
    if (me && m.equals("GET")) {
      return Reply.json(200, F.objectNode().put("object", "user").put("id", "33333333-3333-4333-8333-333333333333").put("type", "bot").put("name", "Test integration"));
    }
    return switch (p[1]) {
      case "databases" -> databases(p, s);
      case "pages" -> pages(p, s);
      case "blocks" -> blocks(p, s);
      case "search" -> m.equals("POST") && p.length == 2 ? search(s) : Reply.error(404, "invalid_request_url", "Invalid request URL.");
      default -> Reply.error(404, "invalid_request_url", "Invalid request URL.");
    };
  }

  private Reply databases(String[] p, Seen s) {
    if (p.length < 3) {
      return Reply.error(404, "invalid_request_url", "Invalid request URL.");
    }
    Db d = dbs.get(p[2]);
    if (d == null || d.id.equals(OTHER_DB)) {
      return Reply.error(404, "object_not_found", "Could not find database with ID: " + p[2] + ". Make sure the relevant pages and databases are shared with your integration.");
    }
    if (p.length == 3 && s.method().equals("GET")) {
      return Reply.json(200, dbJson(d));
    }
    if (p.length == 4 && p[3].equals("query") && s.method().equals("POST")) {
      Reply r = query(d, s);
      afterQuery.accept(s);
      return r;
    }
    return Reply.error(404, "invalid_request_url", "Invalid request URL.");
  }

  private Reply pages(String[] p, Seen s) {
    String m = s.method();
    if (p.length == 2 && m.equals("POST")) {
      return create(s);
    }
    if (p.length == 3) {
      Pg pg = pages.get(p[2]);
      if (pg == null) {
        return Reply.error(404, "object_not_found", "Could not find page with ID: " + p[2] + ". Make sure the relevant pages and databases are shared with your integration.");
      }
      if (m.equals("GET")) {
        return Reply.json(200, pageJson(pg));
      }
      if (m.equals("PATCH")) {
        return update(pg, s);
      }
    }
    return Reply.error(404, "invalid_request_url", "Invalid request URL.");
  }

  private Reply blocks(String[] p, Seen s) {
    if (p.length == 4 && p[3].equals("children") && s.method().equals("PATCH")) {
      Pg pg = pages.get(p[2]);
      if (pg == null) {
        return Reply.error(404, "object_not_found", "Could not find block with ID: " + p[2] + ". Make sure the relevant pages and databases are shared with your integration.");
      }
      JsonNode kids = s.json().path("children");
      if (!kids.isArray() || kids.isEmpty()) {
        return Reply.error(400, "validation_error", "body failed validation: body.children should be defined, instead was `undefined`.");
      }
      if (kids.size() > 100) {
        return Reply.error(400, "validation_error", "body failed validation: body.children.length should be ≤ `100`, instead was `" + kids.size() + "`.");
      }
      ArrayNode out = F.arrayNode();
      for (JsonNode k : kids) {
        Reply bad = checkBlock(k);
        if (bad != null) {
          return bad;
        }
        out.add(addBlock(pg, k));
      }
      pg.edited = stamp(clock);
      ObjectNode list = F.objectNode();
      list.put("object", "list");
      list.set("results", out);
      list.put("has_more", false);
      return Reply.json(200, list);
    }
    return Reply.error(404, "invalid_request_url", "Invalid request URL.");
  }

  private Reply checkBlock(JsonNode k) {
    String type = k.path("type").asString("");
    if (type.isEmpty() || !k.has(type)) {
      return Reply.error(400, "validation_error", "body failed validation: body.children[0].type should be a valid block type.");
    }
    for (JsonNode t : k.path(type).path("rich_text")) {
      if (t.path("text").path("content").asString("").length() > 2000) {
        return Reply.error(400, "validation_error", "body failed validation: body.children[0]." + type + ".rich_text[0].text.content.length should be ≤ `2000`.");
      }
    }
    return null;
  }

  private ObjectNode addBlock(Pg pg, JsonNode k) {
    ObjectNode b = ((ObjectNode) k).deepCopy();
    b.put("object", "block");
    b.put("id", String.format("44444444-4444-4444-8444-%012d", ++blocksMade));
    b.put("created_time", time(stamp(clock)));
    pg.blocks.add(b);
    return b;
  }

  // ---------------------------------------------------------------- shapes

  /** A page as Notion gives it. */
  synchronized ObjectNode pageJson(Pg pg) {
    ObjectNode o = F.objectNode();
    o.put("object", "page");
    o.put("id", pg.id);
    o.put("created_time", time(pg.created));
    o.put("last_edited_time", time(pg.edited));
    o.put("archived", pg.archived);
    o.putObject("parent").put("type", "database_id").put("database_id", pg.db.id);
    o.put("url", "https://www.notion.so/" + pg.id.replace("-", ""));
    ObjectNode props = o.putObject("properties");
    for (Map.Entry<String, String> t : pg.db.types.entrySet()) {
      JsonNode v = pg.properties.get(t.getKey());
      if (v != null) {
        props.set(t.getKey(), v);
      } else {
        props.set(t.getKey(), empty(t.getKey(), t.getValue()));
      }
    }
    return o;
  }

  private static ObjectNode empty(String name, String type) {
    ObjectNode o = F.objectNode();
    o.put("id", Integer.toHexString(name.hashCode())).put("type", type);
    switch (type) {
      case "title", "rich_text", "multi_select", "relation", "people", "files" -> o.putArray(type);
      case "checkbox" -> o.put(type, false);
      default -> o.putNull(type);
    }
    return o;
  }

  private ObjectNode dbJson(Db d) {
    ObjectNode o = F.objectNode();
    o.put("object", "database");
    o.put("id", d.id);
    o.put("created_time", time(d.created));
    o.put("last_edited_time", time(d.edited));
    o.put("archived", false);
    o.put("url", "https://www.notion.so/" + d.id.replace("-", ""));
    ArrayNode t = o.putArray("title");
    t.addObject().put("type", "text").put("plain_text", d.title).putObject("text").put("content", d.title);
    ObjectNode props = o.putObject("properties");
    d.types.forEach((n, ty) -> props.putObject(n).put("id", Integer.toHexString(n.hashCode())).put("name", n).put("type", ty));
    return o;
  }

  // ---------------------------------------------------------------- query

  private static String titleOf(Pg p) {
    for (Map.Entry<String, String> t : p.db.types.entrySet()) {
      if (t.getValue().equals("title")) {
        return Props.plain(p.properties.path(t.getKey()).path("title"));
      }
    }
    return "";
  }

  private Reply query(Db d, Seen s) {
    JsonNode body = s.json();
    int size = body.path("page_size").asInt(100);
    if (size < 1 || size > 100) {
      return Reply.error(400, "validation_error", "body failed validation: body.page_size should be ≤ `100`, instead was `" + size + "`.");
    }
    List<Pg> hit = new ArrayList<>();
    try {
      for (Pg p : pages.values()) {
        if (p.db == d && !p.archived && !p.hidden && (!body.has("filter") || matches(d, p, body.path("filter"), 1))) {
          hit.add(p);
        }
      }
      sort(hit, body.path("sorts"), d);
    } catch (IllegalArgumentException e) {
      return Reply.error(400, "validation_error", e.getMessage());
    }
    return Reply.json(200, paged(hit, body, size, false));
  }

  private ObjectNode paged(List<Pg> hit, JsonNode body, int size, boolean mixed) {
    int from = 0;
    if (body.has("start_cursor")) {
      from = Integer.parseInt(body.path("start_cursor").asString().substring(4));
    }
    int to = Math.min(hit.size(), from + size);
    ObjectNode o = F.objectNode();
    o.put("object", "list");
    ArrayNode results = o.putArray("results");
    for (int i = from; i < to; i++) {
      results.add(pageJson(hit.get(i)));
    }
    o.put("has_more", to < hit.size());
    if (to < hit.size()) {
      o.put("next_cursor", "cur:" + to);
    } else {
      o.putNull("next_cursor");
    }
    return o;
  }

  private void sort(List<Pg> hit, JsonNode sorts, Db d) {
    if (!sorts.isArray() || sorts.isEmpty()) {
      return;
    }
    Comparator<Pg> cmp = null;
    for (JsonNode s : sorts) {
      boolean desc = "descending".equals(s.path("direction").asString());
      Comparator<Pg> c;
      if (s.has("timestamp")) {
        c = s.path("timestamp").asString().equals("created_time") ? Comparator.comparing(p -> p.created) : Comparator.comparing(p -> p.edited);
      } else if (s.has("property")) {
        String name = s.path("property").asString();
        if (!d.types.containsKey(name)) {
          throw new IllegalArgumentException("Could not find sort property with name or id: " + name);
        }
        c = Comparator.comparing(p -> sortKey(p, name));
      } else {
        throw new IllegalArgumentException("body failed validation: body.sorts[0].property should be defined.");
      }
      c = desc ? c.reversed() : c;
      cmp = cmp == null ? c : cmp.thenComparing(c);
    }
    hit.sort(cmp);
  }

  private static String sortKey(Pg p, String name) {
    JsonNode v = p.properties.path(name);
    String type = v.path("type").asString("");
    return switch (type) {
      case "title", "rich_text" -> Props.plain(v.path(type));
      case "number" -> String.format("%020.4f", v.path("number").asDouble());
      case "select", "status" -> v.path(type).path("name").asString("");
      default -> "";
    };
  }

  private boolean matches(Db d, Pg p, JsonNode f, int depth) {
    if (f.has("and") || f.has("or")) {
      if (depth > 2) {
        throw new IllegalArgumentException("body failed validation: body.filter.or[0].and[0].and should be not present, instead was an array: compound filters can be nested up to two levels.");
      }
      boolean and = f.has("and");
      for (JsonNode sub : f.path(and ? "and" : "or")) {
        boolean r = matches(d, p, sub, depth + 1);
        if (and && !r) {
          return false;
        }
        if (!and && r) {
          return true;
        }
      }
      return and;
    }
    if (f.has("timestamp")) {
      String ts = f.path("timestamp").asString();
      Instant t = ts.equals("created_time") ? p.created : p.edited;
      JsonNode cond = f.path(ts);
      for (Map.Entry<String, JsonNode> e : cond.properties()) {
        Instant at = Instant.parse(e.getValue().asString());
        boolean ok =
            switch (e.getKey()) {
              case "on_or_after" -> !t.isBefore(minutes ? at.truncatedTo(ChronoUnit.MINUTES) : at);
              case "after" -> t.isAfter(at);
              case "before" -> t.isBefore(at);
              case "on_or_before" -> !t.isAfter(at);
              case "equals" -> t.equals(at);
              default -> throw new IllegalArgumentException("body failed validation: unknown timestamp condition " + e.getKey());
            };
        if (!ok) {
          return false;
        }
      }
      return true;
    }
    String name = f.path("property").asString("");
    String type = d.types.get(name);
    if (type == null) {
      throw new IllegalArgumentException("Could not find property with name or id: " + name);
    }
    JsonNode cond = f.path(type);
    if (!cond.isObject() || cond.isEmpty()) {
      throw new IllegalArgumentException("body failed validation: body.filter.property '" + name + "' is a " + type + " property, so its condition must be under " + type + ".");
    }
    JsonNode v = p.properties.path(name);
    Map.Entry<String, JsonNode> c = cond.properties().iterator().next();
    String key = c.getKey();
    JsonNode want = c.getValue();
    return switch (type) {
      case "title", "rich_text" -> {
        String have = Props.plain(v.path(type));
        yield switch (key) {
          case "equals" -> have.equals(want.asString());
          case "does_not_equal" -> !have.equals(want.asString());
          case "contains" -> have.toLowerCase().contains(want.asString().toLowerCase());
          case "is_empty" -> have.isEmpty();
          case "is_not_empty" -> !have.isEmpty();
          default -> throw new IllegalArgumentException("body failed validation: unknown condition " + key);
        };
      }
      case "select", "status" -> {
        String have = v.path(type).path("name").asString("");
        yield switch (key) {
          case "equals" -> have.equals(want.asString());
          case "does_not_equal" -> !have.equals(want.asString());
          case "is_empty" -> have.isEmpty();
          case "is_not_empty" -> !have.isEmpty();
          default -> throw new IllegalArgumentException("body failed validation: unknown condition " + key);
        };
      }
      case "number" -> {
        double have = v.path("number").asDouble();
        boolean none = v.path("number").isNull() || v.path("number").isMissingNode();
        yield switch (key) {
          case "equals" -> !none && have == want.asDouble();
          case "greater_than" -> !none && have > want.asDouble();
          case "less_than" -> !none && have < want.asDouble();
          case "is_empty" -> none;
          case "is_not_empty" -> !none;
          default -> throw new IllegalArgumentException("body failed validation: unknown condition " + key);
        };
      }
      case "checkbox" -> v.path("checkbox").asBoolean(false) == want.asBoolean();
      default -> throw new IllegalArgumentException("The stand-in does not filter by " + type + " properties");
    };
  }

  // ---------------------------------------------------------------- search

  private Reply search(Seen s) {
    JsonNode body = s.json();
    String q = body.path("query").asString("").toLowerCase();
    String only = body.path("filter").path("value").asString("");
    int size = body.path("page_size").asInt(100);
    if (size < 1 || size > 100) {
      return Reply.error(400, "validation_error", "body failed validation: body.page_size should be ≤ `100`.");
    }
    record Hit(Instant edited, ObjectNode json) {}
    List<Hit> hits = new ArrayList<>();
    if (!only.equals("database")) {
      for (Pg p : pages.values()) {
        if (!p.archived && titleOf(p).toLowerCase().contains(q)) {
          hits.add(new Hit(p.edited, pageJson(p)));
        }
      }
    }
    if (!only.equals("page")) {
      for (Db d : dbs.values()) {
        if (!d.id.equals(OTHER_DB) && d.title.toLowerCase().contains(q)) {
          hits.add(new Hit(d.edited, dbJson(d)));
        }
      }
    }
    if (body.path("sort").has("direction")) {
      Comparator<Hit> c = Comparator.comparing(Hit::edited);
      hits.sort("descending".equals(body.path("sort").path("direction").asString()) ? c.reversed() : c);
    }
    int from = body.has("start_cursor") ? Integer.parseInt(body.path("start_cursor").asString().substring(4)) : 0;
    int to = Math.min(hits.size(), from + size);
    ObjectNode o = F.objectNode();
    o.put("object", "list");
    ArrayNode results = o.putArray("results");
    for (int i = from; i < to; i++) {
      results.add(hits.get(i).json());
    }
    o.put("has_more", to < hits.size());
    if (to < hits.size()) {
      o.put("next_cursor", "cur:" + to);
    } else {
      o.putNull("next_cursor");
    }
    return Reply.json(200, o);
  }

  // ---------------------------------------------------------------- writing

  /** Stores the properties given in Notion's form; a refusal as Notion words it, or null. */
  private Reply store(Pg pg, JsonNode props) {
    Map<String, JsonNode> staged = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> e : props.properties()) {
      String type = pg.db.types.get(e.getKey());
      if (type == null) {
        return Reply.error(400, "validation_error", e.getKey() + " is not a property that exists.");
      }
      if (!e.getValue().has(type)) {
        return Reply.error(400, "validation_error", "body failed validation: body.properties." + e.getKey() + " should be a " + type + " value, instead it was " + e.getValue() + ".");
      }
      if (type.equals("select") && e.getValue().path("select").isObject() && e.getValue().path("select").path("name").asString("").contains(",")) {
        return Reply.error(400, "validation_error", "Select option names cannot contain commas.");
      }
      for (JsonNode t : e.getValue().path(type)) {
        if (t.path("text").path("content").asString("").length() > 2000) {
          return Reply.error(400, "validation_error", "body failed validation: body.properties." + e.getKey() + "." + type + "[0].text.content.length should be ≤ `2000`.");
        }
      }
      ObjectNode v = ((ObjectNode) e.getValue()).deepCopy();
      v.put("id", Integer.toHexString(e.getKey().hashCode())).put("type", type);
      if (type.equals("title") || type.equals("rich_text")) {
        for (JsonNode t : v.path(type)) {
          ((ObjectNode) t).put("plain_text", t.path("text").path("content").asString(""));
        }
      }
      staged.put(e.getKey(), v);
    }
    staged.forEach(pg.properties::set);
    return null;
  }

  private Reply create(Seen s) {
    JsonNode body = s.json();
    String dbId = body.path("parent").path("database_id").asString("");
    Db d = dbs.get(dbId);
    if (d == null || d.id.equals(OTHER_DB)) {
      return Reply.error(404, "object_not_found", "Could not find database with ID: " + dbId + ". Make sure the relevant pages and databases are shared with your integration.");
    }
    if (!body.path("properties").isObject()) {
      return Reply.error(400, "validation_error", "body failed validation: body.properties should be defined, instead was `undefined`.");
    }
    JsonNode kids = body.path("children");
    if (kids.size() > 100) {
      return Reply.error(400, "validation_error", "body failed validation: body.children.length should be ≤ `100`, instead was `" + kids.size() + "`.");
    }
    Pg pg = new Pg(d);
    Reply bad = store(pg, body.path("properties"));
    if (bad != null) {
      return bad;
    }
    for (JsonNode k : kids) {
      bad = checkBlock(k);
      if (bad != null) {
        return bad;
      }
    }
    pg.created = stamp(clock);
    pg.edited = pg.created;
    for (JsonNode k : kids) {
      addBlock(pg, k);
    }
    pages.put(pg.id, pg);
    return Reply.json(200, pageJson(pg));
  }

  private Reply update(Pg pg, Seen s) {
    JsonNode body = s.json();
    if (body.has("properties")) {
      Reply bad = store(pg, body.path("properties"));
      if (bad != null) {
        return bad;
      }
    }
    if (body.has("archived")) {
      pg.archived = body.path("archived").asBoolean();
    }
    pg.edited = stamp(clock);
    return Reply.json(200, pageJson(pg));
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
