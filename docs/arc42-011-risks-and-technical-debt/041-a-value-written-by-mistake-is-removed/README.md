# 041 A value written by mistake is removed, and the removal recorded

**Open, 2026-12-10. Nothing built. An application handed a national identifier to a place as a run's input, in the
clear; the store kept it, in the run and in the run's history, on the origin and on the place. The application has
since stopped doing so, sealing the identifier to the place instead, but what was kept stays: the store has no way to
remove a value from a record and its history. Next: decide what a removal is (1).**

## What it is

History is append-only and chained: every version of a record is kept, each linked to the one before, and no record
can be quietly changed. That is the promise, and it is right — but it leaves nothing to do when a value should never
have been written: a personal identifier in a run's input, a secret pasted into a note. Deleting the rows in the
database is exactly the quiet change the store exists to prevent, and breaks the chain.

Erasure by key destruction does not reach it: it makes unreadable what was sealed under a subject's key, and a value
written in the clear was sealed under nobody's.

## Sequence

| # | Step | State |
|---|------|-------|
| 1 | **What a removal is**: which values — a path in one record, every version of it — who may ask for it, what is said instead of the value, how the chain still verifies past it, and that the removal is itself a recorded act, with who and why | NEXT |
| 2 | **Removal on one store**: the record's current version and every earlier one, the act on the trail | READY needs 1 |
| 3 | **Removal reaches every copy**: the places and origins a record was replicated to, as a retraction reaches them | READY needs 2 |

Critical path: 1 → 2 → 3.

## Decisions

None yet. Two shapes to weigh in 1: a new version that replaces the value and marks every earlier version's payload
as removed while keeping its digest, so the chain verifies; or the value's earlier versions re-sealed under a key that
is then destroyed, so removal is erasure by key destruction after the fact.

## Not doing

- Removing whole records: retraction does that already.
