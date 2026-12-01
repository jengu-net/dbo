---
title: One tenant in two places
eyebrow: Guide
standfirst: >-
  Definitions a tenant declares arrive from its zone by type, because none of
  them is about anybody. Patient data travels only with the work that names
  it, which is why a second place never slowly becomes a copy of the clinic.
template: essay.html
---

The clinic takes its canonical content from a national zone it does not run,
and it keeps a replica of itself in the building so that a lost connection
is an inconvenience rather than a closed practice. Both halves are content
that belongs somewhere else, arriving because somebody declared that it
should and staying legible about where it came from. What differs is the
bound. The scene is [US-DBO-TWO-PLACES](../arc42-003-context/user-stories/us-dbo-two-places.md),
walked by
[`OneTenantInTwoPlacesIT`](https://github.com/jengu-net/dbo/blob/main/samples/spring-boot-server-app/src/test/java/cloud/jengu/dbo/samples/stories/OneTenantInTwoPlacesIT.java).

## What the clinic takes is what it declares

A dependency names the upstream and the types taken from it, and the runtime
wires the stream when the tenant comes up. St Jerome takes Rowling Land's code
systems and value sets, and the hospital's encounters
([its declaration](care-is-recorded.md#the-clinic-declares-its-work)). The story
opens a clinic that takes code systems from the zone and nothing else:

```java
--8<-- "samples/spring-boot-server-app/src/test/java/cloud/jengu/dbo/samples/stories/OneTenantInTwoPlacesIT.java:dependency"
```

`handling` says who authors a type here: `replicated` content is authored
upstream and held as a copy this tenant cannot edit, and `operational` content
is the tenant's own ([tenants and faces](tenants-and-faces.md#handling)). A
clinic declared after the zone published catches up on everything the zone
held before it existed, because canonical content is older than the practices
that use it.

## What the store guarantees

- **A type the clinic did not declare brings nothing**, however much of it the
  zone holds, and dependencies are against the direct upstream only: chains
  compose hop by hop, so nobody inherits a relationship they did not agree to.
- **Any type travels at its own grain.** An encounter the hospital records
  arrives at St Jerome as the same record; a code system arrives whole and is
  taken apart into the clinic's own concepts, which it then answers from.
- **A copy says whose it is.** A streamed record names the upstream it came
  from and what governs it here; the clinic's own code system shadows the
  zone's copy of the same canonical and says that it is standing in front of
  one.
- **Updates keep propagating, and caring stops cleanly.** A clinic that stops
  declaring the dependency keeps what it holds and receives nothing further;
  declaring it again catches up on what it missed. An upstream that is not up
  is a wait, never a teardown.
- **A replica is the same tenant in a second place.** What a run produced
  there lands on the cloud filed under the place that made it, a batch sent
  twice applies once, and a peer resuming a cursor another lane issued is
  refused rather than replayed.
- **A place sends its work home by itself.** In its sync round a site hands
  its runs, what each produced and their trail up the lane it already holds,
  on its own credential, and the cloud files them under that credential: the
  runs mirrored beside its own, the records read with the site as their
  source, `urn:dbo:upstream:<place>`. What the site wrote outside any run
  stays on the site. While the link is down the work waits on the site, and
  once it is back it all goes, each once. The runs that go are those of the
  processes the clinic declares steps of as it declares them now, however much
  of the site's own housekeeping stands before them: a site further behind
  than a round reads finds the declared runs in its store and moves its
  position to the head of its feed. A step declared after the site came up
  goes like any other, and runs of its process the site already held are
  handed from its store the round after. Work that stays on the site is said:
  runs of a process the clinic declares no step of, or a clinic that declares
  none. The site logs it once, and again when why changes, and
  `workKeptAtPlaces()` answers the same; its own housekeeping stays without a
  word. A lane admits every declared
  type except the ones about a person, which travel by work or not at all.
- **Work about what a place made is performed at that place.** A person at
  the cloud who starts a step over a record the site made, such as a decision
  on a result it recorded months ago, starts work the site performs:
  `POST /t/clinic/step/<code>` with `"for": {"place": "site"}` names the place,
  and without `for` the work goes to the place that made the record in its
  first referring slot. An application starting it in-process names the place
  as `Run.Addressee.place("site")`. The cloud's run says which place performs
  it, and nobody at the cloud holds it meanwhile, not even the person who asked
  for it in their role, who is recorded as asking and is answered how it ended.
  In its next sync round the site takes the run with every record its slots
  and item name that it does not hold, the one it let go of among them, keeps
  those while the run is open and lets them go once it ends. Its runners are
  offered it on the site's work feed and perform it as any of the site's own,
  and the run's ending goes home as the cloud's own run. A run naming a record
  neither side holds ends failed, naming the slot and the record, on the site
  and at the cloud alike, and so does one somebody at the cloud holds as it
  arrives, naming who. Work that lasts, work handed to the provider and work
  that crosses stay where they were started.
- **Work the site starts itself brings back what it let go of.** A run the
  site starts over a record it let go of, such as a result's change starting
  its report's release, is not left waiting for it. In its next sync round
  the site asks the cloud for every record its open work names and it no
  longer holds, keeps what comes back while the work is open, and lets it go
  once the work ends; later work brings it again. The cloud hands back only
  records the site handed it. A runner that asks for such a run before the
  record is back is handed nothing: the run is held back until the next
  round, saying which slot and record it waits for, and is ready again as
  soon as the record comes. When the work that brought a record ends, the
  record stays if the work changed it on the site, as the site's own under
  its retention, or if other open work names it. So a decision that changes
  a result does not take it from the release its change starts. A run that
  names a record
  the cloud does not hold as the site's either ends failed on the site and
  in the cloud, naming the slot and the record.
- **A place knows what its tenant authorised.** What the clinic authorised of
  its register in the cloud reaches the site with every later authorisation and
  withdrawal, and is read-only there. The site's register at
  `GET /t/clinic/register` reads it as the cloud's does, and its `held` says
  when the record the site holds was given and when the site last read the
  cloud to the end. The site refuses a step whose row does not stand by what it
  holds, naming what the step is for, and keeps a row processed without
  authorisation on its incidents, as the cloud does. Cut off, it acts on the
  last record it holds and `heardAt` stays where it was; what the clinic
  authorised or withdrew meanwhile reaches it once the line is back. An
  application embedding the store on the site reads the same in-process from
  the clinic's `RegisterStanding` service, which `standing.now().permits(purpose)`
  answers, and `whenChanged` tells it the moment a withdrawal arrives.
- **Each place keeps content for its own window.** The clinic declares the
  kinds of content it holds whole, each with how long a place keeps it and how
  long the clinic does:
  `"content":{"analyser-message":{"keepAtPlace":"P1D","keepAtTenant":"P30D"}}`.
  An analyser's message the site could not take is put as it arrived, at
  `POST /t/clinic/blob?kind=analyser-message`, or in-process through the
  clinic's `BlobStore` with the kind named. A kind the clinic does not declare
  is refused by name, and so is content put under none once the clinic
  declares any, with the kinds it does declare. The site's hourly sweep
  removes the message once a day has passed; the cloud keeps one for thirty. Each removal is on the
  trail by key and kind, without what the message held, and an archive carries
  each piece's kind. A kind may also be sealed to its window, so a message
  whose patient nobody can tell is not kept in the clear
  ([personal data](personal-data.md#content-whose-person-nobody-can-tell)).
- **Content goes home with the run it belongs to.** A message put at the site
  naming a run the site performed, `POST /t/clinic/blob?kind=analyser-message&run=<key>`
  or in-process while that run is the one in progress, goes home with the run
  in the site's sync round; so does a message a record the run wrote points at
  by its `/blob/<key>`. The cloud keeps each under the key the site gave it, so
  the record still points at it, filed under the site's run and sealed as the
  cloud seals its kind, and each arrives once. It travels as the run's records
  do, on the site's lane and credential, and waits on the site while the link
  is down. Content put outside any run, and content sealed to a person, whose
  key is the site's, stay on the site.
- **A place keeps a finished run only until its tenant has it and its time is
  over.** As the cloud takes a run the site hands home, the site marks the run
  held there. The site's hourly sweep lets go of a run that is over and marked
  at its latest version, history and all, once the time its step keeps the
  runs it starts (`starts.keep`) has passed, or, for a step that declares
  none, `dbo.place.runs.keep` (a week by default). A run still open, not yet
  home, with an item still open, or named by open work stays whatever its
  age. So does what the store does on the site for itself, which never goes
  home.
- **A place hands home only what is its own.** Each store mints its own ids,
  so a record a site's run wrote comes home naming what it points at by what
  that says it is, and the cloud stores it pointing at its own record of the
  same thing. A reference the cloud cannot answer refuses that record, naming
  the reference, rather than storing it pointing at nothing. A record the
  cloud holds as its own, the configuration's or anybody's, is never replaced
  from a site, found by its id or, for a type identified by its identifiers,
  by what it says: the site's write stays on the site. A record whose identity
  is internal is known by its id alone, so two of a site's records sharing a
  label both go home. Each write-back not taken is on the cloud's trail as
  `write-back.kept-on-the-place` or `write-back.refused`, under the run that
  produced it, about the record a reader there can follow, and the site
  hears of each it kept: how many, of which types and since when, beside
  what it holds alone. Which types a site
  may write at all is the type's handling: `projected-config` is the
  configuration's alone, there and here.
- **A place lets go of what stands in front of its origin.** A local record
  holding back a version the origin sends parks that version until the record
  is gone. What the place's old configuration applied there goes by itself, by
  the configuration's account or because its type is `projected-config`. For
  anything else, a person holding the `configuration` scope decides:
  `POST /t/clinic/overrides/preview` with
  `{"dependency": "...", "type": "PlanDefinition", "records": ["<id>"]}` lists
  each record and what the origin holds instead, and the same body to
  `POST /t/clinic/overrides` deletes them under that person and applies the
  origin's versions. Without `records` it is every one of that type under the
  dependency. A record nobody named keeps shadowing. Letting go is one run,
  which each delete names, and the answer names it too. An optional `"for"`,
  such as `{"work": "Task/...", "order": "..."}`, is what the run says it was
  for, so a service acting on an order from the origin can be followed from
  the record it deleted back to that order.

The [joins table](../arc42-003-context/user-stories/us-dbo-two-places.md#joins)
names the test behind each.

## What the store cannot do yet

- **Beyond a place's own lane, the store builds no channel.** A place hands
  its work and its trail up the lane it holds; between any other two
  replicas the store hands a caller a batch and accepts one back, and
  something outside carries the bytes, authenticates and reconnects. The
  sample applications carry none, so the story drives the hospital's lane
  itself.
- **Moving work between places is a person's act.** A replica that dies
  holding work it authored keeps that work until it returns.
- **A run a place handed home before runs were marked stays on the place**,
  unless a step started it there by itself, whose keeping lets it go as
  before. The cloud files the place's run under an id of its own, so it
  cannot say by the place's id which of them it holds.
- **A dependency on a type the upstream does not publish receives nothing**,
  which is indistinguishable from an upstream that has not published yet.
