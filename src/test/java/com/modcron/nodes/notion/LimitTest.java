// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on the smallest server (a 128 MB heap, working memory as a server sizes it),
 * three at once, Notion In reading 10,000 pages, a query refused for its size and a query within
 * it, end in a result or a refusal in words, never an exit.
 */
class LimitTest {

  @Test
  void anInBurstAndTwoQueriesAtTheirLimitAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void threeAppendsOfAboutFourMegabytesAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(AppendsAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void twoQueriesJustUnderTheCapAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoAtTheCap.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void twoQueriesOfWhatTheShareHoldsAloneAtOnceOnA128MbHeapGiveOneAndTheOtherOrWords() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoAtTheCap.class, "share");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
