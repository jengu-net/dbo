# 040 An older place keeps working with a newer origin

**Open, 2026-12-10. Nothing built. A place one build behind its origin failed every lane cycle for two days after
the origin was upgraded, and nothing but the place's own log said so: its work was neither taken nor handed back,
while its sync streams went on carrying records, so the place looked alive. It recovered only when the place itself
was upgraded. Next: reproduce it — the previous build's place against the current origin — and find which answer
it could not read (1).**

## What it is

An origin is upgraded at once; its places are upgraded one by one, some of them days later, some of them by hand on
a site nobody visits often. Between the two, a place runs an older build against a newer origin. Nothing promises
that this works, and nothing tests it.

What was seen, from the place's log:

- every lane cycle failed with `NumberFormatException: Character n is neither a decimal digit number, decimal point,
  nor "e" notation exponential mark`, thrown from `Json$Parser.parseLiteral` → `number`, under `RecordWire.read`
  under `WireLane.post`;
- the place said "keeps work from its tenant: the work its tenant addresses to it is not taken", "could not hand its
  work to its tenant", "could not hand its trail to its tenant", every round;
- some sync streams failed too ("sync round failed for one stream"); others carried on;
- at the origin, contact with the place's worker was lost, so the place read as unheard — true, and saying nothing
  of why.

The parser reads `null`, `true` and `false`; it stops a literal at the first character outside a JSON literal's
alphabet, so an answer that is not JSON at all and begins with `n` — a plain-text refusal such as "not …" or "no
such …" — reaches the number parser as the one letter `n`. So the older place was most likely given a plain-text
answer, an error the newer origin words differently or a verb it no longer serves as the place asks it, and parsed it
without looking at its status.

## Sequence

| # | Step | State |
|---|------|-------|
| 1 | **Reproduce it**: the previous build's place, running against the current origin, until a lane cycle fails; which verb, what status, what body | NEXT |
| 2 | **A lane client reads an answer only as what it says it is**: the status and the content type looked at before the body is parsed; a refusal said as one — the verb, the status, the origin's own words — never as a parse error of something that was never JSON | READY needs 1 |
| 3 | **An origin answers every lane verb in JSON, refusals included**, so an older client that does not look at the status still reads what it was told | READY needs 1 |
| 4 | **Version skew as a test**: the previous release's place against the current origin, every lane verb and every stream, in the build that releases the origin | READY needs 1 |
| 5 | **A place's failing lane is visible at its origin**: what the place last could not do, and why, beside whether it is heard — so an operator reading "not heard" knows whether the place is down or cannot understand its origin | LATER |

Critical path: 1 → 2, 3 → 4.

## Decisions

- **The place is the side that lags** (assumed): an origin serves many places and is upgraded first, so the
  compatibility that matters is an older place against a newer origin, not the reverse.

## Traps

- **Sync carrying on hides a dead lane.** Records still arrive, so a place whose work lane fails looks alive to
  anybody judging it by its data.

## Not doing

- Supporting places more than one release behind their origin; the test in 4 bounds the promise to the previous
  release.
