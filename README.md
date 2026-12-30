# modcron-nodes-notion

Notion nodes for [Modcron](https://github.com/modcron): **Notion In** (the new and edited pages of a database) and **Notion** (query a database, get, create, update and archive a page, append blocks, search). Plugin id `modcron-nodes-notion`. The words the plugin uses are in [GLOSSARY.md](GLOSSARY.md), and the decisions behind its less obvious rules are in [docs/adr/](docs/adr/).

| Node type | Name | What it is |
|---|---|---|
| `notion-in` | Notion In | a trigger: one Modcron message per page that is new or has been edited |
| `notion` | Notion | one operation on pages or databases per Modcron message |
| `notion-account` | Notion integration | the service: an integration token |

**Status: beta.** The plugin has **not yet been tried against the real Notion**. Its tests run against a stand-in for the Notion web API (a local server answering with the shapes Notion documents), and `api.notion.com` is never called by them. Try it with a workspace of your own and tell us what you find.

## How it is built

- **On the plugin kit.** Every call goes through [modcron-plugin-kit](https://github.com/modcron/modcron-plugin-kit)'s `KitHttp` (proxy, trust, timeouts, answer caps, secrets blanked, **no resend once sent**), and Notion In is a kit `PollingTrigger` (saved place, outage / refused sign-in / stuck handling, alarms). The kit is shaded into the jar and relocated under `com.modcron.nodes.notion.kit`. No other library is bundled: the Node API and Jackson come from the server.
- **Needs Node API 0.7** (`host.httpClient`, `host.simulating()`, `host.memory()` with a waiting `grow`).
- **Build:** Java 26 or newer, Maven, the Node API and the plugin kit in your local Maven repository (`mvn install` in a checkout of each). `mvn verify` runs the tests, which need Modcron's engine and test harness (not public yet).

## The integration (`notion-account`)

Make an **internal integration** at [notion.so/profile/integrations](https://www.notion.so/profile/integrations) and give it the capabilities it needs (*read content* to query and get, *insert content* to create and append, *update content* to update and archive). **Share each page or database with it** (in Notion: the page or database, `...` menu, *Connections*, add the integration): an integration sees only what was shared with it, and a database that is not shared answers "object_not_found". Under Services create a **Notion integration** service and pick it in each node's *Integration* field. Nodes hold no token.

| Field | Meaning |
|---|---|
| Integration token | `ntn_…` or `secret_…`. A secret field: kept in the server's encrypted secrets file, never shown again, never in a log line, an error, an alarm or a Modcron message. A new token is used from the next poll or Modcron message on, with no reset (also by a trigger that had ended its polling because the old one was refused). |
| API server | `https://api.notion.com` unless something stands in front of it |
| API version | the `Notion-Version` the calls ask for, `2022-06-28` |

Each node checks the token with Notion's own "who am I" when it starts. A refused token raises the node's alarm.

## Notion In

One Modcron message per page that is **new or edited**, found by polling (Notion cannot call a server that cannot be reached from outside).

| Field | Meaning |
|---|---|
| Database | its id (with or without dashes) or its address as Notion shows it |
| Send | `new and edited` (default), `new`, `edited` |
| Start | `from now on` (default: nothing that is already there is sent) or `every page first` (each page there is, oldest edit first, as new) |
| Filter | optional Notion filter object, such as `{"property": "Status", "status": {"equals": "Open"}}` |
| Properties as | `simple values` (default) or `as Notion gives them` |
| Check every (seconds) | 5 to 86,400, default 60 |

```json
{ "id": "0123abcd-4567-89ab-cdef-0123456789ab", "url": "https://www.notion.so/…", "title": "write the report",
  "change": "updated", "created_time": "2026-12-08T10:00:00.000Z", "last_edited_time": "2026-12-08T10:03:00.000Z",
  "database": "11111111-1111-4111-8111-111111111111",
  "properties": { "Name": "write the report", "Status": "Open", "Hours": 3, "Tags": ["a", "b"], "Due": "2026-12-31" } }
```

- **An edit is sent once, and none is skipped**, also across a restart or an upgrade. Notion gives a page's last edit **to the minute**, so the saved place is a *window* of the last 2 minutes of edits with the pages sent inside it, each with its time and a **fingerprint of its properties**: pages that share a minute are all sent, a page edited again inside the minute it was sent is sent again, and an edit Notion shows a little late (up to 2 minutes after the time it carries) is still sent. A formula or rollup that changes with no edit is not an edit. An edit of a page's *content* (its blocks) that changes no property is seen when it moves the minute, not for a second such edit inside the same minute. The place is saved only after the Modcron messages of a page were sent. ([ADR 0001](docs/adr/0001-notion-in-reads-a-window-of-edits.md))
- **Paging.** Every poll asks from the saved place and keeps no cursor of Notion's between polls. Within a poll, pages are followed by asking again from the time the last page ended at; only a page of results that all share one time is followed with Notion's cursor. A first start "from now on" reads back until the window below the newest edit is covered.
- **Cost.** A quiet database costs one request a poll. Each poll re-reads the last 2 minutes of edits before the news.
- A page made and edited between two polls is `created`.
- If the database is changed, the node reads as on a first run.
- A trigger has no error output, so it says what is wrong in the node's alarm. While Notion cannot be reached or answers "not now", it keeps trying: at most a minute after the last try, or at most 15 minutes for "not now". When Notion refuses what the node asks for (403, 404, a database that is not shared with the integration, say) or a setting cannot be used, it keeps trying at most every 5 minutes until that is put right. A longer interval of the node wins over these times. Only a refused token (401) can make it end its polling. While the same token is refused it tries less often, and after at least 5 refused sign-ins over a time that grows with the node's interval (about 22 minutes at 60 seconds) it ends its polling, with its alarm raised, because trying again can do harm. With an interval of 150 seconds or more it does not end its polling at all: it tries at each interval. The node still shows as Enabled when it has ended its polling. Put the token right: the node sees the change at its next look and goes on by itself, with no reset. A reset of the node, a deploy that changes it, an enable, a server restart or an update of the plugin starts it again too: while the token is still refused, it counts from the start. Triggered by hand, it looks at once.

## Notion (operations)

| Operation | What it does |
|---|---|
| query database | the pages of a database, filtered by *Filter* (or *Filter from*, a path in the Modcron message), *Sort*ed; follows Notion's pages (100 a page) up to *Most results* (default 100, at most 10,000). Result: `{pages, count, truncated}`; `truncated` is `true` only when *Most results* was reached and Notion had more. A result over about 3 MB is refused in words, never cut. The pages are held as parsed data while they are gathered, about 12 times their text, and the node asks the server for that much working memory as it goes. On a 128 MB server (16 MB of working memory) about 1.2 MB of pages fits for one query alone, and about 0.7 MB beside another node at work: a bigger result is refused in words by the working memory before the 3 MB cap is reached, and two big queries at once may not both fit (the second waits for room, and is refused in words if none comes), never an exit. A query that already holds pages never waits for room to read the next page: it asks for fewer pages per request, and if even one has no room it is refused in words saying how much it holds. A bigger server holds more, up to the cap. |
| get page | one page by *Page* (default `{{payload.id}}`), as an id or an address |
| create page | a page in *Database*, from the properties at *Properties from* (default `payload.properties`) and, if *Blocks from* is set, its content (the first 100 blocks with the page, the rest appended 100 at a time) |
| update page | only the properties given are changed |
| archive page | moves the page to the trash |
| append blocks | the texts and blocks at *Blocks from* (default `payload.blocks`), added to the end of the page, 100 to a request. Result: `{blocks, count, truncated}`: `count` is how many were appended, `blocks` the id and type of each (up to 10,000). The node holds working memory for about twice the blocks and is refused in words, with nothing sent, if the server has none; the blocks of one Modcron message may not come to more than *Largest input* (default 4 MB, at most 64), and the check of the node warns when that is more than the server can hold. |
| search | pages and databases shared with the integration whose title contains *Search for*, as *Look for* says, in *Order*; follows pages like a query. Result: `{results, count, truncated}` |

- **Properties.** Give a value as a **simple value** and the node makes it into Notion's form by the property's type (it looks at the database, or at the page when updating, once): a title or text as text, a number as a number (or numeric text), a checkbox as `true`/`false`, a select or status as the option's name, a multi-select as a list of names, a date as text (`2026-12-31`, or with a time) or `{start, end, time_zone}`, a url, email or phone number as text, a relation as a list of page ids, people as a list of user ids, files as a list of addresses (or `{name, url}`). An empty value (`null`, `""`, `[]`) clears the property (a status cannot be cleared). A value already in **Notion's own form** (`{"select": {"name": "Open"}}`) is sent as it is, with no look at the database. A text over 2,000 characters is cut into the pieces Notion takes. A property that is not in the database, a read-only one (formula, rollup, created time ...) and a value of the wrong type are said in words, before anything is sent.
- **Blocks.** A text is a paragraph; a block object (`{"type": "heading_2", "heading_2": {"rich_text": [...]}}`) goes as it is.
- **No resend.** A create, an update, an archive or an append is never sent again once it may have reached Notion: if the answer is lost the error says it **may or may not have been carried out**, and the flow decides. An append of more than 100 blocks says how many were appended, which request failed and which were not tried. If the server is stopped, or a deploy or a plugin update changes the node, between two requests of a *create page* or an *append blocks*, the node sends nothing again when it starts again: the message goes to the error output, which says which blocks were sent. If the stop falls in a request instead, the message goes to the error output too and nothing is sent again, but that error says only that the node was stopped: how much was sent is in the node log. A node that crashes there and is set to try again does the same. If the server is killed there, a message that the node keeps on disk (*Keep waiting messages on disk*) is handled again when the server starts: from the beginning if nothing was saved yet, else it goes to the error output. After a killed server or a crash more blocks may have been sent than the error says, so look at the page first. Without *Keep waiting messages on disk* the message is lost when the server is killed. If the node's context is full, how much was sent cannot be kept: the node log says so, and a stop, a deploy or a plugin update there sends the blocks again from the beginning. A query and a search only read: they are asked again after a lost answer or a 5xx (three tries in all). ([ADR 0002](docs/adr/0002-creates-updates-and-appends-are-never-repeated.md))
- **Rate limit.** Notion allows an average of 3 requests a second to an integration. The nodes of a server share one gate per integration and keep to it (a call every 350 ms), and a 429 is waited out as Notion's `Retry-After` says, said in the node log. ([ADR 0003](docs/adr/0003-the-nodes-keep-to-the-rate-limit.md))
- **Errors in words,** such as `Notion answered 404 (object_not_found): there is nothing with that id that the integration can see. Check the id, and share the page or database with the integration …`.
- **Simulated:** nothing is changed. The result shows the operation and the request that would be sent; query, get and search read from Notion once, and so does the look at the database's or page's properties.
- **Properties as** *simple values* (default) or *as Notion gives them* for what the node gives back; the page is `{object, id, url, title, created_time, last_edited_time, archived, parent, properties}`.

## Checked against a stand-in; to be confirmed on a real workspace

The tests use a stand-in written from Notion's documentation, so these points are not yet confirmed on a real workspace:

- that a page's `last_edited_time` is given to the minute, and that the filter `last_edited_time` `on_or_after` a time with seconds and milliseconds compares as the node expects (the node copes with minutes or finer times);
- sorting a query by `last_edited_time`, ascending and descending, and the order of pages that share a time across Notion's cursors;
- that an edit is visible within 2 minutes of the time it carries;
- that a filter of the user's `and` merged into the node's own `and` is read as Notion reads a flat one (Notion nests compound filters two deep at most);
- the answer of append-blocks (the new blocks, not the parent's children);
- the exact `code` names of Notion's errors (they are said from the documentation; an unknown code still gets Notion's own message);
- the 429 answer and its `Retry-After`, and the 3 requests a second;
- the shape of every property type as written and read (the tests round trip those the stand-in knows: title, text, number, checkbox, select, status, multi-select, date, url, email, phone number).

## Tests

`mvn verify` runs, against a stand-in Notion API (never the real one): paging, filter and sort; every property type made and read; creates, updates, archives and appends with their failures and what was done before them; 429 (waited out as asked) and 5xx; a dropped connection (no resend of a create, update or append, a retry of a query); the rate gate; the saved place over a restart, ties in one minute, a second edit inside a minute, late edits, edits while a poll pages on, a place saved by an earlier run, the kit's poller matrix; and the **limit test** on a 128 MB heap (`-Xmx128m -XX:+ExitOnOutOfMemoryError`, working memory sized as a server sizes it): Notion In reading 10,000 pages while a query of 10,000 (refused in words) and a query of about 340 pages, 0.7 MB of text (given) run at once, two queries at once of just under the cap or of what the share holds alone (given whole, or refused in words, never stalled), and three appends of 12,000 blocks (about 10 MB each) at once, each made or refused in words. None ends in an exit.

## Licence

Apache-2.0. © Luumo Factory Limited.
