// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.kit.CallFailed;
import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Sleeper;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Notion web API for one integration, through the kit's {@link KitHttp}, so the house rules
 * hold: a create, an update or an append (a POST or a PATCH) is never sent again once it may have
 * reached Notion, a 429 is waited out as Notion's Retry-After says and tried again, answers are read
 * under the node's working memory, errors are in words ({@link Words}), and the token is blanked in
 * every text. Every failure is the kit's {@code CallFailed}, whose kind says what happened. On top
 * of the kit, every call takes its turn at the integration's {@link Gate}: Notion allows about 3
 * requests a second.
 *
 * <p>Notion reads some things with a POST (querying a database, searching). They change nothing, so
 * they are tried again here after a lost answer or a 5xx, which the kit does not do for a POST; a
 * simulated node tries once.
 */
final class NotionApi implements AutoCloseable {

  /**
   * The most bytes of one answer that are read. Measured on a 512 MB server: a single answer up to
   * 75 MB was delivered 3 of 3; 60 MB leaves room for other work. The parser's working copy of a
   * long text is not counted, so a larger answer could end the server.
   */
  static final long ANSWER_STOP_BYTES = 60L * 1024 * 1024;
  /** The service's name in errors and log lines. */
  static final String SERVICE = "Notion";

  /** The most results Notion gives a page, and the most blocks one append takes. */
  static final int PAGE = 100;

  private final KitHttp http;
  private final NotionAccount settings; // what it was made from
  private final Sleeper waits; // the rate-limit Gate's wait (the kit has its own, for resends)
  private final Gate gate;

  private NotionApi(KitHttp http, NotionAccount settings, Sleeper waits, Gate gate) {
    this.http = http;
    this.settings = settings;
    this.waits = waits;
    this.gate = gate;
  }

  /**
   * The API of the integration a node names.
   *
   * @param waits the waits a stop ends: a trigger's own, or null for the host's (a processing node's)
   * @throws NodeError in words if there is no such service, no token, or an unusable one
   */
  static NotionApi of(NodeHost<?> host, String service, Sleeper waits) throws NodeError {
    return of(host, service, settings(host, service), waits, KitHttp.MAX_TRIES);
  }

  /** As above, with at most this many tries a call (1: each call is sent once, with no wait). */
  static NotionApi of(NodeHost<?> host, String service, Sleeper waits, int tries) throws NodeError {
    return of(host, service, settings(host, service), waits, tries);
  }

  /**
   * The service's settings as they are now: the server fills in its secret fields at each call, so
   * a token changed in the server's encrypted secrets file (which restarts no node) is seen here at once.
   */
  static NotionAccount settings(NodeHost<?> host, String service) throws NodeError {
    if (service == null || service.isBlank()) {
      throw new Unusable("Choose a Notion integration service");
    }
    NotionAccount a = host.service(service, NotionAccount.class);
    if (a == null) {
      throw new Unusable("There is no Notion integration service named '" + service + "'");
    }
    return a;
  }

  /** Whether this client was made from these settings. */
  boolean uses(NotionAccount now) {
    return settings.equals(now);
  }

  /**
   * This client if the service's settings are still the ones it was made from, else a new one made
   * from them (and this one closed): a token changed on a running service is used from the next
   * poll or Modcron message on, with no reset.
   */
  static NotionApi current(NotionApi now, NodeHost<?> host, String service, Sleeper waits) throws NodeError {
    NotionAccount a = settings(host, service);
    if (now != null && now.uses(a)) {
      return now;
    }
    NotionApi fresh = of(host, service, a, waits, KitHttp.MAX_TRIES);
    if (now != null) {
      now.close();
      host.log().info("The Notion integration service '" + service + "' changed: its new settings are used from now on");
    }
    return fresh;
  }

  private static NotionApi of(NodeHost<?> host, String service, NotionAccount a, Sleeper waits, int tries)
      throws NodeError {
    String token = a.token() == null ? "" : a.token().strip();
    if (token.isEmpty()) {
      throw new Unusable("The Notion integration service '" + service + "' has no integration token");
    }
    if (token.chars().anyMatch(c -> c <= ' ' || c == 127)) {
      // never the token itself, nor a part of it
      throw new Unusable(
          "The integration token of the Notion integration service '"
              + service
              + "' has a space or a control character in it: paste the token alone");
    }
    KitHttp.Builder kit;
    try {
      kit = KitHttp.of(host, a.server());
    } catch (IllegalArgumentException e) {
      throw new Unusable("The API server of the Notion integration service '" + service + "': " + e.getMessage());
    }
    kit.service(SERVICE)
        .secretHeader("Authorization", "Bearer " + token)
        .header("Notion-Version", a.version())
        .secret(token)
        .maxTries(tries)
        .errorWords(Words::of)
        .answerCap(ANSWER_STOP_BYTES);
    if (waits != null) {
      kit.waits(waits);
    }
    Sleeper turn = waits != null ? waits : host::sleep;
    return new NotionApi(kit.build(), a, turn, Gate.of(fingerprint(token)));
  }

  /** A short fingerprint of the token, to tell integrations apart without keeping the token. */
  private static String fingerprint(String token) {
    try {
      byte[] h = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
      StringBuilder b = new StringBuilder();
      for (int i = 0; i < 8; i++) {
        b.append(String.format("%02x", h[i]));
      }
      return b.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Whether the node is simulated: the client makes one try and never waits. */
  boolean simulating() {
    return http.simulating();
  }

  /** The text with the token blanked. */
  String scrub(String text) {
    return http.scrub(text);
  }

  // ---------------------------------------------------------------- calls

  /** Notion's account check: the bot user the token belongs to (needs no capability). */
  JsonNode whoami() throws NodeError {
    return call(KitRequest.get("/v1/users/me"));
  }

  /** A database, with its properties and their types. */
  JsonNode database(String id) throws NodeError {
    return call(KitRequest.get("/v1/databases/" + id));
  }

  /** A page, with its properties. */
  JsonNode page(String id) throws NodeError {
    return call(KitRequest.get("/v1/pages/" + id));
  }

  /** Makes a page (a POST, never repeated once it may have been received). */
  JsonNode createPage(ObjectNode body) throws NodeError {
    return write(KitRequest.post("/v1/pages").json(body));
  }

  /** Updates the properties given of a page (a PATCH, never repeated). */
  JsonNode updatePage(String id, ObjectNode body) throws NodeError {
    return write(KitRequest.patch("/v1/pages/" + id).json(body));
  }

  /** Appends blocks to the end of a page or block (a PATCH, never repeated). */
  JsonNode appendBlocks(String id, ObjectNode body) throws NodeError {
    return write(KitRequest.patch("/v1/blocks/" + id + "/children").json(body));
  }

  /**
   * One page of a database query, asking for fewer pages at a time when the answer is over the
   * answer cap (pages with many properties): {@code size[0]} is the page size and is halved.
   *
   * @param body the filter and sorts, without the page size and the cursor
   */
  JsonNode queryPage(String database, ObjectNode body, String cursor, int[] size, boolean holding)
      throws NodeError {
    return paged("/v1/databases/" + database + "/query", body, cursor, size, holding);
  }

  /** One page of a search, as {@link #queryPage}. */
  JsonNode searchPage(ObjectNode body, String cursor, int[] size, boolean holding) throws NodeError {
    return paged("/v1/search", body, cursor, size, holding);
  }

  private JsonNode paged(String path, ObjectNode body, String cursor, int[] size, boolean holding)
      throws NodeError {
    while (true) {
      ObjectNode b = body.deepCopy();
      b.put("page_size", size[0]);
      if (cursor != null) {
        b.put("start_cursor", cursor);
      }
      try {
        return read(path, b, holding);
      } catch (CallFailed f) {
        if (f.kind() != CallFailed.Kind.TOO_LARGE) {
          throw f;
        }
        if (size[0] <= 1) {
          throw new Unusable(
              "A single page cannot be read. " + f.getMessage() + ". Use a database with fewer or shorter properties.",
              f);
        }
        size[0] = Math.max(1, size[0] / 2);
      } catch (com.modcron.node.Overloaded busy) {
        // No working memory for a page this size now (only a read made while holding pages is refused at
        // once: two queries each holding pages and waiting for the other's would stall for the whole time
        // limit): ask for half as many.
        if (size[0] <= 1 || !holding) {
          throw busy;
        }
        size[0] = Math.max(1, size[0] / 2);
      }
    }
  }

  /**
   * A read made with a POST (a query, a search): marked read-only, so the kit sends it again after a
   * lost answer or a 502, 503 or 504, which change nothing, and an answer that cannot be read has
   * plain words. Made while the caller holds the pages it has gathered ({@code holding}), it never
   * waits for working memory ({@link KitRequest#holding()}).
   */
  private JsonNode read(String path, ObjectNode body, boolean holding) throws NodeError {
    KitRequest request = KitRequest.post(path).json(body).readOnly();
    if (holding) {
      request.holding();
    }
    return call(request);
  }

  /** A failure after a write was sent: it may or may not have been carried out (and is not repeated). */
  static final class Unsure extends NodeError {
    Unsure(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * A call that changes something. A failure to read its answer (not JSON, over the answer cap, no
   * working memory to read it) comes after the request was sent, so it is said to be of a request that
   * may or may not have been carried out, never as one to try again.
   */
  private JsonNode write(KitRequest r) throws NodeError {
    try {
      return call(r);
    } catch (CallFailed f) {
      if (f.kind() == CallFailed.Kind.NOT_JSON || f.kind() == CallFailed.Kind.TOO_LARGE) {
        throw new Unsure(f.getMessage() + "; the request was sent, so it may or may not have been carried out (it is not repeated)", f);
      }
      throw f;
    } catch (com.modcron.node.Overloaded busy) {
      throw new Unsure(
          "The server had no working memory to read Notion's answer just now (" + noAdvice(com.modcron.kit.Why.of(busy))
              + "); the request may or may not have been carried out (it is not repeated)",
          busy);
    }
  }

  /** The server's words without its advice to try again: for a write that was sent, that advice is wrong. */
  static String noAdvice(String words) {
    int at = words.indexOf(" Try again");
    return (at < 0 ? words : words.substring(0, at)).strip();
  }

  /** Takes the integration's turn, makes the call, and returns the answer's JSON. */
  private JsonNode call(KitRequest r) throws NodeError {
    try {
      gate.pass(waits);
    } catch (InterruptedException stopped) {
      throw new NodeError("Stopped while waiting for the turn at Notion's rate limit (about 3 requests a second)");
    }
    try (KitAnswer a = http.send(r)) {
      return a.json();
    } catch (CallFailed f) {
      if (f.kind() == CallFailed.Kind.THROTTLED && f.retryAfter() != null) {
        gate.hold(f.retryAfter());
      }
      throw f;
    }
  }

  @Override
  public void close() {
    http.close();
  }
}
