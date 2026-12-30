// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.LogQuery;
import com.modcron.engine.ShutdownMode;
import com.modcron.engine.configuration.Connection;
import com.modcron.engine.configuration.EngineSettings;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import com.modcron.engine.spi.InMemoryConfigurationRepository;
import com.modcron.engine.spi.InMemoryContextRepository;
import com.modcron.engine.spi.InMemoryInboxRepository;
import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.WaitCancelled;
import com.modcron.node.Triggerable;
import com.modcron.testing.NodeHarness;
import com.modcron.testing.TestServices;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Guards against blocks sent to Notion twice: a stop or a deploy that falls in the node's wait
 * between two requests puts the message back into the inbox, and the node, handling it again from
 * the start, once made the page a second time and appended the first blocks again.
 */
class StoppedBetweenRequestsTest {
  private static final Map<String, BlockingQueue<Message>> SEEN = new ConcurrentHashMap<>();

  /** The host of the node's latest handler. */
  private static volatile NodeHost<?> latestHost;

  /** The threads the node's handlers run on. */
  private static final Set<Thread> HANDLERS = ConcurrentHashMap.newKeySet();

  private static BlockingQueue<Message> seen(String node) {
    return SEEN.computeIfAbsent(node, k -> new LinkedBlockingQueue<>());
  }

  /** The node as it is; says which thread handles a message. */
  @NodeType(id = "notion-cut", name = "Notion", category = "notion")
  public static class Cut extends Notion {
    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
      HANDLERS.add(Thread.currentThread());
      latestHost = host;
      return super.onMessage(in, host);
    }
  }

  @NodeType(id = "t-manual", name = "Manual")
  public static class Manual implements TriggerNode<Manual.Config>, Triggerable<Manual.Config> {
    public record Config(String note) {}

    @Override
    public void start(TriggerHost<Config> host) {}

    @Override
    public void trigger(TriggerHost<Config> host, JsonNode payload) {
      host.emit("out", host.newMessage(payload));
    }
  }

  @NodeType(id = "t-collect", name = "Collect", outputs = {})
  public static class Collect implements ProcessNode<Collect.Config> {
    public record Config(String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      seen(host.node().id()).add(in);
      return Outputs.none();
    }
  }

  /** A clock a test moves by hand. */
  private static final class HandClock extends Clock {
    private volatile Instant now = Instant.parse("2026-01-05T10:00:00Z");

    void pass(Duration d) {
      now = now.plus(d);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  private final InMemoryConfigurationRepository configurations = new InMemoryConfigurationRepository();
  private final InMemoryInboxRepository inboxes = new InMemoryInboxRepository();
  private final InMemoryContextRepository contexts = new InMemoryContextRepository();
  private final HandClock clock = new HandClock();
  private FakeNotion notion;
  private TestServices services;
  private Engine engine;

  @BeforeEach
  void up() throws Exception {
    SEEN.clear();
    HANDLERS.clear();
    Gate.reset();
    notion = FakeNotion.start();
    notion.enforceRate = false;
    notion.db(FakeNotion.DB, "Tasks", "Name", "title");
    services = new TestServices().service("acct", notion.account());
    engine = server();
    services.putInto(engine);
  }

  @AfterEach
  void down() {
    // not close(): it would drain, and a message a test leaves waiting holds that up for a minute
    engine.shutdown(ShutdownMode.SOFT, Duration.ZERO);
    notion.close();
  }

  private Engine server() {
    Engine e =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(Cut.class, Manual.class, Collect.class, NotionAccount.class)
            .configurationRepository(configurations)
            .inboxRepository(inboxes)
            .contextRepository(contexts)
            .serviceCredentials(services.credentials())
            .clock(clock)
            .build();
    e.start();
    return e;
  }

  private static Node node(String id, String type, String config) {
    return new Node(id, null, id, type, FakeNotion.JSON.readTree(config.replace('\'', '"')), null, null);
  }

  private static Connection wire(String from, String output, String to) {
    return new Connection(from + "-" + output, new Connection.From(from, output), new Connection.To(to));
  }

  private void deploy(String config) {
    deploy(config, 1, "err");
  }

  /** @param errorsTo the node the error output goes to: "err", or "p" for a loop that tries again */
  private void deploy(String config, int workers, String errorsTo) {
    EngineSettings settings =
        new EngineSettings(null, 1, null, null, null, workers, null, null, null, null);
    String namespace = engine.configure().draft().configuration().namespaces().getFirst().id();
    engine
        .configure()
        .putFlow(
            new Flow(
                "f", namespace, "f", "",
                List.of(
                    node("m", "t-manual", "{}"),
                    new Node("p", null, "p", "notion-cut", node("p", "notion-cut", config).config(), settings, null),
                    node("got", "t-collect", "{}"),
                    node("err", "t-collect", "{}")),
                List.of(wire("m", "out", "p"), wire("p", "out", "got"), wire("p", "error", errorsTo)),
                List.of()));
    engine.configure().deploy("test");
  }

  private void send() {
    send(BLOCKS);
  }

  private void send(String blocks) {
    String namespace = engine.configure().draft().configuration().namespaces().getFirst().id();
    engine.operate().trigger(namespace, "m", FakeNotion.JSON.readTree("{\"properties\":{\"Name\":{\"title\":[{\"text\":{\"content\":\"T\"}}]}},\"blocks\":" + blocks + "}"), null, null);
  }

  /** Until a handler is in the engine's wait after a 429: a cut before it is another case. */
  private void awaitTheWait() throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < end) {
      boolean told =
          engine.operate().log(new LogQuery(null, null, null, "p", null, 100, null)).stream()
              .anyMatch(l -> l.text().contains("then trying again"));
      if (told
          && HANDLERS.stream()
              .map(Thread::getState)
              .anyMatch(t -> t == Thread.State.WAITING || t == Thread.State.TIMED_WAITING)) {
        return;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("The node never waited; error output: " + seen("err"));
  }

  private void stopAndStart() {
    engine.shutdown(ShutdownMode.SOFT, Duration.ZERO);
    engine = server();
  }

  private Map<String, JsonNode> kept() {
    return engine.operate().context(Context.Level.NODE, "p");
  }

  private static final String PAGE = "33333333-3333-4333-8333-333333333333";

  /** 250 blocks: three requests. */
  private static final String BLOCKS = blocks(250);

  private static String blocks(int n) {
    return IntStream.range(0, n).mapToObj(i -> "\"b" + i + "\"").collect(Collectors.joining(",", "[", "]"));
  }

  private static final String CREATE =
      "{'account':'acct','operation':'create page','database':'" + FakeNotion.DB + "','content':'payload.blocks'}";
  private static final String APPEND =
      "{'account':'acct','operation':'append blocks','page':'" + PAGE + "'}";

  /** The first two requests are done, the third is told to wait for 50 s. */
  private void thirdRequestWaits() {
    ObjectNode done = FakeNotion.F.objectNode();
    done.put("object", "page").put("id", PAGE).putArray("results");
    notion.failNext(
        FakeNotion.Reply.json(200, done), FakeNotion.Reply.json(200, done), FakeNotion.Reply.rateLimit(50));
  }

  /** The requests that change something, as they arrived. */
  private int changes() {
    return notion.requests("POST").size() + notion.requests("PATCH").size();
  }

  @ParameterizedTest(name = "{0}, cut by a {1}")
  @CsvSource({"create,deploy", "create,stop", "append,deploy", "append,stop"})
  void blocksSentInPartAreNotSentAgainAndTheErrorSaysWhichWere(String operation, String cut)
      throws Exception {
    boolean create = operation.equals("create");
    String config = create ? CREATE : APPEND;
    deploy(config);
    thirdRequestWaits();
    send();
    awaitTheWait();
    assertThat(changes()).isEqualTo(3);

    if (cut.equals("deploy")) {
      deploy(config.replace("}", ",'resultPath':'payload.other'}"));
    } else {
      stopAndStart();
    }

    Message err = seen("err").poll(30, TimeUnit.SECONDS);
    assertThat(err).as("the message leaves by the error output; sent on: " + seen("got")).isNotNull();
    assertThat(err.error().what())
        .isEqualTo(
            "The node was stopped or changed, or it crashed, while it sent the blocks: "
                + (create
                    ? "the page " + PAGE + " was made with its properties and the first 200 of 250 blocks"
                    : "200 of 250 blocks were appended to the page " + PAGE)
                + ". Blocks 201 to 250 were not sent, and nothing was sent again. If the server was "
                  + "killed or the node crashed, more may have been sent than counted: look at the page "
                  + "first. To complete the page, append only those blocks");
    assertThat(changes()).as("nothing was sent again").isEqualTo(3);
    assertThat(seen("got")).isEmpty();
    assertThat(kept()).isEmpty();
  }

  @Test
  void oneBlockLeftIsSaidAsOne() throws Exception {
    deploy(APPEND);
    notion.failNext(
        FakeNotion.Reply.json(200, FakeNotion.F.objectNode().put("object", "list")), FakeNotion.Reply.rateLimit(50));
    send(blocks(101));
    awaitTheWait();
    stopAndStart();
    Message err = seen("err").poll(30, TimeUnit.SECONDS);
    assertThat(err).isNotNull();
    assertThat(err.error().what())
        .endsWith(
            "100 of 101 blocks were appended to the page " + PAGE + ". Block 101 was not sent, and nothing was sent again. If the server was killed or the node crashed, more may have been sent than counted: look at the page first. To complete the page, append only that block");
  }

  @Test
  void aCrashBetweenTwoRequestsThatTheEngineRetriesSendsNothingAgain() throws Exception {
    java.util.function.LongSupplier clock = Gate.clock;
    AtomicInteger crashes = new AtomicInteger();
    // the gate is asked for its turn before each request: the third one's crashes the node, once
    Gate.clock =
        () -> {
          if (changes() == 2 && crashes.getAndIncrement() == 0) {
            throw new IllegalStateException("a crash between two requests");
          }
          return clock.getAsLong();
        };
    try {
      deploy(APPEND.replace(PAGE, page()));
      send();
      Message err = seen("err").poll(30, TimeUnit.SECONDS);
      assertThat(err).as("sent on: " + seen("got")).isNotNull();
      assertThat(crashes.get()).as("the crash, and nothing asked for a turn after it").isEqualTo(1);
      assertThat(err.error().what()).contains("or it crashed").contains("200 of 250 blocks were appended").contains("look at the page first");
      assertThat(changes()).as("nothing was sent again").isEqualTo(2);
      assertThat(kept()).isEmpty();
    } finally {
      Gate.clock = clock;
    }
  }

  /** Asks the engine, on the handler's own thread, until it refuses as the node is being stopped. */
  private static void untilTheStopHasBegun() {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < end) {
      try {
        latestHost.take("no such message");
        Thread.sleep(5);
      } catch (WaitCancelled stopping) {
        return;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  @Test
  void aStopThatCameBeforeTheWaitSendsNothingAgainAndTheNodeLogSaysHowMuchWasSent() throws Exception {
    java.util.function.LongSupplier clock = Gate.clock;
    AtomicInteger stops = new AtomicInteger();
    AtomicReference<Thread> stop = new AtomicReference<>();
    // as if the stop had come during the second request: it has begun when the third asks for its turn
    Gate.clock =
        () -> {
          if (changes() != 2 || stops.getAndIncrement() > 0) {
            return clock.getAsLong();
          }
          stop.set(Thread.ofVirtual().start(() -> deploy(APPEND.replace("}", ",'resultPath':'payload.other'}"))));
          untilTheStopHasBegun();
          return clock.getAsLong() - TimeUnit.SECONDS.toNanos(20); // the turn is yet to come: the node waits
        };
    try {
      deploy(APPEND.replace(PAGE, page()));
      send();
      Message err = seen("err").poll(30, TimeUnit.SECONDS);
      assertThat(err).as("sent on: " + seen("got")).isNotNull();
      stop.get().join();
      assertThat(changes()).as("nothing was sent again").isEqualTo(2);
      assertThat(engine.operate().log(new LogQuery(null, null, null, "p", null, 100, null)))
          .anyMatch(l -> l.text().contains("200 of 250 blocks were appended") && l.text().endsWith(" so far"));
    } finally {
      Gate.clock = clock;
    }
  }

  @Test
  void aFirstRequestThatWaitsIsMadeAfterAStopAsNothingWasSent() throws Exception {
    deploy(APPEND.replace(PAGE, page()));
    notion.failNext(FakeNotion.Reply.rateLimit(50));
    send();
    awaitTheWait();
    stopAndStart();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("error output: " + seen("err")).isNotNull();
    assertThat(notion.requests("PATCH")).as("the refused one and the three").hasSize(4);
  }

  @Test
  void aMessageALoopSendsBackAfterAResetIsSentAgainFromTheStart() throws Exception {
    // a reset leaves what was sent kept; the loop's delivery has a new id, so it is not taken for the cut one
    deploy(APPEND.replace(PAGE, page()), 1, "p");
    thirdRequestWaits();
    send();
    awaitTheWait();
    engine.operate().perform("test", "p", "reset", null);
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(notion.requests("PATCH")).as("three more, as the loop asked").hasSize(6);
  }

  @Test
  void theEndOfOneMessageLeavesWhatIsKeptOfAnother() throws Exception {
    deploy(APPEND.replace(PAGE, page()), 2, "err");
    thirdRequestWaits();
    send();
    awaitTheWait();
    Gate.reset(); // the 429 holds every node of the integration: not what this test is about
    send();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("the second message").isNotNull();
    assertThat(kept()).as("the first still waits").hasSize(1);
  }

  @Test
  void whatWasSentIsStillKnownAfterAStopOfMoreThanTheTimeItIsKept() throws Exception {
    deploy(APPEND);
    thirdRequestWaits();
    send();
    awaitTheWait();
    clock.pass(SentSoFar.KEPT.plusDays(1));
    stopAndStart();
    assertThat(seen("err").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(changes()).isEqualTo(3);
  }

  @Test
  void whatIsKeptOfAMessageThatNeverCameBackIsLetGoAfterTheTimeItIsKept() throws Exception {
    deploy(APPEND.replace(PAGE, page()));
    thirdRequestWaits();
    send();
    awaitTheWait();
    engine.operate().perform("test", "p", "reset", null); // the message leaves by the error output
    assertThat(seen("err").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(kept()).hasSize(1);
    clock.pass(SentSoFar.KEPT.plusDays(1));
    send();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(kept()).isEmpty();
  }

  @Test
  void aRequestThatFailsLeavesNothingKept() {
    try (NodeHarness h = Rig.node(notion, Map.of("operation", "append blocks", "page", PAGE)).start()) {
      ObjectNode done = FakeNotion.F.objectNode();
      done.put("object", "list").putArray("results");
      notion.failNext(
          FakeNotion.Reply.json(200, done), FakeNotion.Reply.error(400, "validation_error", "Bad block."));
      h.send("{\"blocks\":" + BLOCKS + "}");
      assertThat(h.nextError().error().what()).startsWith("100 of 250 blocks were appended");
      assertThat(h.context(Context.Level.NODE)).isEmpty();
    }
  }

  @Test
  void aFullContextIsSaidAndAllBlocksAreSentAllTheSame() {
    try (NodeHarness h =
        Rig.node(notion, Map.of("operation", "append blocks", "page", page())).contextBytes(1).start()) {
      h.send("{\"blocks\":" + BLOCKS + "}");
      assertThat(h.next("out").payload().path("notion").path("count").asInt()).isEqualTo(250);
      assertThat(h.log()).anyMatch(l -> l.contains("could not be remembered"));
      assertThat(notion.requests("PATCH")).hasSize(3);
    }
  }

  /** The id of a page the stand-in has. */
  private String page() {
    return notion.add(notion.dbs.get(FakeNotion.DB), "Name", "page").id;
  }
}
