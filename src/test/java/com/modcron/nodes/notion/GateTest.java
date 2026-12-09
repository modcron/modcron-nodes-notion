// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Notion's 3 requests a second to an integration, kept on a clock the test moves. */
class GateTest {
  final AtomicLong now = new AtomicLong(1_000_000_000_000L);
  final List<Duration> slept = new ArrayList<>();

  @BeforeEach
  void clock() {
    Gate.reset();
    Gate.clock = now::get;
  }

  @AfterEach
  void real() {
    Gate.clock = System::nanoTime;
    Gate.reset();
  }

  void pass(Gate g) throws Exception {
    g.pass(d -> {
      slept.add(d);
      now.addAndGet(d.toNanos());
    });
  }

  @Test
  void aSecondOfCallsIsThreeAtMostAndTheNextOnesWait() throws Exception {
    Gate g = Gate.of("a");
    long start = now.get();
    List<Long> at = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      pass(g);
      at.add(now.get() - start);
    }
    for (int i = 0; i + Gate.PER_SECOND < at.size(); i++) {
      assertThat(at.get(i + Gate.PER_SECOND) - at.get(i)).as("calls " + i + " to " + (i + Gate.PER_SECOND)).isGreaterThanOrEqualTo(1_000_000_000L);
    }
    assertThat(at.get(0)).isZero(); // an idle integration is not made to wait
  }

  @Test
  void integrationsAreIndependentAndAnIdleOneHasNoDebt() throws Exception {
    Gate a = Gate.of("a");
    Gate b = Gate.of("b");
    for (int i = 0; i < 4; i++) {
      pass(a);
    }
    slept.clear();
    pass(b);
    assertThat(slept).isEmpty();
    now.addAndGet(Duration.ofMinutes(1).toNanos());
    pass(a);
    assertThat(slept).isEmpty();
    assertThat(Gate.of("a")).isSameAs(a);
  }

  @Test
  void anIntegrationOnHoldAfterARetryAfterWaitsForTheWholeHold() throws Exception {
    Gate g = Gate.of("a");
    pass(g);
    slept.clear();
    g.hold(Duration.ofSeconds(7));
    pass(g);
    assertThat(slept).hasSize(1);
    assertThat(slept.getFirst()).isBetween(Duration.ofSeconds(6), Duration.ofSeconds(7));
  }
}
