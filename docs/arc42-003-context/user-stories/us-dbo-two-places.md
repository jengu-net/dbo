# US-DBO-TWO-PLACES — one tenant in two places, and content that belongs somewhere else

> The clinic takes its canonical content from a national zone it does not
> run, and it keeps a replica of itself in the building so that a lost
> connection is an inconvenience rather than a closed practice.
>
> Both halves are the same idea — content that belongs somewhere else,
> arriving because somebody declared that it should, and staying legible
> about where it came from. What differs is **the bound**, and the two are
> deliberately different.
>
> Canonical definitions travel **by type**: the clinic asks for code
> systems and gets every version of them, because none of it is about
> anybody. Patient data travels **by work**: it arrives with a task and
> leaves when no open run still names it. That second bound is the whole
> reason a second place does not slowly become a copy of the clinic.

## The scene

Ines's clinic is a dependent of a zone tenant that publishes terminology, and
the practice building runs a replica of the same tenant as the cloud.
Neither arrangement involves a second copy of the store's model on anybody's
side of a wire.

## What the clinic asks for is what it gets

The zone publishes before the clinic exists, which is the ordinary case:
canonical content is older than the practices that use it. The clinic's spec
declares the dependency and the types it wants, and the runtime wires the
stream at bring-up.

A type the clinic did not declare brings nothing, however much of it the zone
holds. That is the point of a declaration being a bound: a clinic that took whatever
its upstream happened to have would eventually hold somebody else's whole
catalogue.

Dependencies are against the **direct** upstream only. Chains compose hop by
hop, so nobody inherits a transitive relationship they did not agree to.

## Two places of one tenant

The replica is not a second tenant. Same code, same declarations, same face;
only the local settings differ.

What a run produced in the building travels with that run, and lands on the
cloud **filed under the place that made it**. The run comes too, mirrored
beside the cloud's, because the side that authored a run is the only side that
advances it.

That asymmetry is not tidiness. Across a link that is merely slow, "the
deadline passed" and "the checkpoint is in flight" can both be true, and a
peer acting on the first has the work done twice.

## A site holds its place over one lane

The building's node is a site: one application that performs the cloud's work
and serves the clinic on site, whose only connection to the cloud is the lane
its worker holds. Its place of the clinic is declared with the cloud's own
declaration, read over that lane and kept, so a site restarted while the link
is down still knows what it serves.

What crosses by type is what the clinic did not author: its definitions, and
the records of the types it takes from upstream, already composed in the cloud.
What the clinic authors travels as work, whatever the site asks for. The face
does not cross: the site reads it from a face root of its own release.

A site that cannot read the cloud, or has synchronisation off, serves what it
holds and carries on from where it acknowledged.

## Reconnecting is ordinary

A batch sent twice applies once. A replica that loses its connection,
reconnects and repeats itself is the normal case, so the lane absorbs the
repeat.

A peer resuming a cursor that a different lane instance issued is refused
rather than replayed. A replica restored from last week's copy looks
perfectly healthy while resuming a position that means nothing, and the epoch
is what makes that visible instead of silently wrong.

## A bound nobody can see is a bound nobody can rely on

Asking the lane for a type it does not carry is refused **by name**, saying
what it does admit. A tenant admits every declared type except the ones about
a person: those travel by work or not at all.

## Joins

The promises this story rests on, projected from the catalogue rather than
written here: a story claims no evidence, and a leg is what its promise's own
citations say it is.

<!-- story:begin — generated from the promise catalogue; do not edit. Regenerate: ./gradlew :core:harness:promiseProjection -->

| Promise | Says | Status |
|---|---|---|
| `REQ-DBO-SYNC-SPEC-DECLARED` | A tenant's content dependencies are part of its tenant spec (configuration); the runtime wires declared streams at bring-up and removes them when undeclared. | PROVEN |
| `REQ-DBO-SYNC-DECLARED-ONLY` | Cross-tenant content synchronization happens only for declared dependencies; nothing syncs undeclared. | PROVEN |
| `REQ-DBO-SYNC-DIRECT-UPSTREAM-ONLY` | A tenant declares dependencies only against its direct upstream; chains compose hop by hop. | PROVEN |
| `REQ-DBO-SYNC-ANY-TYPE` | Any resource type can be declared as a cross-tenant dependency; each type defines its grain — for terminology, the CodeSystem together with its related ValueSets. | PROVEN |
| `REQ-DBO-SYNC-FULL-HISTORY-CATCH-UP` | A newly declared dependency catches up from the upstream's full history; pre-existing content arrives the same way live changes do. | PROVEN |
| `REQ-DBO-SYNC-PROVENANCE-COPIES` | Streamed copies are read-only and provenance-tagged with source tenant and version; updates and retirements propagate through the same stream. | PROVEN |
| `REQ-DBO-SYNC-LOCAL-SHADOWING` | A tenant's own object with the same base identity overrides the streamed copy — version-neutrally, across FHIR versions and business versions; removing the override falls back to the live upstream version. | PROVEN |
| `REQ-DBO-SYNC-CONVERT-ON-APPLY` | Streamed objects are converted at apply into the receiving tenant's FHIR version and object shape by the registered converter chains; an unconvertible object dead-letters visibly and degrades the dependency, never silently skips. | PROVEN |
| `REQ-DBO-SYNC-TERMINOLOGY-GRAIN-SURVIVES` | A streamed terminology dependency rebuilds the receiving tenant's native form: the source sends the whole CodeSystem even though it stores a shell, and the dependent takes it apart into its own concepts. After catch-up the dependent answers `$lookup` and `$expand` locally, which is the only proof that the grain survived the hop — a copy's stored payload never contains a concept at either end. | PROVEN |
| `REQ-DBO-ZONE-DECLARATIONS-AS-RECORDS` | A zone is a tenant whose declarations — identity brokers, identifier domains — are regular records: versioned, audited, exported, and streamable down the same chains as any content. Secrets are never in a record. | PROVEN |
| `REQ-DBO-ZONE-SUBJECT-DOMAINS` | Subject-resolution identifier systems come from the zone's declared domains — the official national terminology — never from dbo code. | PROVEN |
| `REQ-DBO-ZONE-BROKER-CHOICE` | The broker set is jurisdictional, the choice organizational: the zone declares the available national brokers; a tenant selects its contracted one and may restrict what it accepts. | PROVEN |
| `REQ-DBO-ZONE-SESSIONS-ACCUMULATE` | The per-zone hub's session records which broker performed each ceremony and accumulates ceremonies; cross-broker reuse is the default, tenant acceptance policy the restriction — the strictest tenant is satisfied without invalidating anyone else's session. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-READS-ONLY-WHAT-THE-TENANT-DID-NOT-AUTHOR` | A second place of a tenant reads, over the lane, the tenant's definitions, the records of the types it takes from upstream and, on a feed of its own, what the tenant authorised of its register, and nothing else. Any other type the tenant authors is not on those feeds whatever the place asks for, because it travels as work; a type stored in parts arrives whole; and a credential that holds no place reads nothing at all. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-READS-ON-FROM-WHERE-IT-ACKNOWLEDGED` | The tenant keeps each place's position, under the participant's name and per feed, and moves it forward only. A place reads from where it last acknowledged, two places never share a position, and a place can neither rewind its position nor read from one of its own choosing. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-IS-DECLARED-AS-ITS-ORIGIN-IS` | A site serves a place of each tenant elsewhere that it reaches, declared as that tenant is declared there, and keeps each declaration it reads. An origin that cannot be reached, or no longer answers the site, leaves its place served from the declaration last kept; a place stops being served only when that kept declaration is removed on the site; and a place with nothing kept and no origin to ask makes the read fail rather than answer that the site serves nothing. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-COMES-UP-FROM-ITS-ORIGIN` | A tenant served as a second place of a tenant elsewhere comes up from that tenant's feeds alone, read over the lane: its face, the content its declaration takes from upstream and its own definitions, already composed where it came from. Its declaration is the origin's own, unchanged, and none of the upstreams it names runs beside it. What the origin authors does not arrive, and what arrived is the place's to serve and not to change. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-TAKES-ITS-FACE-FROM-A-ROOT-BESIDE-IT` | A site runs a face root of its own beside each place, from its own release and under the code the place's declaration names, unless the deployment declares that root itself. The place takes its face from that root as any subscriber takes one, and reads from its origin only the definitions that are not the face, so the face is never carried across the link. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-SERVES-WHAT-IT-HOLDS-WHILE-ITS-ORIGIN-IS-AWAY` | A place that cannot read its origin, because the link is down or synchronisation is off, keeps serving what it holds, a restart included, and says once that it cannot read rather than on every round. When it can read again it carries on from where it last acknowledged. A place that has never received anything has nothing to serve, and waits for its origin as a tenant waits for an upstream. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-LEAVES-ITS-OWNERS-CONFIGURATION-TO-ITS-ORIGIN` | A place does not apply its owner's configuration from the repository its declaration names: that repository is its origin's, and applying it is the origin's work. A place declared with its origin's configuration comes up serving, and is not degraded for want of a repository it was never meant to hold. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-TAKES-ITS-DECLARATION-WITHOUT-THE-REPOSITORY-IT-NAMES` | A place takes its origin's declaration without the configuration repository that declaration may still name, kept from before the store kept the repository, and says once that it did: it applies no configuration, so it is not refused over a part it never acts on, whether the declaration came from its origin or from what it kept while its origin is away. A tenant that is not a place is still refused a declaration naming one. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-LEAVES-HANDING-WORK-OVER-TO-ITS-ORIGIN` | A place of a tenant comes up on a declaration whose steps hand work to the provider and serves that work as the tenant's own: handing it over, taking it back, and the provider's people taking it stay at the origin, whatever provider the place's own deployment has. Asking a place to hand work over is answered as not done here, and the tenant is not refused for it. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-LETS-GO-OF-WHAT-ITS-OLD-CONFIGURATION-APPLIED` | A place releases what its owner's configuration applied there before the place left that configuration to its origin, wherever it holds back a version the origin sends, once it is serving and with nobody asked; the stream's next pass applies the origin's version. What is released is what the configuration's own account says it applied, and, with or without that account, a record of a type only the configuration may write: a record somebody at the place wrote still shadows. An entry of the account whose record no lookup finds is kept, and said, while a record of its type still shadows, never forgotten quietly. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-HOLDS-WHAT-ITS-TENANT-AUTHORISED` | What a tenant authorised of its register at its origin reaches each of its places, as the record stands, and every later authorisation or withdrawal reaches it too. It is read-only there: authorising at a place is refused and points to the origin. A place's register reads it as the origin reads its own, and says when the record it holds was given and when the place last read its origin to the end. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-ACTS-ON-THE-LAST-AUTHORISATION-IT-HOLDS` | While a place cannot read its origin it keeps acting on the last authorisation it holds, and its register says when it last read its origin to the end, which stays put while it is cut off. An authorisation or withdrawal given at the origin meanwhile reaches the place once it can read again, and the place acts on it from then. | PROVEN |
| `REQ-DBO-PROC-A-PLACE-REFUSES-WHAT-DOES-NOT-STAND-THERE` | The store at a place of a tenant refuses a step whose row does not stand by the authorisation the place holds, as the origin does, naming what the step is for; a row processed without authorisation is on the place's incidents, naming its purpose. Once the tenant authorises at its origin and the place holds it, the row stands at the place too. | PROVEN |
| `REQ-DBO-PROC-AN-APPLICATION-AT-A-PLACE-IS-TOLD-WHAT-STANDS` | An application embedding the store reads, in-process and for each tenant, what stands of the tenant's register: each purpose's state, the steps that stand, when the authorisation was given and, at a place, when the place last heard its origin. At a place this is the copy the place holds, so it answers while the line to the origin is down. A listener is told the whole of what stands whenever it changes, an authorisation or withdrawal arriving from the origin included, and not when nothing changed. | PROVEN |
| `REQ-DBO-POL-CONTENT-IS-OF-A-DECLARED-KIND` | A tenant declares the kinds of content it holds whole, each with how long a place of the tenant keeps it and how long the tenant does, and content is put under one of them — over the wire and in-process alike. A kind the tenant does not declare is refused by name, saying which it does; once a tenant declares any, content put under none is refused the same way, so nothing it holds is kept for ever beside content that goes. When its window passes the content is removed, each removal audited by key and kind without what it held: a place removes it at a place's window, the tenant at its own. An archive carries each piece's kind, so content restored elsewhere goes when it would have. | PROVEN |
| `REQ-DBO-POL-CONTENT-IS-SEALED-TO-ITS-WINDOW` | Content of a kind declared sealed to its window, put naming no person, is held under a key of the tenant's for that kind and the day it was put, wrapped as its people's keys are, so what is at rest, in a backup or in a copy is ciphertext and reads back as it was sent. Once the kind's window has passed for the whole of a day, the retention sweep destroys that day's key and says so on the trail by kind and day, and any copy still held under it answers that its window passed rather than opening — as erasure ends a person's content. Only a tenant behind the membrane holds keys, so only one may declare such a kind. | PROVEN |
| `REQ-DBO-POL-CONTENT-IS-READ-FOR-A-PURPOSE` | Reading content of a kind is opening it, so each read — over the wire or in-process — is an access entry on the tenant's trail about that content, naming who read it, its kind and the purpose stated, whatever the tenant's audit level. A kind may ask for a purpose: a reader stating none, in the Purpose-Of-Use header or on the token, is refused as an identifying read without a reason is, before anything is returned or recorded. | PROVEN |
| `REQ-DBO-POL-AN-APPLICATION-KEEPS-ITS-TENANTS-CONTENT-IN-PROCESS` | An application embedding the store is offered each tenant's content where it is offered the tenant's records: on the whiteboard while the tenant serves, and beside its store in the server binding. It is the store the tenant's blob door holds, so a put naming no kind, or one the tenant does not declare, is refused naming the kinds there are; a read of a kind that asks for a purpose, stating none, is refused before anything is returned or recorded; and each read is an access entry naming who the application says is reading, the kind and the purpose. | PROVEN |
| `REQ-DBO-SYNC-CONTENT-TRAVELS-HOME-WITH-ITS-RUN` | Content a place's run put — named by its writer at the content door or in-process — and content a record that run produced points at, reach the tenant with that run in the place's sync round: under the keys the place gave them, so what points at them still does, filed under the place's run as the tenant mirrors it, sealed there as content of its kind put there would be, and each once. They travel as the run's records do, over the lane the place holds and on its credential; while the link is down they wait on the place, and content put outside any run stays there. Content sealed to a person stays on the place, whose key it is. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-NEVER-LOSES-THROUGH-RETENTION-WHAT-ITS-TENANT-DOES-NOT-HOLD` | A place's retention never removes a record its tenant does not hold. A version the tenant took from the place is marked as held elsewhere on the place, beside the record and never on it, before the place moves past it; on a place a removal bound removes only a record whose latest version is so marked, or that came from elsewhere. A record changed since it was marked waits until its new version is: its history goes home whole before any of it is let go. What the place holds alone — how many versions, and since when — is read on the node and by the operator. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-LETS-GO-OF-WHAT-IS-HELD-ELSEWHERE-AS-ITS-DECLARATION-SAYS` | A type, or a profile within it, may declare removeAfterHeldElsewhere: a node removes the record that long after its latest version was marked as held elsewhere, with its marks, and audits the removal as retention's are. Without a mark it removes nothing, and off a place keepAtLeast holds against it. An application may mark versions it knows are held elsewhere through the store's interface. | PROVEN |
| `REQ-DBO-SYNC-ON-A-PLACE-A-FLOOR-IS-MET-BY-THE-RECORD-HELD-ELSEWHERE` | A place lets go of what is held elsewhere as its declaration says, its floor kept by the tenant holding it: on a place removeAfterHeldElsewhere removes a record whose latest version is marked held elsewhere that long after the mark, whatever its keepAtLeast, and the removal is audited as retention's are, saying the floor was met elsewhere. On the tenant keepAtLeast holds against it, and a record not marked keeps its floor on the place. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-THAT-MARKED-LATE-MARKS-WHAT-ITS-TENANT-ALREADY-HOLDS` | A place that handed work home before it marked what its tenant took asks its tenant, once, which of its unmarked records it holds as the place's, and marks those; nothing is handed again for it, and what the tenant does not hold stays unmarked. The place keeps how far it has asked, so a restart neither asks again nor starts over, and a tenant that cannot answer is said beside what stays on the place. | PROVEN |
| `REQ-DBO-SYNC-WHAT-A-PLACE-HOLDS-ALONE-IS-THE-WORK-ITS-TENANT-DOES-NOT-HOLD` | What a place holds alone counts the versions retention waits on: those of the types its declaration bounds that no mark covers and that came from nowhere else. What no declaration bounds — the store's own housekeeping, lanes, runs and declarations among it, and types declared to be kept — is said apart, as retention never lets go of it. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-KEEPS-ITS-FINISHED-WORK-ONLY-AS-LONG-AS-DECLARED-ONCE-ITS-TENANT-HAS-IT` | A place keeps its finished work only as long as it is declared to, once its tenant has it. A run the place hands home is marked held by its tenant as the tenant takes it, and one handed home before runs were marked is asked about by its key until the tenant says it holds it; over, and marked at its latest version, a run is let go with its history once the time its step keeps the runs it starts is over, or the operator's time where the step declares none, a week unless set. A run still open, not yet home, with an item still open, or named by open work is kept whatever its age. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-SAYS-WHAT-IT-HOLDS-AS-A-COUNT-AND-A-SIZE-WITH-WHEN-IT-GOES` | What a place holds is read as what it holds alone and what it holds that is held elsewhere and not yet let go, each by type and in total as versions and the bytes their payloads take as stored. Beside what is held elsewhere is the soonest any of it may go, and beside both when retention last swept the tenant on the node and when it next sweeps. The node's row says it to the deployment's token, the fleet reading carries it, and code on the place reads it in-process. It is read in one pass, cheap enough to read every few minutes. | PROVEN |
| `REQ-DBO-SYNC-A-RECORD-WHOSE-IDENTITY-IS-INTERNAL-IS-KNOWN-BY-ITS-ID-ALONE` | A record whose type's identity is internal is known by its id alone, wherever it travels: its identifiers are labels, which several records may share, and no store claims it by one — not the tenant taking a place's record home, nor a reference a place's record makes to it. Only the configuration keys its own declarations of such a type by their first identifier, as a declaration has no id. A type identified by its identifiers is claimed by its declared systems as before. What a tenant declined of a place's records as its own before it knew them so goes home once: the place hands again what its tenant's trail says it kept on the place, and the tenant takes those it now would. The place keeps how far it has handed them, so a restart neither hands them again nor starts over. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-HEARS-WHAT-ITS-TENANT-DID-NOT-TAKE` | A tenant's answer to what a place handed says each record it kept on the place, and the record of its own it holds instead. The place notes them beside its records, and says beside what it holds alone how many stay with it so, of which types and since when, on the node's row and in the operator's fleet reading; the node's account of what of a place's work stays with it names their types. A record the tenant later takes is no longer counted. | PROVEN |
| `REQ-DBO-SYNC-WORK-A-TENANT-HANDS-A-PLACE-BRINGS-WHAT-IT-NAMES` | Work a person at a tenant starts over a record one of its places made is performed at that place, or at the place the request names. The place takes it on its next round with every record its slots and item name that it does not hold, keeps those for as long as the work is open, and lets them go when it ends; the run's ending goes home as the tenant's own run, which says which place performs it. Nobody at the tenant takes it in the meantime. | PROVEN |
| `REQ-DBO-SYNC-A-RUN-HANDED-TO-A-PLACE-NEVER-WAITS-SILENTLY-FOR-AN-INPUT` | A run a tenant hands to a place whose slot refers to a record neither the place holds nor the tenant handed ends failed on the place, naming the slot and the record, and the tenant's run ends failed with the same words. It is never left ready for an input nothing will bring. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-DOES-NOT-LET-GO-OF-WHAT-ITS-OPEN-WORK-NAMES` | Retention keeps any record a run still open on the node names, by its item or a slot, whatever the bound and whatever marks it held elsewhere, until that run ends. A place never loses what its work still needs. | PROVEN |
| `REQ-DBO-SYNC-WORK-A-PERSON-STARTS-THAT-A-PLACE-PERFORMS-IS-PERFORMED-THERE` | Work a person starts at a tenant, in a role or not, that one of its places performs is offered to that place's runners, on the place's work feed, as its own work is. Nobody at the tenant holds it meanwhile, the person who asked among them; it is recorded as asked for by that person and answers them how it ended. An application starting work names the place that performs it as the step door takes it. | PROVEN |
| `REQ-DBO-SYNC-A-RUN-HANDED-TO-A-PLACE-HELD-AT-ITS-TENANT-ENDS-SAYING-SO` | A run a tenant hands to a place that somebody at the tenant holds as it arrives ends failed on the place, naming who holds it, and the tenant's run ends failed with the same words. Nobody at the place may take it, and it is never left ready for them. | PROVEN |
| `REQ-DBO-SYNC-WORK-ON-A-PLACE-BRINGS-BACK-WHAT-IT-LET-GO-OF` | Work open on a place that names, by its item or a slot, a record the place let go of, as its tenant holds it, brings the record back from the tenant on the place's next round, however the work was started. The place keeps it while the work is open, lets it go when the work ends, and brings it again for any later work. The tenant hands a place back only records that place handed it. | PROVEN |
| `REQ-DBO-SYNC-A-RUN-ON-A-PLACE-NEVER-WAITS-SILENTLY-FOR-WHAT-IT-LET-GO-OF` | A run open on a place and held by nobody, naming a record the place does not hold and its tenant does not hold as the place's, ends failed on the place, naming the slot and the record. It is never left ready for an input nothing will bring. | PROVEN |
| `REQ-DBO-SYNC-A-RUN-ON-A-PLACE-OVER-WHAT-IT-LET-GO-OF-RUNS-AS-IF-IT-HAD-KEPT-IT` | A run on a place over a record the place let go of runs as if the place had kept it: its slot fills from the record as the place holds it again. A runner asking for it before the record is back is handed nothing, and the run is held back, naming the slot and the record it waits for, until the record comes, when it is ready again at once. When the work that brought a record ends, the record stays if that work changed it on the place, as the place's own under its retention, or if other work open on the place names it. A slot nothing will fill ends the run failed, naming the slot and the record, on the place and at its tenant. | PROVEN |
| `REQ-DBO-SYNC-WHAT-WAS-SAID-OF-A-PLACES-WORK-GOES-HOME-WITH-IT` | Who moved a place's work, when and why reaches its tenant with that work: each act said of a run the place hands home — taken, refused, a stage reached, ended — is listed at home under that run as the place recorded it, by whom, at the time it was said there and with what was said. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-HANDS-THE-WORK-OF-A-STEP-DECLARED-AFTER-IT-CAME-UP` | A place hands home the runs of the processes its tenant declares steps of as its declaration stands each round, not as it stood when the place came up: a step declared since is handed like any other. The runs of its process the place already held, which its position home had passed over and its work feed may have let go of, are handed from its store in the round after it is declared, each once, and not again after a restart. | PROVEN |
| `REQ-DBO-SYNC-A-PLACE-SAYS-WHAT-OF-ITS-WORK-STAYS-WITH-IT` | A place says when work of its own stays with it rather than going to its tenant, and why: runs of a process its tenant declares no step of, naming the process, or a tenant that declares no step at all. It says so once, and again when why changes, and an operator reads the same account from the node; the store's own housekeeping stays without a word. | PROVEN |
| `REQ-DBO-SYNC-A-PERSON-LETS-A-LOCAL-OVERRIDE-GO` | At a place, a person holding the configuration scope lets local records go that stand in front of the origin's versions: one, several, or every one of a type under a dependency. What would go is listed first, each record by type and what it is called beside what the origin holds instead. Letting go deletes each through the tenant's store under the person who asked, recorded and disciplined as any delete is, and the origin's parked versions apply. A record the person did not name keeps shadowing. Refused away from a place, and for a record that holds nothing back. | PROVEN |
| `REQ-DBO-SYNC-LETTING-AN-OVERRIDE-GO-SAYS-WHAT-IT-WAS-FOR` | Letting local overrides go at a place is one run, and each delete names it as every other change at a place names the run that made it. The caller may say what it is for, a piece of work and the order it acts on, and the run carries that as given; without it the run is still there. The answer names the run, so from a deleted record's trail a reader reaches the run, and from the run what it was for. | PROVEN |
| `REQ-DBO-PROC-A-LANE-IS-ATTACHED-WHILE-THE-APPLICATION-RUNS` | A worker holds a lane from the moment its application attaches one, with a credential asked for on every call and written down nowhere, and lets it go when told. While it holds the lane it can keep a place of that tenant up to date or stop, and stopping withdraws the place's link and nothing else: the lane goes on carrying work. | PROVEN |
| `REQ-DBO-PROC-A-PARTICIPANT-BEHIND-ITS-FEED-STILL-FINDS-ITS-WORK` | A participant finds the work ready for its steps however far its cursor is behind on the work feed, which carries the store's own work as much as anybody's: a poll that finds it behind asks for what is ready at its steps and moves its cursor to the head, so a run started behind millions of events is offered on the next poll, and what is started after it is read from the feed as before. | PROVEN |
| `REQ-DBO-PROC-THE-LANE-HAS-TWO-BOUNDS` | What moves between two replicas of one tenant has two bounds, deliberately different: declarations by type — the tenant's own definitions, none of it about anybody — which travel as every version of the types asked for since the peer's position, filed under their source, read-only there, shadowed by a local override and never revoked by work; and patient data by work, which arrives with a task and leaves with it. What a run produced travels with the run as a copy that outlives it. A type the lane does not admit is refused by name, never quietly left out. | PROVEN |
| `REQ-DBO-PROC-A-RECORD-A-PLACE-SENDS-HOME-IS-ANNOUNCED-AT-HOME` | A record a place produced and sent home is a change at home, announced as any change is: whoever watches the tenant's changes — an observer, a subscription, a change feed — is told of it, at the version and the moment the place recorded. Only a restore is not announced. What is announced at home does not travel back out on the lane: not to the place it came from, nor to another, unless its type is one the lane sends anyway. | PROVEN |
| `REQ-DBO-PROC-WORK-DRIVEN-ARRIVAL-AND-EXPIRY` | A record travels to a replica because a piece of work names it, and is removed when no open run there still names it. Work-driven arrival without work-driven expiry is a replica accumulating a register one task at a time. | PROVEN |
| `REQ-DBO-PROC-MIRRORED-RUNS-ARE-FILED-BY-SOURCE` | A run arriving from another replica of the same tenant is stored under that replica, beside the local run of the same key rather than on top of it. | PROVEN |
| `REQ-DBO-PROC-AUDIT-REPLICATES-AS-RECORDED` | A replica's audit entries reach its peer as that replica recorded them — original actor, original time, and the replica named — and the arrival writes no second trail. Direct writes to the audit type stay refused for every caller; the replication lane is admitted through one narrow port that can express no other write, and a re-delivered entry lands exactly once under the source's own identity. | PROVEN |
| `REQ-DBO-PROC-LANE-APPLY-IS-REPLAY-AND-REORDER-SAFE` | What a peer sends applies once however often it is sent, and a batch arriving behind a newer one does not put the older version back. The comparison is the source version, so neither property depends on the transport being careful. | PROVEN |
| `REQ-DBO-PROC-LANE-EPOCH` | A lane carries an epoch, and a peer resuming a cursor issued by another lane instance is refused rather than replayed — a replica restored from a copy looks healthy while resuming a position that no longer means anything. | PROVEN |
| `REQ-DBO-FEED-PUSH-ACK-RESUME` | Push consumers acknowledge with the cursor; any interrupted stream resumes from the last acknowledged position. | PROVEN |
| `REQ-DBO-FEED-IDEMPOTENT-DELIVERY` | Delivery is at-least-once with idempotent apply by identity and version. | PROVEN |
| `REQ-DBO-FEED-A-FEED-LETS-GO-OF-WHAT-EVERY-READER-HAS-READ-PAST` | A feed's outbox lets go of the events every reader has read past, its named consumers and each replication lane alike, and nothing any of them has not: a reader that has read nothing holds all of it, so no reader ever finds a gap. A reader that stopped holds the feed where it stopped, the tenant says which once it has stood still a week, and dropping it at the tenant's maintenance door lets the rest go. | PROVEN |
| `REQ-DBO-PROC-WHAT-THE-SUBSTRATE-KEEPS-OF-FINISHED-WORK-IS-BOUNDED` | What the store's durable substrate keeps of its finished work is bounded, whatever the store has done. A door lets go of the generations it has spent, with everything each recorded, as it opens the next, keeping the one before, and its askers find it all the same; every other workflow the store started is let go a set time after it succeeded, failed or was cancelled, a day unless the operator sets another, a batch at a time. Work still pending or enqueued is kept whatever its age. | PROVEN |
| `REQ-DBO-TEN-WHAT-A-TENANT-CARES-ABOUT-IS-EDITABLE` | What a tenant streams from another tenant can be added to and taken away while it serves. A dependency declared today catches up from the upstream's whole history; one no longer declared stops delivering, and the copies it already brought stay, because they are what this tenant answers from. A dependency on a tenant that is not up yet is a wait rather than a teardown: nothing that was serving stops serving because somebody named an upstream before it arrived. | PROVEN |
| `REQ-DBO-ZONE-AN-UNSERVABLE-ZONE-IS-SAID-AT-BRING-UP` | A tenant whose zone did not survive the trip to its face does not come up, and says which definition was lost and what it was built on. Refused rather than degraded: the tenant would otherwise serve the part of the zone that survived, which looks exactly like serving the zone. A zone is a set of rules somebody is relying on being applied, and most of one is not a smaller promise but a different one nobody agreed to. A tenant on the zone's own face is unaffected, because nothing was converted and nothing can have been lost. | PROVEN |
| `REQ-DBO-ZONE-WHAT-CONVERSION-CANNOT-CARRY-IS-REFUSED-BY-NAME` | A definition converted to another face is judged on that face rather than trusted because it converted. Converting downward loses what the older version cannot say, and a structure built on a resource that version never had comes out well-formed and standing on nothing — it loads, and nothing can be validated against it. So the projection, the one tenant holding both the converted definitions and the face they were converted into, names every definition whose base that face does not carry, and says which base it lost. Named rather than counted: a count says a zone is partly unservable and leaves somebody to find out which part. | PROVEN |
| `REQ-DBO-ZONE-A-ZONE-IS-SERVED-TO-A-FACE-THROUGH-ONE-PROJECTION` | A zone's definitions and records reach the tenants of a face it was not written in through one projection per zone per face: a tenant that takes the zone and stands on the target face, so the conversion happens once rather than once per tenant. A zone serving a face it was written in has no projection, because there is nothing to convert and one would be a hop, a database and a second copy for nothing. Nobody declares them — they follow from a zone's version and the faces of the tenants that asked for it — and a tenant's declaration still names the zone, since which projection serves it follows from its own face and is not a tenant's to know. | PROVEN |
| `REQ-DBO-FEED-LEAN-WIRE-OPTION` | Planned — Between DBO-speaking parties, feeds stream lean frames; FHIR Bundles are assembled only at the FHIR surface. | PLANNED |

Coverage: {PROVEN=71, PLANNED=1} — a leg marked PLANNED cites a promise that exists and is not yet cited by any test.
<!-- story:end -->

## What the store cannot do yet

- **The store builds no channel.** It hands a caller a batch and accepts one
  back; something outside carries the bytes, authenticates and reconnects. A
  network is somebody's job and not a dependency of the store working, which
  is right and also means there is nothing here to configure.
- **Moving work between places is a person's act.** A replica that dies
  holding work it authored keeps that work until it returns. Nothing infers
  from a slow link that the other side should take over.

## Open decisions

- **What a zone should do when a dependent declares a type it does not
  publish.** Today the dependent simply receives nothing, which is
  indistinguishable from an upstream that has not published yet.
