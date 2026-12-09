// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeError;
import org.junit.jupiter.api.Test;

/** Ids as people paste them. */
class IdsTest {
  static final String ID = "0123abcd-4567-89ab-cdef-0123456789ab";

  @Test
  void anIdWithOrWithoutDashesOrAnAddressGivesTheSameId() throws Exception {
    assertThat(Ids.of(ID, "page")).isEqualTo(ID);
    assertThat(Ids.of(ID.replace("-", ""), "page")).isEqualTo(ID);
    assertThat(Ids.of(" " + ID.toUpperCase() + " ", "page")).isEqualTo(ID);
    assertThat(Ids.of("https://www.notion.so/Team-tasks-" + ID.replace("-", ""), "database")).isEqualTo(ID);
    assertThat(Ids.of("https://www.notion.so/ws/" + ID.replace("-", "") + "?v=fedcba9876543210fedcba9876543210&pvs=4#x", "database")).isEqualTo(ID);
    assertThat(Ids.of("https://www.notion.so/Title-with-dashes-and-" + ID.replace("-", ""), "page")).isEqualTo(ID);
  }

  @Test
  void whatIsNotAnIdIsSaidInWords() {
    assertThatThrownBy(() -> Ids.of("", "page")).hasMessage("There is no page: give its id or its address");
    assertThatThrownBy(() -> Ids.of("tasks", "database")).hasMessageContaining("'tasks' is not a database id");
    assertThatThrownBy(() -> Ids.of("https://www.notion.so/workspace", "page")).isInstanceOf(NodeError.class);
    assertThatThrownBy(() -> Ids.of("0123abcd", "page")).isInstanceOf(NodeError.class);
  }
}
