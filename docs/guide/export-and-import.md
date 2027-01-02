---
title: Export and import
eyebrow: Guide
standfirst: >-
  A tenant leaves as one sealed file, under a key the store does not hold, and
  comes back only as an archive both parties signed. Backup and export are the
  same act, so the way out is exercised every night.
template: essay.html
---

## One archive, both ways

Backup is not a feature beside export. It is the same operation: a consistent
snapshot of everything the tenant is — its records, its history, its
definitions, its credentials and its work — in one file. The thing that runs
nightly is the thing that leaves, so an escape route is never tested for the
first time on the worst day of a relationship.

## The key is the tenant's

The archive is sealed under the tenant owner's key, which the store does not
hold: asked for one without the key, it refuses and says so. An operator who
takes a backup is a custodian, not a reader, and so is whoever stores the file
afterwards. Identifying data inside it is still under each person's own key, so
an erasure reaches archives already written.

The owner's key may be their master key, which seals and opens alike, or the
public half of a key pair whose private half only they hold. Given the public
half, whoever runs the store can take the backup every night with nothing in
hand that opens it; the private half alone brings it back. An archive sealed
under a master key opens with that key, as it always has.

## Coming back is a ceremony

An archive enters a store by one path only: its contents are checked against
the root it was signed over, and both signatures verify, or nothing is written.
A refusal names what was wrong. Restored somewhere else, the tenant keeps its
identities — the ids its records were written under and the clients that may
reach it.

The scene is
[US-DBO-VENDOR-CHANGE](../arc42-003-context/user-stories/us-dbo-vendor-change.md),
which an application developer meets only from the outside: it is an
operator's act ([running it](running-it.md#a-vendor-changes)).
