// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.kit.CallFailed;
import com.modcron.kit.Why;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Overloaded;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Notion: one operation on pages and databases per Modcron message. Creates, updates and appends are
 * made once: once one may have reached Notion it is never sent again (Notion has no way to tell a
 * repeat), so a lost answer is an error that says it may or may not have been carried out. A 429
 * (Notion did nothing) is waited out and tried again. About 3 requests a second go to one
 * integration.
 */
@NodeType(
    id = "notion",
    name = "Notion",
    category = "notion",
    icon = "brand-notion",
    simulateSafe = true,
    description =
        "Does one thing with Notion for each Modcron message: query a database (filtered, sorted,"
            + " following Notion's pages up to a limit), get a page, create a page in a database, update a"
            + " page's properties, archive a page, append blocks to a page, or search the pages and"
            + " databases shared with the integration. Properties are given as simple values (a text, a"
            + " number, true or false, the name of a choice, a date as text ...), which the node makes into"
            + " Notion's own form by each property's type, or already in Notion's own form. Blocks are given"
            + " as text (one paragraph each) or as Notion's own block objects, 100 to a request. A create,"
            + " an update, an archive or an append is never repeated once it may have reached Notion: if"
            + " the answer is lost, the error says it may or may not have been carried out. Notion allows"
            + " about 3 requests a second to an integration: the node keeps to it, and a 429 is waited out"
            + " as Notion asks and tried again. Notion's result is written to the result path; anything"
            + " Notion refuses goes to the error output in words. When simulated nothing is changed: the"
            + " result shows what would be sent; query, get and search read from Notion once, and so does"
            + " the look at a database's or page's properties that makes simple values into Notion's form."
            + Help.NOT_TRIED)
public class Notion implements ProcessNode<Notion.Config> {

  /** Where the result goes when no result path is set. */
  static final String RESULT_PATH = "payload.notion";

  /** Where the properties to create or update come from when no path is set. */
  static final String DATA_PATH = "payload.properties";

  /** Where the blocks to append come from when no path is set. */
  static final String BLOCKS_PATH = "payload.blocks";

  static final String QUERY = "query database";
  static final String GET = "get page";
  static final String CREATE = "create page";
  static final String UPDATE = "update page";
  static final String ARCHIVE = "archive page";
  static final String APPEND = "append blocks";
  static final String SEARCH = "search";

  static final List<String> OPERATIONS = List.of(QUERY, GET, CREATE, UPDATE, ARCHIVE, APPEND, SEARCH);

  static final String SIMPLE = "simple values";
  static final String AS_NOTION = "as Notion gives them";

  static final String PAGES = "pages";
  static final String DATABASES = "databases";
  static final String BOTH = "pages and databases";

  static final String RELEVANCE = "best match first";
  static final String NEWEST = "last edited first";
  static final String OLDEST = "last edited last";

  /** The most pages or results one query or search gives. */
  static final int MOST_RESULTS = 10_000;

  static final int DEFAULT_RESULTS = 100;

  /** The most characters of results a query holds: more is refused in words, never cut. */
  static final long RESULT_CHARS = 3L * 1024 * 1024;

  /** How long a query waits for working memory that other nodes hold (it is also bounded by the node's time limit). */
  static final java.time.Duration GROW_WAIT = java.time.Duration.ofSeconds(60);

  /** For tests: called with the index of the first block of each request, before room is asked for it. */
  static volatile java.util.function.IntConsumer growHook = i -> {};

  /** The most blocks an append names in its result (by id and type). */
  static final int MOST_KEPT = 10_000;

  /** The blocks of a preview. */
  static final int PREVIEW_BLOCKS = 10;

  public record Config(
      @Field(
              label = "Integration",
              kind = FieldKind.SERVICE,
              serviceType = "notion-account",
              required = true,
              help = Help.ACCOUNT)
          String account,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {QUERY, GET, CREATE, UPDATE, ARCHIVE, APPEND, SEARCH},
              defaultValue = "\"" + QUERY + "\"",
              help =
                  "What to do. query database: the pages of a database, up to a limit. get page: one page by"
                      + " its id. create page: a page in a database, from properties in the Modcron message."
                      + " update page: change the properties given of a page (a property not given is left as"
                      + " it is). archive page: move a page to the trash. append blocks: add blocks (text,"
                      + " headings, lists ...) to the end of a page. search: the pages and databases shared"
                      + " with the integration, by title.")
          String operation,
      @Field(
              label = "Database",
              templates = true,
              showWhen = "operation=" + QUERY + "|" + CREATE,
              help = Help.DATABASE + " May use {{path}}.")
          String database,
      @Field(
              label = "Page",
              templates = true,
              defaultValue = "\"{{payload.id}}\"",
              showWhen = "operation=" + GET + "|" + UPDATE + "|" + ARCHIVE + "|" + APPEND,
              help =
                  "The page: its id or its address as Notion shows it. The default is the id of a page that"
                      + " Notion In or query database gave. For append blocks it may also be the id of a block"
                      + " that can hold blocks. May use {{path}}.")
          String page,
      @Field(
              label = "Properties from",
              kind = FieldKind.PATH,
              showWhen = "operation=" + CREATE + "|" + UPDATE,
              help =
                  "Where in the Modcron message the properties are: an object of property names and values"
                      + " (empty: payload.properties). A value is a simple one, made into Notion's form by the"
                      + " property's type: a title or text as text, a number as a number, a checkbox as true or"
                      + " false, a select or status as the option's name, a multi-select as a list of names, a"
                      + " date as text (2026-12-31 or with a time) or {start, end, time_zone}, a url, email or"
                      + " phone number as text, a relation as a list of page ids, people as a list of user ids,"
                      + " files as a list of addresses. An empty value (null, \"\", []) clears the property."
                      + " A value already in Notion's own form ({\"select\": {\"name\": \"Open\"}}) is sent as it is.")
          String data,
      @Field(
              label = "Blocks from",
              kind = FieldKind.PATH,
              showWhen = "operation=" + CREATE + "|" + APPEND,
              help =
                  "Where in the Modcron message the blocks are: a list of texts (one paragraph each) and"
                      + " Notion block objects ({\"type\": \"heading_2\", \"heading_2\": {\"rich_text\": [...]}}),"
                      + " or one of them. Empty: for append blocks payload.blocks; for create page, no content."
                      + " A text over 2,000 characters is cut into pieces Notion takes. Blocks go 100 to a request.")
          String content,
      @Field(
              label = "Filter",
              kind = FieldKind.JSON,
              showWhen = "operation=" + QUERY,
              help = Help.FILTER + " Not used when Filter from is set.")
          JsonNode filter,
      @Field(
              label = "Filter from",
              kind = FieldKind.PATH,
              showWhen = "operation=" + QUERY,
              help =
                  "Optional. Where in the Modcron message a filter object is, used instead of Filter."
                      + " Nothing there: no filter.")
          String filterFrom,
      @Field(
              label = "Sort",
              kind = FieldKind.ROWS,
              showWhen = "operation=" + QUERY,
              help = "Optional. Sort by these, the first first. Without a sort, Notion's own order.")
          List<SortBy> sort,
      @Field(
              label = "Search for",
              templates = true,
              showWhen = "operation=" + SEARCH,
              help =
                  "Optional. Text that the titles of pages and databases must contain. Empty: all of them."
                      + " May use {{path}}.")
          String searchText,
      @Field(
              label = "Look for",
              kind = FieldKind.SELECT,
              options = {PAGES, DATABASES, BOTH},
              defaultValue = "\"" + PAGES + "\"",
              showWhen = "operation=" + SEARCH,
              help = "Whether to find pages, databases or both.")
          String lookFor,
      @Field(
              label = "Order",
              kind = FieldKind.SELECT,
              options = {RELEVANCE, NEWEST, OLDEST},
              defaultValue = "\"" + RELEVANCE + "\"",
              showWhen = "operation=" + SEARCH,
              help = "Notion's own order of the best matches, or by the time of the last edit.")
          String order,
      @Field(
              label = "Most results",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "operation=" + QUERY + "|" + SEARCH,
              help =
                  "The most pages (or results) to give, 1 to 10,000 (Notion gives 100 a page and the node"
                      + " follows the pages). If Notion has more than that, the result says truncated: true"
                      + " (only then; a whole result says false). They are held in the server's working"
                      + " memory: a result over about 3 MB is refused in words (ask for fewer, or narrow"
                      + " the filter), never cut.")
          Integer maxResults,
      @Field(
              label = "Properties as",
              kind = FieldKind.SELECT,
              options = {SIMPLE, AS_NOTION},
              defaultValue = "\"" + SIMPLE + "\"",
              help = Help.VALUES)
          String values,
      @Field(
              label = "Largest input (MB)",
              kind = FieldKind.NUMBER,
              defaultValue = "4",
              showWhen = "operation=" + CREATE + "|" + APPEND,
              help =
                  "The most the blocks of one Modcron message may come to, in MB (1 to 64). More is refused in"
                      + " words before anything is sent. The node holds working memory for about twice this while"
                      + " it sends, so a server with little memory (16 MB on a 128 MB heap) should keep it low;"
                      + " the check of the node warns when this is more than the server can hold.")
          Integer largestInput,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help =
                  "Where Notion's result is written: {pages, count, truncated} for query database,"
                      + " {results, count, truncated} for search, the page for get, create, update and"
                      + " archive, {blocks, count, truncated} for append blocks (blocks: the id and type of each block made, up to 10,000). A page is {object, id, url, title,"
                      + " created_time, last_edited_time, archived, parent, properties}. Must be under"
                      + " payload. When simulated, what would be sent.")
          String resultPath) {}

  /** One thing to sort by. */
  public record SortBy(
      @Field(
              label = "By",
              kind = FieldKind.SELECT,
              options = {"a property", "created time", "last edited time"},
              defaultValue = "\"a property\"",
              help = "What to sort by: one of the database's properties, or the time a page was made or last edited.")
          String by,
      @Field(label = "Property", help = "The property's name, when sorting by a property. It must match exactly.")
          String property,
      @Field(
              label = "Direction",
              kind = FieldKind.SELECT,
              options = {"ascending", "descending"},
              defaultValue = "\"ascending\"",
              help = "Smallest first, or largest first.")
          String direction) {}

  private volatile NotionApi api;
  private volatile boolean alarmRaised;

  /**
   * Makes the integration's client and checks its token. A service that is missing or whose token is
   * not usable does not stop the node: each Modcron message then goes to the error output saying so.
   */
  @Override
  public void start(NodeHost<Config> host) throws Exception {
    Config c = host.config();
    try {
      api = NotionApi.of(host, c.account(), null);
    } catch (NodeError e) {
      host.alarm(e.getMessage());
      host.log().error(e.getMessage());
      return;
    }
    check(host);
  }

  /**
   * Checks the token with Notion's own "who am I", once, as the node starts (also when simulated:
   * it changes nothing). A refused token raises the alarm; a Notion that cannot be reached now is
   * only logged: each operation says so itself.
   */
  private void check(NodeHost<Config> host) {
    try (NotionApi once = NotionApi.of(host, host.config().account(), null, 1)) {
      JsonNode me = once.whoami();
      host.log().info("Acting as the Notion integration " + me.path("name").asString(me.path("id").asString("(unnamed)")));
    } catch (CallFailed f) {
      if (f.kind() == CallFailed.Kind.SIGN_IN_REFUSED) {
        String text =
            "Notion refused the token of the service '"
                + host.config().account()
                + "' ("
                + f.getMessage()
                + "): give the service an integration token that is still valid";
        host.alarm(text);
        alarmRaised = true;
        host.log().error(text);
      } else {
        host.log().warn("Could not check the token with Notion now: " + f.getMessage());
      }
    } catch (NodeError e) {
      host.log().warn("Could not check the token with Notion: " + e.getMessage());
    } catch (RuntimeException busy) {
      // the server had no working memory for the answer just now (it is busy): the check is only a courtesy
      host.log().warn("Could not check the token with Notion now: " + Why.of(busy));
    }
  }

  @Override
  public void stop(NodeHost<Config> host) {
    NotionApi a = api;
    if (a != null) {
      a.close();
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Support.checkResultPath(c.resultPath(), problems);
    Support.checkTemplate("database", c.database(), problems);
    Support.checkTemplate("page", c.page(), problems);
    Support.checkTemplate("searchText", c.searchText(), problems);
    Support.checkFilter(c.filter(), problems);
    for (String[] p : new String[][] {{"data", c.data()}, {"content", c.content()}, {"filterFrom", c.filterFrom()}}) {
      if (!Support.blank(p[1]) && !Path.isValid(p[1].strip())) {
        problems.add(Problem.error(p[0], "Not a valid path."));
      }
    }
    if (c.maxResults() != null && (c.maxResults() < 1 || c.maxResults() > MOST_RESULTS)) {
      problems.add(Problem.error("maxResults", "From 1 to " + String.format("%,d", MOST_RESULTS) + "."));
    }
    if (c.largestInput() != null && (c.largestInput() < 1 || c.largestInput() > 64)) {
      problems.add(Problem.error("largestInput", "From 1 to 64 MB."));
    } else if (draft != null && draft.workingMemory() > 0 && largest(c) * 2 > draft.workingMemory()
        && (CREATE.equals(c.operation()) || APPEND.equals(c.operation()))) {
      problems.add(
          Problem.warning(
              "largestInput",
              "Largest input is " + Support.mib(largest(c)) + ": the node holds about twice that while it sends, and this"
                  + " server has " + Support.mib(draft.workingMemory()) + " of working memory in all. A message that big may wait for room or be refused."));
    }
    if (!Support.blank(c.operation()) && !OPERATIONS.contains(c.operation())) {
      problems.add(Problem.error("operation", "Not one of: " + String.join(", ", OPERATIONS) + "."));
    }
    if (c.sort() != null) {
      for (SortBy s : c.sort()) {
        if (s == null || (isProperty(s) && Support.blank(s.property()))) {
          problems.add(Problem.error("sort", "A sort by a property needs the property's name."));
        }
      }
    }
    return problems;
  }

  private static long largest(Config c) {
    return (c.largestInput() == null ? 4L : c.largestInput()) * 1024 * 1024;
  }

  /** The size of the blocks as JSON, counted one at a time; refused in words when over the limit. */
  private static long sized(List<JsonNode> blocks, Config c) throws NodeError {
    long n = 0;
    for (JsonNode b : blocks) {
      n += b.toString().length();
      if (n > largest(c)) {
        throw new NodeError(
            "The blocks come to more than Largest input (" + Support.mib(largest(c)) + "): nothing was sent. Send them in smaller"
                + " messages, or raise Largest input (up to 64 MB, if the server has the memory)");
      }
    }
    return n;
  }

  private static boolean isProperty(SortBy s) {
    return s.by() == null || s.by().isBlank() || s.by().equals("a property");
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    // before any field is read: whatever a deploy has changed since, those blocks have been sent
    SentSoFar.refuseIfCut(host, in);
    boolean saidByTheMessage = false;
    try {
      Outputs out = handle(in, host);
      saidByTheMessage = true;
      return out;
    } catch (NodeError | Overloaded e) {
      saidByTheMessage = true;
      SentSoFar.forget(host, in); // the message leaves by the error output, in words of its own
      throw e;
    } finally {
      if (!saidByTheMessage) {
        SentSoFar.log(host, in);
      }
    }
    // anything else thrown (the engine ending a wait, a crash it may retry) keeps what was sent
  }

  private Outputs handle(Message in, NodeHost<Config> host) throws Exception {
    Config c = host.config();
    String op = Support.blank(c.operation()) ? QUERY : c.operation();
    // A token changed on the running service (a secret: no deploy, so no restart) is used from this
    // message on. The service gone, or its token unusable, is said in words.
    NotionApi a = NotionApi.current(api, host, c.account(), null);
    if (a != api) {
      boolean wasBroken = api == null;
      api = a;
      if (wasBroken) {
        host.clearAlarm(); // the service has a usable token now
      }
    }
    boolean simple = !AS_NOTION.equals(c.values());
    Message out =
        switch (op) {
          case QUERY -> query(in, host, a, simple);
          case GET -> Support.write(in, c.resultPath(), Props.page(a.page(pageId(c, in)), simple));
          case CREATE -> create(in, host, a, simple);
          case UPDATE -> update(in, host, a, simple);
          case ARCHIVE -> archive(in, host, a, simple);
          case APPEND -> append(in, host, a);
          case SEARCH -> search(in, host, a, simple);
          default -> throw new NodeError("Unknown operation '" + op + "'");
        };
    if (alarmRaised) {
      alarmRaised = false;
      host.clearAlarm(); // Notion took the token after all
    }
    return Outputs.to("out", out);
  }

  private static String pageId(Config c, Message in) throws NodeError {
    return Ids.of(Support.required(c.page(), in, "page"), "page");
  }

  // ---------------------------------------------------------------- reading

  private Message query(Message in, NodeHost<Config> host, NotionApi a, boolean simple) throws Exception {
    Config c = host.config();
    String database = Ids.of(Support.required(c.database(), in, "database"), "database");
    ObjectNode body = Support.F.objectNode();
    JsonNode filter = c.filter();
    if (!Support.blank(c.filterFrom())) {
      JsonNode v = optional(in, c.filterFrom().strip());
      if (v != null && !v.isObject()) {
        throw new NodeError("The filter at " + c.filterFrom().strip() + " must be an object, not " + kind(v));
      }
      filter = v;
    }
    if (filter != null && filter.isObject() && !filter.isEmpty()) {
      body.set("filter", filter);
    }
    if (c.sort() != null) {
      ArrayNode sorts = Support.F.arrayNode();
      for (SortBy s : c.sort()) {
        if (s == null) {
          continue;
        }
        ObjectNode o = sorts.addObject();
        if (isProperty(s)) {
          o.put("property", s.property().strip());
        } else {
          o.put("timestamp", s.by().equals("created time") ? "created_time" : "last_edited_time");
        }
        o.put("direction", "descending".equals(s.direction()) ? "descending" : "ascending");
      }
      if (!sorts.isEmpty()) {
        body.set("sorts", sorts);
      }
    }
    return gather(in, host, "pages", simple, (cursor, size, holding) -> a.queryPage(database, body, cursor, size, holding));
  }

  private Message search(Message in, NodeHost<Config> host, NotionApi a, boolean simple) throws Exception {
    Config c = host.config();
    ObjectNode body = Support.F.objectNode();
    String text = Support.text(c.searchText(), in);
    if (!text.isEmpty()) {
      body.put("query", text);
    }
    String look = c.lookFor() == null ? PAGES : c.lookFor();
    if (!look.equals(BOTH)) {
      body.putObject("filter").put("property", "object").put("value", look.equals(DATABASES) ? "database" : "page");
    }
    String order = c.order() == null ? RELEVANCE : c.order();
    if (!order.equals(RELEVANCE)) {
      body.putObject("sort").put("direction", order.equals(NEWEST) ? "descending" : "ascending").put("timestamp", "last_edited_time");
    }
    return gather(in, host, "results", simple, (cursor, size, holding) -> a.searchPage(body, cursor, size, holding));
  }

  /** Fetches one page of a list: from the cursor, with this page size; {@code holding}: pages are already held. */
  private interface Fetch {
    JsonNode page(String cursor, int[] size, boolean holding) throws NodeError;
  }

  /** Follows Notion's pages up to the limit and writes {name: [...], count, truncated}. */
  private Message gather(Message in, NodeHost<Config> host, String name, boolean simple, Fetch fetch)
      throws Exception {
    Config c = host.config();
    int most = c.maxResults() == null ? DEFAULT_RESULTS : c.maxResults();
    if (most < 1 || most > MOST_RESULTS) {
      throw new NodeError("Most results must be from 1 to " + String.format("%,d", MOST_RESULTS));
    }
    ArrayNode results = Support.F.arrayNode();
    boolean truncated = false;
    long chars = 0;
    int[] size = {Math.min(NotionApi.PAGE, most)};
    String cursor = null;
    // The results are held in working memory while they are gathered: a lease grown by page.
    try (MemoryLease lease = host.memory().reserve(1024)) {
      while (true) {
        JsonNode page;
        try {
          page = fetch.page(cursor, size, !results.isEmpty());
        } catch (Overloaded busy) {
          if (results.isEmpty()) {
            throw busy;
          }
          // Pages are held and the server has no working memory for even one more: refused in words saying how
          // much is held (the read never waits while holding pages).
          throw new NodeError(
              "The query holds "
                  + Support.count(results.size(), "result")
                  + " ("
                  + Support.mib(chars)
                  + " of text) and the server has no working memory for the next page now ("
                  + busy.getMessage()
                  + "). Ask for fewer (Most results) or narrow the filter, or query again when other nodes have finished",
              busy);
        }
        long pageChars = 0;
        for (JsonNode r : page.path("results")) {
          if (results.size() >= most) {
            truncated = true;
            break;
          }
          JsonNode kept = Props.result(r, simple); // what is kept: the answer's page itself is let go after this one
          pageChars += kept.toString().length();
          if (chars + pageChars > RESULT_CHARS) {
            throw new NodeError(
                "The result is over "
                    + Support.mib(RESULT_CHARS)
                    + " after "
                    + Support.count(results.size() + 1, "result")
                    + ", more than a node holds in working memory: ask for fewer (Most results) or narrow the"
                    + " filter, and read the rest in a second step");
          }
          results.add(kept);
        }
        chars += pageChars;
        lease.grow(MemoryEstimate.jsonText(pageChars)); // never waits while holding pages: refused in words if there is no room now
        cursor = page.path("has_more").asBoolean() ? page.path("next_cursor").asString(null) : null;
        if (results.size() >= most) {
          truncated |= cursor != null;
          break;
        }
        if (cursor == null) {
          break;
        }
      }
    }
    ObjectNode result = Support.F.objectNode();
    result.set(name, results);
    result.put("count", results.size());
    result.put("truncated", truncated);
    return Support.write(in, c.resultPath(), result);
  }

  // ---------------------------------------------------------------- writing

  private Message create(Message in, NodeHost<Config> host, NotionApi a, boolean simple) throws Exception {
    Config c = host.config();
    String database = Ids.of(Support.required(c.database(), in, "database"), "database");
    JsonNode given = object(in, Support.blank(c.data()) ? DATA_PATH : c.data().strip(), "properties");
    Map<String, String> types = null;
    if (!Props.allNative(given)) {
      types = Props.types(a.database(database).path("properties"));
    }
    ObjectNode properties = Props.toNotion(given, types, "the database " + database);
    List<JsonNode> blocks = Support.blank(c.content()) ? List.of() : blocks(in, c.content().strip());
    ObjectNode body = Support.F.objectNode();
    body.putObject("parent").put("database_id", database);
    body.set("properties", properties);
    if (!blocks.isEmpty()) {
      ArrayNode children = body.putArray("children");
      blocks.stream().limit(NotionApi.PAGE).forEach(children::add);
    }
    if (a.simulating()) {
      return Support.write(in, c.resultPath(), preview(CREATE, body, blocks.size()));
    }
    JsonNode made;
    // The blocks are held in working memory while they are sent: a lease for them up front (waiting for room;
    // refused in words, with nothing sent, if there is none).
    try (MemoryLease lease = host.memory().reserve(1_048_576 + sized(blocks, c) * 2, GROW_WAIT)) {
      made = a.createPage(body);
      for (int i = NotionApi.PAGE; i < blocks.size(); i += NotionApi.PAGE) {
        SentSoFar.keep(host, in, made.path("id").asString(), true, i, blocks.size());
        List<JsonNode> batch = blocks.subList(i, Math.min(blocks.size(), i + NotionApi.PAGE));
        ObjectNode more = Support.F.objectNode();
        more.putArray("children").addAll(batch);
        try {
          a.appendBlocks(made.path("id").asString(), more);
        } catch (NodeError e) {
          throw new NodeError(
              "The page "
                  + made.path("id").asString()
                  + " was made with its properties and the first "
                  + i
                  + " of "
                  + blocks.size()
                  + " blocks; appending blocks "
                  + (i + 1)
                  + " to "
                  + (i + batch.size())
                  + " failed: "
                  + e.getMessage()
                  + ((e instanceof NotionApi.Unsure || (e instanceof CallFailed f && f.mayHaveBeenCarriedOut())) ? " (they may or may not have been appended)" : " (none of them was appended)"),
              e);
        }
      }
    }
    SentSoFar.forget(host, in);
    return Support.write(in, c.resultPath(), Props.page(made, simple));
  }

  private Message update(Message in, NodeHost<Config> host, NotionApi a, boolean simple) throws Exception {
    Config c = host.config();
    String id = pageId(c, in);
    JsonNode given = object(in, Support.blank(c.data()) ? DATA_PATH : c.data().strip(), "properties");
    if (given.isEmpty()) {
      throw new NodeError("There are no properties to change");
    }
    Map<String, String> types = null;
    if (!Props.allNative(given)) {
      types = Props.types(a.page(id).path("properties"));
    }
    ObjectNode body = Support.F.objectNode();
    body.set("properties", Props.toNotion(given, types, "the page " + id));
    if (a.simulating()) {
      ObjectNode p = preview(UPDATE, body, 0);
      p.put("page", id);
      return Support.write(in, c.resultPath(), p);
    }
    return Support.write(in, c.resultPath(), Props.page(a.updatePage(id, body), simple));
  }

  private Message archive(Message in, NodeHost<Config> host, NotionApi a, boolean simple) throws Exception {
    Config c = host.config();
    String id = pageId(c, in);
    ObjectNode body = Support.F.objectNode();
    body.put("archived", true);
    if (a.simulating()) {
      ObjectNode p = preview(ARCHIVE, body, 0);
      p.put("page", id);
      return Support.write(in, c.resultPath(), p);
    }
    return Support.write(in, c.resultPath(), Props.page(a.updatePage(id, body), simple));
  }

  private Message append(Message in, NodeHost<Config> host, NotionApi a) throws Exception {
    Config c = host.config();
    String id = Ids.of(Support.required(c.page(), in, "page"), "page");
    List<JsonNode> blocks = blocks(in, Support.blank(c.content()) ? BLOCKS_PATH : c.content().strip());
    if (blocks.isEmpty()) {
      throw new NodeError("There are no blocks to append");
    }
    int requests = (blocks.size() + NotionApi.PAGE - 1) / NotionApi.PAGE;
    if (a.simulating()) {
      ObjectNode p = Support.F.objectNode();
      p.put("simulated", true);
      p.put("operation", APPEND);
      p.put("page", id);
      p.put("blocks", blocks.size());
      p.put("requests", requests);
      ArrayNode shown = p.putArray("first");
      blocks.stream().limit(PREVIEW_BLOCKS).forEach(shown::add);
      host.log().info("Simulated: append of " + Support.count(blocks.size(), "block") + " in " + Support.count(requests, "request") + " to Notion, none sent");
      return Support.write(in, c.resultPath(), p);
    }
    ArrayNode made = Support.F.arrayNode();
    boolean cut = false;
    // What this node builds from the blocks and keeps of the answers is held in working memory: a lease up
    // front (waiting for room, refused in words if there is none: nothing is sent then), grown by what is kept.
    try (MemoryLease lease = host.memory().reserve(1_048_576 + sized(blocks, c) * 2, GROW_WAIT)) {
      for (int i = 0; i < blocks.size(); i += NotionApi.PAGE) {
        List<JsonNode> batch = blocks.subList(i, Math.min(blocks.size(), i + NotionApi.PAGE));
        ObjectNode body = Support.F.objectNode();
        body.putArray("children").addAll(batch);
        if (i > 0) {
          SentSoFar.keep(host, in, id, false, i, blocks.size());
        }
        try {
          // Room for what this request will keep is asked for BEFORE it is sent, so that a refusal always
          // means the request was not sent (never that one went and its words say it did not).
          growHook.accept(i);
          lease.grow(512L * batch.size(), GROW_WAIT);
        } catch (com.modcron.node.Overloaded busy) {
          throw new NodeError(
              "The server had no working memory to go on ("
                  + Why.of(busy)
                  + "): "
                  + i
                  + " of "
                  + blocks.size()
                  + " blocks were appended, and the request for blocks "
                  + (i + 1)
                  + " to "
                  + (i + batch.size())
                  + " was not sent",
              busy);
        }
        try {
          JsonNode answer = a.appendBlocks(id, body);
          for (JsonNode b : answer.path("results")) {
            if (made.size() >= MOST_KEPT) {
              cut = true;
              break;
            }
            ObjectNode kept = made.addObject(); // only what says which block it is: the answer's blocks are large
            kept.set("id", b.path("id"));
            kept.set("type", b.path("type"));
          }
        } catch (NodeError e) {
          throw failedAppend(e, blocks.size(), i, batch.size());
        }
      }
    }
    SentSoFar.forget(host, in);
    ObjectNode result = Support.F.objectNode();
    result.set("blocks", made);
    result.put("count", blocks.size());
    result.put("truncated", cut);
    return Support.write(in, c.resultPath(), result);
  }

  /** The error of a request of an append, with what was done before it and what was not. */
  private static NodeError failedAppend(NodeError e, int total, int done, int batch) {
    if (total <= NotionApi.PAGE) {
      return e; // one request: its own words say it all
    }
    boolean unsure = e instanceof NotionApi.Unsure || (e instanceof CallFailed f && f.mayHaveBeenCarriedOut());
    StringBuilder w = new StringBuilder();
    w.append(done == 0 ? "No block is known to have been appended" : done + " of " + total + " blocks were appended").append("; the request for blocks ")
        .append(done + 1).append(" to ").append(done + batch).append(" failed: ").append(e.getMessage());
    w.append(unsure ? " Those blocks may or may not have been appended." : " None of those blocks was appended.");
    if (done + batch < total) {
      w.append(" Blocks ").append(done + batch + 1).append(" to ").append(total).append(" were not tried.");
    }
    return new NodeError(w.toString(), e);
  }

  /** What a simulated create or update would send. */
  private static ObjectNode preview(String op, ObjectNode body, int blocks) {
    ObjectNode p = Support.F.objectNode();
    p.put("simulated", true);
    p.put("operation", op);
    p.set("request", body);
    if (blocks > 0) {
      p.put("blocks", blocks);
    }
    return p;
  }

  // ---------------------------------------------------------------- what the Modcron message holds

  /** The blocks at a path: one text or block, or a list of them, checked. */
  private static List<JsonNode> blocks(Message in, String path) throws NodeError {
    JsonNode v = value(in, path);
    List<JsonNode> items = new ArrayList<>();
    if (v.isArray()) {
      v.forEach(items::add);
    } else {
      items.add(v);
    }
    List<JsonNode> out = new ArrayList<>();
    int i = 0;
    for (JsonNode e : items) {
      if (e.isString()) {
        out.add(Props.paragraph(e.asString()));
      } else if (e.isObject() && e.path("type").isString() && e.has(e.path("type").asString())) {
        out.add(e);
      } else {
        throw new NodeError(
            "Item "
                + i
                + " of "
                + path
                + " must be a text or a Notion block ({\"type\": \"paragraph\", \"paragraph\": {...}}), not "
                + (e.isObject() ? "an object that is not a block" : kind(e)));
      }
      i++;
    }
    return out;
  }

  /** An object at a path. */
  private static JsonNode object(Message in, String path, String what) throws NodeError {
    JsonNode v = value(in, path);
    if (!v.isObject()) {
      throw new NodeError(path + " must be an object of " + what + ", not " + kind(v));
    }
    return v;
  }

  private static JsonNode value(Message in, String path) throws NodeError {
    JsonNode v = optional(in, path);
    if (v == null) {
      throw new NodeError("There is nothing at " + path + " in the Modcron message");
    }
    return v;
  }

  /** What is at a path, or null if nothing. */
  private static JsonNode optional(Message in, String path) throws NodeError {
    JsonNode v;
    try {
      v = Path.parse(path).read(in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path '" + path + "': " + e.getMessage(), e);
    }
    return v == null || v.isMissingNode() || v.isNull() ? null : v;
  }

  private static String kind(JsonNode v) {
    return v.isString() ? "text" : v.isNumber() ? "a number" : v.isBoolean() ? "true or false" : v.isArray() ? "a list" : v.isObject() ? "an object" : "nothing";
  }
}
