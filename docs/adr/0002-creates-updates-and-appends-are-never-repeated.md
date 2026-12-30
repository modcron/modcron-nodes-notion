# 0002 A create, an update, an append or an archive is never repeated once it may have reached Notion
**Status:** Accepted (9 Dec 2026)

**Context:** Notion has no idempotency key. A create whose answer is lost (a timeout, a dropped connection, a 5xx from a
gateway) may or may not have been made, and a repeat would make the page twice or append the blocks twice. Appends go 100
blocks to a request.

**Decision:** Creates are POSTs and updates, appends and archives are PATCHes through the kit's `KitHttp`, which never
sends them again once they may have reached the service; only a 429 (Notion did nothing) is waited out as Retry-After
says and tried again. Blocks go 100 to a request, one after the other; when a later request fails the error says how many
blocks were appended, which request failed, whether it may or may not have been carried out, and how many were not tried.
A create with more than 100 blocks makes the page with the first 100 and then appends the rest, and a failure says the page
was made. Querying a database and searching are POSTs that only read: they are marked read-only, so the kit asks again after a
lost answer or a 502, 503 or 504 (the kit's five tries), which it does not do for a POST by its method. Rejected: retrying creates (duplicates cannot be taken back
quietly); a key of our own in a property (it needs a property in every database).

**Consequences:** A lost answer is an error, not a duplicate. A flow that must make sure retries on its own terms, from the
error output, after looking at the page. A query's own retry is the plugin's, not the kit's.

**Note 30 Dec 2026:** between two requests of one message the node keeps in its node context, by message id, how many blocks
were sent and to which page: a server stop, a deploy or a plugin update that falls in the wait there puts the message back
into the inbox, and the node, handling it again, refuses it in words instead of sending the blocks a second time. Rejected:
going on with the rest, as the result would need every earlier answer kept in the context. This does not hold for a server
that is killed before it saved the context, or for a context that is full: the blocks may then be sent again. After a killed server or a
crash the count kept can be too low, as it holds what was done before the request under way and context is saved only from
time to time: the error says to look at the page first.
