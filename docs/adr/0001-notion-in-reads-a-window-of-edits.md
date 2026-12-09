# 0001 Notion In reads a window of edits and tells edits apart by a fingerprint
**Status:** Accepted (9 Dec 2026)

**Context:** Notion gives a page's `last_edited_time` to the minute (as its documentation says; to be confirmed on a real
workspace). So many pages share one time, a page edited twice inside one minute shows the same time twice, and an edit may
be visible a little after the time it carries. A place that is one time, or one time and a page token, would either miss
the second edit or send pages twice.

**Decision:** The saved place is a window that reaches 2 minutes back from the newest edit sent, with the pages sent inside
it, each with its time and a fingerprint of its properties (formulas and rollups left out, as they change with no edit). A
page is sent when its edit is in the window and it was not sent with that time and fingerprint. Every poll asks from the
start of the window and keeps no Notion cursor between polls; within a poll, pages are followed by asking again from the time
the last page ended at, and only a page of results that all share one time is followed with Notion's cursor. Rejected: a single
last time (loses the second edit in a minute and any late edit); keeping Notion's cursor between polls (a cursor can go
stale and edited pages move in the sort); a hash of every page's whole content (needs a request per page).

**Consequences:** A quiet database costs one request a poll (the window is re-read). A burst re-reads the last 2 minutes
before the news. An edit to a page's content (its blocks) that changes no property is seen only when it moves the minute: a
second such edit inside the same minute is not seen. The place holds at most 1,000 pages, and never narrows past the
newest edit, so a thousand pages edited in one minute all stay.
