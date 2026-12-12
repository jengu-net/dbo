# 040 A lane reads an answer for what it is

**Open, 2026-12-11. Steps 1 and 2 done: a lane read whatever stood in front of its tenant as the tenant's JSON, so
a proxy's plain text while the tenant restarted surfaced as a number-parse error; it now says what answered, and
the reader refuses text that only begins like JSON (`PROC_A_LANE_READS_AN_ANSWER_FOR_WHAT_IT_IS`). Next: the
tenant's own door answering in JSON while it comes up (3). Opened as version skew; it was not — see Decisions.**

## What it is

A place's lane posts to its origin through whatever stands in front of it: a proxy, the tenant's door. While the
origin restarts, those answer for it, in plain text — a proxy with no server behind it says `no available server`
with a 503; the tenant's door says `tenant <code> is coming up; ask again shortly` with a 503. The lane parsed every
answer as JSON before looking at its status, so a place saw

> `lane cycle failed: … Character n is neither a decimal digit number, decimal point, nor "e" notation exponential mark.`

for every cycle of a restart, a parse error naming nothing of the origin being away. The reader made it worse: it
stopped a literal at the first character outside a JSON literal's alphabet and never checked the text ended there,
so a proxy's `404 page not found` read, silently, as the number 404.

What was seen at one place, over four days: the parse failures came in bursts of about 25 — under a minute of
two-second cycles — each at an origin rollout, and nowhere else; between the bursts its lane worked. The same
place's origin showed it as not heard for three of those days; that is a separate question, not this item's (see
Traps). Throughout, the place kept doing its local work, which is the point of a place.

## Sequence

| # | Step | State |
|---|------|-------|
| 1 | **Reproduce it**: which answer the place could not read | DONE 2026-12-11 — the reader given `no available server` throws exactly the place's message; the origin's lane surface answers every steady-state refusal in JSON (401, an unknown verb, an unknown tenant), so only what stands in front of it during a restart answers otherwise |
| 2 | **A lane reads an answer for what it is**: an answer that is not JSON is said as what stood in front of the tenant, with its status and its words — a server error the link down; the reader refuses text after the value and a word that is no literal | DONE 2026-12-11 — `WireLane.post`, `Json.whole`; `ALaneReadsAnAnswerForWhatItIsTest`, each half shown to fail when removed |
| 3 | **The tenant's door answers in JSON while it comes up**, so its 503 carries a reason a lane reads as the tenant's own | READY |
| 4 | **A place's failing lane is visible at its origin**: what the place last could not do, and why, beside whether it is heard | LATER |

Critical path: 3.

## Decisions

- **Not version skew.** The item was opened as an older place failing against a newer origin. The two builds either
  side of the first failure differed in nothing a lane touches, and the failures recurred at every later rollout with
  place and origin on the same build: what changed at each was the origin restarting, not its version.
- **Not JSON is not the tenant's.** The lane surface answers in JSON, refusals included; an answer that is not JSON
  came from something in front of it. A 5xx or a 200 of that kind is the link down (the place carries on with what
  it holds); anything else is a refusal, said with the status and the text.
- **The reader is strict at its edges.** A value is the whole text, whitespace aside; a word that is no JSON literal is
  "not JSON", never a malformed number.

## Traps

- **A burst read as a siege.** Grepping a place's log for the failure shows it on every day of a week of rollouts;
  counting by hour shows each burst inside one restart. Count by hour before calling a lane dead.
- **"Not heard" is not the lane.** An origin counts a heartbeat only for the steps that worker has declared, matched
  by the worker's name; a place whose lane works can still read as not heard. One place did, for three days after its
  own update, and was heard again only when it attached afresh. Its site's network was being rebuilt over the same
  days, a switch replaced and the place's address lease lost, so the network is the likeliest cause. It is not a proven
  one: the place's records still arrived throughout. If it recurs on a steady network, compare the declarations its
  origin holds for it with the worker name its heartbeats arrive under.
- **Sync carrying on hides a dead lane.** Records still arrive, so a place whose work lane fails looks alive to anybody
  judging it by its data.

## Not doing

- Teaching proxies to answer in JSON: what stands in front of a tenant is not the store's to configure.
