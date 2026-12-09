// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.kit.Sleeper;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Notion's rate limit, kept before it is hit: an integration is allowed an average of 3 requests a
 * second, so every call made with one integration's token goes through that integration's gate,
 * which hands out a turn every 350 ms. The nodes of one server share the gates (they are the same
 * server's calls with the same integration), whatever the names of their services. Past the limit
 * Notion answers 429 with Retry-After; a 429 that reaches a node as a failure (one asking for a
 * longer wait than a call waits) puts the gate on hold for that long, so the others do not walk into
 * it.
 */
final class Gate {
  /** Notion's average: requests a second to one integration. */
  static final int PER_SECOND = 3;

  /** The time between two turns: a little over a third of a second. */
  static final long SPACING_NANOS = 350_000_000L;

  private static final Map<String, Gate> GATES = new ConcurrentHashMap<>();

  /** The most gates kept; idle ones are dropped past this. */
  private static final int MOST_GATES = 1000;

  static volatile LongSupplier clock = System::nanoTime;

  private long nextTurn; // guarded by this
  private long lastUsed; // guarded by this
  private boolean fresh = true;

  /** The gate of an integration (by a fingerprint of its token, never the token). */
  static Gate of(String integration) {
    if (GATES.size() > MOST_GATES) {
      long now = clock.getAsLong();
      GATES.values().removeIf(g -> g.idle(now));
    }
    return GATES.computeIfAbsent(integration, b -> new Gate());
  }

  private synchronized boolean idle(long now) {
    return !fresh && now - lastUsed > Duration.ofMinutes(5).toNanos() && nextTurn - now < 0;
  }

  /** Waits for this integration's turn: at most 3 turns a second, no matter how many ask at once. */
  void pass(Sleeper waits) throws InterruptedException {
    long wait;
    synchronized (this) {
      long now = clock.getAsLong();
      if (fresh || nextTurn - now < 0) {
        nextTurn = now; // idle: this turn is now
        fresh = false;
      }
      wait = nextTurn - now;
      nextTurn += SPACING_NANOS;
      lastUsed = now;
    }
    if (wait > 0) {
      waits.sleep(Duration.ofNanos(wait));
    }
  }

  /** Notion said to wait this long: no turn before then, for every node using the integration. */
  synchronized void hold(Duration time) {
    long now = clock.getAsLong();
    nextTurn = Math.max(nextTurn, now + time.toNanos());
    fresh = false;
  }

  /** Forgets every gate: for tests. */
  static void reset() {
    GATES.clear();
  }
}
