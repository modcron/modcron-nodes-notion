# 0003 The nodes keep to Notion's rate limit before Notion asks
**Status:** Accepted (9 Dec 2026)

**Context:** Notion allows an average of 3 requests a second to an integration and, past that, answers 429 with a
Retry-After. Every node using the integration shares the limit.

**Decision:** Every call made with one integration's token takes a turn at that integration's gate, one every 350 ms (a
little over a third of a second). The gates are shared by every node of the server and found by a fingerprint of the token,
never the token. A 429 is waited out as Retry-After says, tried again by the kit. Rejected: one gate per node (two nodes
would pass the limit); waiting for 429s only (every burst would be throttled).

**Consequences:** 9 calls take about 3 s. Programs outside Modcron that use the same integration are not seen by the gate,
so a 429 can still come, and is waited out by the call that got it. The kit gives a plugin no way to see a 429 it waited
out, so the other nodes are held back only by their own turns, not by the wait of the one that got the 429, unless the
wait was longer than a call waits (then the error holds the gate for that long).
