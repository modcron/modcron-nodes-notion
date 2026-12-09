// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.node.NodeError;
import java.util.regex.Pattern;

/** Notion ids: 32 hex digits, with or without dashes, or the address of a page or database. */
final class Ids {
  private Ids() {}

  private static final Pattern DASHED =
      Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
  private static final Pattern PLAIN = Pattern.compile("[0-9a-fA-F]{32}");

  /**
   * An id in Notion's dashed form, from an id (with or without dashes) or from the address of a page
   * or database (its id is the last 32 digits of its path).
   *
   * @param what "page", "database" or "block": names it in the error
   */
  static String of(String given, String what) throws NodeError {
    String s = given == null ? "" : given.strip();
    if (s.isEmpty()) {
      throw new NodeError("There is no " + what + ": give its id or its address");
    }
    if (DASHED.matcher(s).matches()) {
      return s.toLowerCase();
    }
    if (PLAIN.matcher(s).matches()) {
      return dash(s.toLowerCase());
    }
    if (s.startsWith("http://") || s.startsWith("https://")) {
      String path = s.replaceFirst("^https?://[^/]*", "");
      int cut = path.indexOf('?');
      if (cut >= 0) {
        path = path.substring(0, cut);
      }
      cut = path.indexOf('#');
      if (cut >= 0) {
        path = path.substring(0, cut);
      }
      String last = path.substring(path.lastIndexOf('/') + 1);
      String bare = last.replace("-", "");
      if (bare.length() >= 32 && PLAIN.matcher(bare.substring(bare.length() - 32)).matches()) {
        return dash(bare.substring(bare.length() - 32).toLowerCase());
      }
    }
    throw new NodeError(
        "'"
            + Support.cut(s, 60)
            + "' is not a "
            + what
            + " id (32 letters and digits, with or without dashes) nor the address of a Notion page or database");
  }

  private static String dash(String h) {
    return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-" + h.substring(16, 20) + "-" + h.substring(20);
  }
}
