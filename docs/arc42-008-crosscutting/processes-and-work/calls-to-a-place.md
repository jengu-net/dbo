# Calls to a place

A tenant's origin asks one of its places a short question and has the answer in the same exchange: a person
searching a subject in a system only that place reaches, a device's state now. A call is not work. It is not a run,
it is never retried, and nothing of the question or the answer is kept; what is kept is an entry on the place's
trail saying that it happened.

## A call is a step answered live

The tenant declares the question as a step with `live: {answers: [...]}`: its slots are what it is asked with, its
answers the fields that come back, and the purpose its slot serves is a row of the tenant's register as for any of
its own steps. A step answered live only reads. One that would write, start, retry, last, be automated, await, be
handed on or let its holders start work is refused where it was written (REQ-DBO-PROC-A-STEP-ANSWERED-LIVE-ONLY-READS).

## The place holds a request open

The place opens the connection, as it opens its lane: the origin never connects to a place
([decision 014](../../arc42-009-architecture-decisions/014-a-place-holds-a-request-open-for-calls.md)). It posts the
`calls` verb to its origin's lane door with the kinds it answers, and the origin holds that request until a call for
the place arrives or a quiet interval passes. The place sends its answer with its next request. The request is the
place's alone, beside the lane's, so a call never waits behind a sweep; only a credential holding a place holds one.

At the origin, `PlaceCalls` keeps per place the request held and the calls waiting, in memory. An asker is answered
within five seconds, told at once that a place holding no request is not connected, or told after five seconds that
the place did not answer (REQ-DBO-SYNC-A-PLACE-ANSWERS-ITS-ORIGINS-CALL-WITHIN-SECONDS,
REQ-DBO-SYNC-A-CALL-TO-A-PLACE-THAT-CANNOT-ANSWER-IS-TOLD-SO). A host asks through `DboTenants.calls(tenant)` or the
tenant's `PlaceCalls` service. At the place, `CallLine` holds the request through its `Origin.calls()`, while
something answers a kind, and opens it again when it drops, waiting a second and doubling to a minute
(REQ-DBO-SYNC-A-PLACE-HOLDS-ITS-LINE-FOR-CALLS-AGAIN-AFTER-IT-DROPS).

## Who asked, checked at the place

A call carries the token the origin signed its asker in with. The place fetches its origin's issuer and keys over its
own link (the `callers` verb) and checks the token itself — its signature, issuer and expiry, no refresh token, a
practitioner rather than a system — and answers nobody it cannot check (REQ-DBO-SYNC-A-PLACE-ANSWERS-ONLY-A-PERSON-ITS-ORIGIN-SIGNED-IN).
The check, `OriginCallers`, is the place's for calls alone and is never registered with its authority: a person the
origin signed in signs in on none of the place's pages.

## What every call passes

Before anything at the place answers it, a call passes `CallMembrane`, read at each call
(REQ-DBO-PROC-A-CALL-IS-ANSWERED-ONLY-WITHIN-WHAT-ITS-STEP-DECLARES,
REQ-DBO-SYNC-A-PERSON-ASKS-A-PLACE-ONLY-SO-OFTEN):

- **the rate**: at most thirty calls of one kind from one person in any minute, every call counted, refused or not;
- **the step**: the kind is a step the place's declaration answers live;
- **the person**: their scopes cover the step — `work/<step>`, or its process's — which the roles they hold grant;
- **the register**: every row of the step stands, as the place holds its register, so a step answered live names
  the purpose it serves or is never answered;
- **the slots**: it is asked only with the step's own slots.

What comes back is cut to the fields the step declares. A host answers a kind through `Calls.Answerer`, a registered
service, behind the membrane.

## Every call on the place's trail

Every call, answered or refused, is recorded on the place's own trail as the person who asked (`unchecked-caller`
where nobody could be checked), under the code `call`: the kind, their roles, the outcome and why, how many it
matched and whom it was about by the answering system's own reference, which an answerer gives through
`Calls.Answer`. Never the slots, never the answer's fields. The entry goes home with the rest of the place's trail
(REQ-DBO-SYNC-EVERY-CALL-TO-A-PLACE-IS-ON-ITS-TRAIL). A call the trail cannot take is not answered.

## Decided

- **Calls only read; work writes.** What changes data stays a run, guaranteed and recorded.
- **A call waits five seconds**, then the asker is told the place did not answer.
- **A connection of its own beside the lane**: the lane catches up in sweeps that can run long, and either may fail
  without the other.
- **The subject named by the answering system's own reference**, never an identifying code or name, so the identity
  stays where it is held and the trail can still say who looked at whom.
- **A call the trail cannot take is not answered** (assumed): every call is to be on the trail.
- **Thirty calls of one kind a minute from one person, counted in memory** (assumed): enough for a person typing and
  refining a search, not for a script; a count on disk would write at every call. A step may come to declare its own.

## Traps

- **A held request holds a handler thread.** The store's servers run every exchange on a virtual thread, which makes
  a request per place affordable; a server given a bounded pool runs out of threads with its places.
- **The origin's keys are fetched again at most every half minute.** A token signed with a key the place has not
  seen is refused until then, so an origin turning to a new key may see a call or two refused.
- **The vouching is read from the authority serving the tenant when asked**, not the one it came up with: a tenant
  brought up again has an authority of its own, and the registry outlives it.
- **A role is checked through the scope it grants.** The roles themselves travel to the answerer, unchecked.
- **A place's counts live in memory.** A restart forgets them, letting at most one more minute's calls through.
- **The FHIR view of a call's entry shows its code and who, not its detail.** The kind, outcome and subject are on the
  stored entry.

## Not done

- Writes over a call.
- A place asking its origin, or one place asking another.
- A place's own pages asking the same kinds locally while its origin is away.
