// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

/** Help texts the Notion node types share. */
final class Help {
  private Help() {}

  static final String ACCOUNT =
      "The Notion integration to act as. Create a Notion integration service under Services: it holds"
          + " the integration token. Nodes hold no token. The integration sees only the pages and databases"
          + " shared with it (in Notion: the page or database, Connections, add the integration).";

  static final String DATABASE =
      "The Notion database: its id (32 letters and digits, with or without dashes) or the address of the"
          + " database as Notion shows it (the id is read from the end of the address). The database must"
          + " be shared with the integration.";

  static final String VALUES =
      "How a page's properties are given. simple values: each property as a plain value (a title or text"
          + " as text, a number, true or false, a choice as its name, a list of names for several choices,"
          + " a date as its start, a relation as a list of page ids ...). as Notion gives them: exactly as"
          + " the Notion API has them, with each value in its type's own object.";

  static final String FILTER =
      "Optional. A Notion filter object, as the Notion API takes it, such as"
          + " {\"property\": \"Status\", \"status\": {\"equals\": \"Done\"}} or an and / or of them.";

  static final String NOT_TRIED =
      " Not yet tried against the real Notion: its tests run against a stand-in.";
}
