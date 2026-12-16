---
title: The trail
eyebrow: Guide
standfirst: >-
  Who did what, to which record, on whose authority and for which run — as
  records in the tenant's own store, append-only against everybody, including
  whoever wrote them.
template: essay.html
---

A log is something a system writes about itself. A trail is evidence, and the
difference is whether the thing that produced it could also tidy it.

## A tenant declares how much

`"audit": { "level": "writes" }` records every act that changes a record;
`"full"` records reads as well, at an entry per read. The default is neither.
Whatever the level, a read made through a run is recorded, because a run is an
occasion somebody may later have to account for.

## What an entry says

An entry names its actor from the credential the tenant's authority validated
— never a name the caller supplied — the record it is about, the kind of act,
when, and the run that occasioned it where there was one. *What happened to
this record* and *what did this run read* are both queries rather than greps;
the clinic's application asks the first with
[`whoTouched`](care-is-recorded.md#asking-what-is-there).

Work leaves two kinds of entry, and the target says which. A hop that carried
work is a travel entry about the task. A participant that opened a payload is
an access entry about the document, beside every other reading of it, naming
the run as its occasion. So the trail can say that nobody looked
([work leaves and comes back](work-leaves-and-comes-back.md)).

## Records, append-only

The trail is a type the tenant holds, served on an R5 or R4 face as
`AuditEvent`, searched by who, what, when, kind and run, exported and restored
with the tenant. No credential can update or remove an entry; the one way an entry
leaves the store is handed off to the tenant's archive, below. Erasing a person leaves the trail standing and unable to
say whom it was about, which is what lets the clinic show it handled the
request without the proof becoming a copy of what was removed.

## Kept longer as files

A store is for the trail that is used. A tenant that keeps its trail longer
declares an archive, and the store hands each day to it once the day is over:

```json
"audit": { "level": "writes",
           "archive": { "folder": "/var/lib/dbo/audit-archive",
                        "keepInStore": "P90D", "keepArchived": "P180D" } }
```

A day goes to one file, `<folder>/<tenant>/<year>/<tenant>-audit-<day>.jsonl.gz`:
its entries in the order they were stored, each with its chain hash. The store
keeps its own account of the day (`AuditHandOff`: the file, its SHA-256 and how
many entries it holds), and lets the day's entries go only once it is handed off
and `keepInStore` is past, saying so on the trail in one entry naming the file.
An entry is filed by when it happened, and a site's entries arrive when the
site is back, so a day can grow after it was handed off: a day that grew is
written again before it is let go, and entries arriving for a day already let go
go to a file of their own (`<day>-late-<n>`) first. An archive that is away stops
the letting go and loses nothing. The files are let go after `keepArchived`, or
kept for good where it is not said, and never while the store still holds their
day.
