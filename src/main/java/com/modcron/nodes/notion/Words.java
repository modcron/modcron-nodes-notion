// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Notion's error answers in words. Notion answers {"object": "error", "status": 400, "code":
 * "validation_error", "message": "..."}; each code it gives is said here in a sentence that says
 * what to do.
 */
final class Words {
  private Words() {}

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** What Notion's error answer says: its code and message, either may be empty. */
  record Said(String code, String message) {}

  static Said said(String answer) {
    if (answer == null || !answer.strip().startsWith("{")) {
      return new Said("", "");
    }
    try {
      JsonNode e = JSON.readTree(answer);
      return new Said(e.path("code").asString(""), e.path("message").asString("").strip());
    } catch (RuntimeException notJson) {
      return new Said("", "");
    }
  }

  /**
   * The words for the kit's {@code errorWords}: "Notion answered 404 (object_not_found): there is
   * nothing with that id ...", null for an answer it has nothing to add to.
   */
  static String of(int status, String answer) {
    Said s = said(answer);
    String head = "Notion answered " + status + (s.code().isEmpty() ? "" : " (" + s.code() + ")");
    String what = what(status, s.code());
    String says =
        s.message().isEmpty() ? "" : " Notion says: " + s.message() + (s.message().endsWith(".") ? "" : ".");
    if (what == null) {
      return s.message().isEmpty() ? null : head + ": " + s.message();
    }
    return head + ": " + what + says;
  }

  private static String what(int status, String code) {
    return switch (code) {
      case "unauthorized" ->
          "the integration token was not accepted: it may be wrong or revoked. Copy the token again from"
              + " notion.so/profile/integrations and give it to the Notion integration service.";
      case "restricted_resource" ->
          "the integration is not allowed to do this. Give it the capability it needs (read content,"
              + " update content, insert content) at notion.so/profile/integrations.";
      case "object_not_found" ->
          "there is nothing with that id that the integration can see. Check the id, and share the page or"
              + " database with the integration (in Notion: its ... menu, Connections, add the integration).";
      case "validation_error" ->
          "Notion refused the content of the request: a property that is not in the database, a value of the"
              + " wrong type, a choice that is not one of the property's options, or a filter or sort it"
              + " cannot read.";
      case "invalid_json", "invalid_request_url", "invalid_request" -> "Notion could not read the request.";
      case "conflict_error" ->
          "the page was changed at the same moment as this request; the request was not carried out"
              + " (try it again if it is still wanted).";
      case "rate_limited" ->
          "more requests than the integration is allowed (about 3 a second, on average) were made.";
      case "internal_server_error",
          "service_unavailable",
          "bad_gateway",
          "gateway_timeout",
          "database_connection_unavailable" -> "Notion is having trouble; this is not a problem with the request.";
      default -> byStatus(status);
    };
  }

  private static String byStatus(int status) {
    if (status == 401) {
      return "the integration token was not accepted: it may be wrong or revoked.";
    }
    if (status == 403) {
      return "the integration is not allowed to do this: check its capabilities and what is shared with it.";
    }
    if (status == 404) {
      return "there is nothing at that address, or it is not shared with the integration.";
    }
    if (status == 413) {
      return "the request is larger than Notion takes.";
    }
    if (status == 429) {
      return "Notion asks us to slow down.";
    }
    if (status >= 500) {
      return "Notion is having trouble; this is not a problem with the request.";
    }
    return null;
  }
}
