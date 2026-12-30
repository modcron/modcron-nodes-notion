// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;

/**
 * A Notion integration: its token, the API server it is reached through and the API version asked
 * for. Every Notion node names one; nodes hold no token.
 */
@ServiceType(
    id = "notion-account",
    name = "Notion integration",
    description =
        "A Notion integration, reached with its integration token (made at notion.so/profile/integrations)."
            + " The Notion nodes act as the integration, on the pages and databases that were shared with it:"
            + " in Notion, open the page or database, choose Connections and add the integration. Give the"
            + " integration the capabilities read content (to query and get), insert content (to create and"
            + " append) and update content (to update).",
    icon = "brand-notion")
public record NotionAccount(
    @Field(
            label = "Integration token",
            kind = FieldKind.SECRET,
            required = true,
            help =
                "The integration's internal token (it starts with ntn_ or secret_). Make an integration at"
                    + " notion.so/profile/integrations and copy its token. Kept in the server's encrypted secrets file; never"
                    + " shown again, never written to a log line, an error or a Modcron message. A new token"
                    + " is used from the next poll or Modcron message on, with no reset (also by a trigger that had ended its polling because the old one was refused).")
        String token,
    @Field(
            label = "API server",
            defaultValue = "\"" + NotionAccount.NOTION + "\"",
            help =
                "Where the Notion web API is: Notion's own, " + NotionAccount.NOTION
                    + ", unless a gateway or a compatible server stands in front of it. Put no token in it:"
                    + " it has its own field.")
        String apiServer,
    @Field(
            label = "API version",
            defaultValue = "\"" + NotionAccount.VERSION + "\"",
            help =
                "The Notion-Version the calls ask for, " + NotionAccount.VERSION + " unless you know you need"
                    + " another: the nodes are written for the shapes of that version.")
        String apiVersion) {

  /** Notion's own API server. */
  public static final String NOTION = "https://api.notion.com";

  /** The API version the nodes are written for. */
  public static final String VERSION = "2022-06-28";

  /** The API server, Notion's own when none is set. */
  public String server() {
    return apiServer == null || apiServer.isBlank() ? NOTION : apiServer.strip();
  }

  /** The API version, the default when none is set. */
  public String version() {
    return apiVersion == null || apiVersion.isBlank() ? VERSION : apiVersion.strip();
  }

  /** Without the token: for anything printed. */
  @Override
  public String toString() {
    return "NotionAccount[apiServer=" + server() + ", apiVersion=" + version() + "]";
  }
}
