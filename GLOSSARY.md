# Glossary

The words the Notion plugin uses in its code, help texts, errors and docs. Modcron's own words (node, trigger, flow,
service, alarm, simulated, working memory) mean what the Modcron Node API says they mean. The plugin kit's words (saved
place, outage, refused sign-in, operator must change something, no resend once sent, answer cap, try) mean what the [plugin kit's
glossary](https://github.com/modcron/modcron-plugin-kit/blob/main/GLOSSARY.md) says.

**Archive** — Moving a page to the trash (`archived: true`). Notion has no way to delete a page through its API. _Avoid_:
delete, remove.

**Block** — A piece of a page's content: a paragraph, a heading, a list item, a to-do ... `{object: "block", type, <type>: {...}}`.
A text given to *append blocks* becomes a paragraph block. _Avoid_: element, content item.

**Change** — What Notion In says about a page it sends: `created` (a page it had not sent, made inside the window) or
`updated` (any other), in the message's `change`. _Avoid_: event, kind.

**Database** — A Notion database: a set of pages that share properties, with an id (32 letters and digits) and a title. A
node names it by its id or by its address. _Avoid_: table, collection, data source.

**Fingerprint** — A short hash of a page's properties (formulas and rollups left out), kept in the saved place so that a
page edited twice inside one minute is told apart from a page not edited. _Avoid_: checksum, version.

**Integration** — A Notion integration service (`notion-account`): its token, the API server it is reached through and the
API version. Nodes name the service and hold no token. It sees only what was shared with it. _Avoid_: account, connection,
login, bot.

**Page** — A page of a database (or any Notion page): `{object, id, url, title, created_time, last_edited_time, archived,
parent, properties}`. _Avoid_: record, row, entry, item.

**Place (Notion In)** — The saved place: a window, not one time. `from` is the start of the window (nothing older is ever
sent) and `seen` lists the pages already sent whose edit lies inside it, with the time and the fingerprint sent. It reaches
2 minutes back from the newest edit sent (Notion gives times to the minute, and shows an edit a little late) and holds at
most 1,000 pages. It belongs to one database (its scope); a place of another is not used. _Avoid_: cursor (Notion's word for
a page's token only), offset.

**Properties as** — The node's setting for how a page's properties are given: *simple values* (a title as text, a choice as
its name ...) or *as Notion gives them* (each value in the object of its type). Values given to create or update may be
either, property by property. _Avoid_: format, mode.

**Property** — A column of a database, with a name and a type (title, rich text, number, checkbox, select, status ...). A
page has a value for each. A name must match exactly. _Avoid_: field, column.

**Rate limit** — Notion's average of 3 requests a second to one integration, whoever makes them. The nodes keep to it
before Notion has to say so (a turn every 350 ms per integration, shared by all the nodes of the server). Past it Notion
answers 429 with Retry-After, which is waited out and said. _Avoid_: throttle (alone), quota.
