// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Every error Notion gives, in words. */
class WordsTest {
  static String err(int status, String code, String message) {
    return "{\"object\":\"error\",\"status\":" + status + ",\"code\":\"" + code + "\",\"message\":\"" + message + "\"}";
  }

  @Test
  void everyCodeNotionDocumentsHasItsOwnSentence() {
    List<String[]> cases =
        List.of(
            new String[] {"401", "unauthorized", "token was not accepted"},
            new String[] {"403", "restricted_resource", "not allowed to do this"},
            new String[] {"404", "object_not_found", "share the page or database with the integration"},
            new String[] {"400", "validation_error", "refused the content of the request"},
            new String[] {"400", "invalid_json", "could not read the request"},
            new String[] {"400", "invalid_request_url", "could not read the request"},
            new String[] {"400", "invalid_request", "could not read the request"},
            new String[] {"409", "conflict_error", "changed at the same moment"},
            new String[] {"429", "rate_limited", "3 a second"},
            new String[] {"500", "internal_server_error", "Notion is having trouble"},
            new String[] {"502", "bad_gateway", "Notion is having trouble"},
            new String[] {"503", "service_unavailable", "Notion is having trouble"},
            new String[] {"504", "gateway_timeout", "Notion is having trouble"},
            new String[] {"503", "database_connection_unavailable", "Notion is having trouble"});
    for (String[] c : cases) {
      String w = Words.of(Integer.parseInt(c[0]), err(Integer.parseInt(c[0]), c[1], "Notion's own text."));
      assertThat(w).as(c[1]).startsWith("Notion answered " + c[0] + " (" + c[1] + "): ").contains(c[2]).contains("Notion says: Notion's own text.");
    }
  }

  @Test
  void theOtherShapesAndCodesAreStillSaid() {
    assertThat(Words.of(422, err(422, "something_new", "A new rule."))).isEqualTo("Notion answered 422 (something_new): A new rule.");
    assertThat(Words.of(401, "")).contains("token was not accepted");
    assertThat(Words.of(504, "<html>gateway</html>")).contains("Notion is having trouble");
    assertThat(Words.of(418, "")).isNull(); // the kit's own words
  }

  @Test
  void aSentWritesWordsNeverAdviseTryingAgain() {
    assertThat(NotionApi.noAdvice("a asked for 1 MiB of working memory; 2 MiB is held by b. Try again when they finish, or give the server more memory."))
        .isEqualTo("a asked for 1 MiB of working memory; 2 MiB is held by b.");
    assertThat(NotionApi.noAdvice("plain")).isEqualTo("plain");
  }
}
