**Building, 2026-12-10. A tenant's origin is to ask one of its places a short question and have the answer within
about a second — a person searching a subject in a system only that place reaches, a device's state now — without a
run, nothing of the question or the answer kept, each call checked at the place and recorded on its trail. A call is a
step the tenant declares answered live (2), carried over a request the place holds open at its origin and answered
within five seconds, or the asker told at once the place is not connected (3), and answered only for a person the
place checked itself against its origin's keys (4), and only within what its step declares — the step answered live,
the asker's to take, its purpose agreed, its slots only, its declared fields back (5), every call on the place's
trail as the person who asked (6), at most thirty of one kind a minute from one person (7). Next: the proof on two
nodes (8).**

# Live calls to a place

Issue: none yet.

## Where it stands

Everything that crosses between a tenant's origin and its places today is pulled by the place: it polls its origin
over plain HTTP (`HttpLane`, the verbs in `LaneVerbs`), reads its feeds through `Origin`, and pushes its trail home
(`TrailPusher` → `PlaceTrails`). `Lanes` states the stance: there is no channel, and the store never opens a
connection outwards. Work crosses as runs: guaranteed, retried, recorded, seconds apart.

A question a person types and refines is not work. Run per search, it would be slow and would keep what was asked and
answered; asked of the place's own pages, it is not where the person works. This item adds a second, narrower crossing
beside the lane: the origin asks, the place answers in the same exchange, and the only thing kept is an audit entry
saying that the call happened.

What exists to build on:

- **The register's standing at a place**: `RegisterStanding.now().permits(purpose)`, read at a place from the
  replicated `authorisation` feed (`StandingWatch`); a tenant's own step naming a purpose is a row of its own
  (`FleetRegister.own`).
- **Trusting another authority's tokens**: `TenantAuthority.trust(issuer, jwks, admits, people)`, as a managed tenant
  trusts its provider's authority. A place's authority signs with its own keys only (`ensureSigningKey` on every node)
  and signs people in with a handed PIN verifier; it verifies no token its origin issued.
- **Who may take a step**: a person's `PractitionerRole`s reach steps as `work/<step>` scopes through `RoleGrant`s,
  checked by `StepSurface.claim`.
- **An entry on a place's trail that goes home**: `AuditProjection.Recorder.recordCustom`, carried by `TrailPusher`
  and replayed once at the origin (`SYNC_WHAT_WAS_SAID_OF_A_PLACES_WORK_GOES_HOME_WITH_IT`).
- **A carrier of asks and answers**: `StreamCarrier`, with WebSocket carriers in the sample applications — worker to
  tenant, through the servlet container, never in core.

What does not exist: any connection a place holds open to its origin, any way for an origin to ask a place, a rate
limiter, a WebSocket endpoint in core (its server is the JDK's `HttpServer`, which speaks none).

## The sequence

| # | Step | State |
|---|------|-------|
| 1 | **The decision record**: a place holds a connection to its origin for calls, opened by the place as its lane is, carried by an SPI so core opens nothing; long-held plain HTTP against a WebSocket | **DONE** 2026-12-08 — [decision 014](../../arc42-009-architecture-decisions/014-a-place-holds-a-request-open-for-calls.md): long-held plain HTTP |
| 2 | **A call is a step**: a step the declaration holds answers live (its slots the fields in, its answer's fields declared), so who may ask is the step's scopes, and the purpose its slot serves is its register row (step 2 of the register work, built) | **DONE** 2026-12-08 — `live: {answers: [...]}` on a step (`TenantSpec.Step.Live`); one that writes, starts, retries, lasts, is automated, awaits, is handed on or lets its holders start work is refused where it was written; its purpose is a register row as for any own step (`PROC_A_STEP_ANSWERED_LIVE_ONLY_READS`, `AStepAnsweredLiveOnlyReadsTest`) |
| 3 | **The carrier**: the place opens and holds the connection, re-opens it when it drops; the origin's door accepts it with the place's lane credential; calls by key, an answer within 5 seconds or the asker is told the place did not answer | **DONE** 2026-12-10 — the `calls` verb on the lane's door, admitted by the place scope; the origin's `PlaceCalls` (per place, the request held and the calls waiting, in memory) asked through `DboTenants.calls` or the `PlaceCalls` service; the place's `CallLine` through its `Origin.calls()`, opened while something answers a kind (`Calls.Answerer`, a registered service), re-opened after a drop waiting 1 s doubling to 60 s (`SYNC_A_PLACE_ANSWERS_ITS_ORIGINS_CALL_WITHIN_SECONDS`, `SYNC_A_CALL_TO_A_PLACE_THAT_CANNOT_ANSWER_IS_TOLD_SO`, `SYNC_A_PLACE_HOLDS_ITS_LINE_FOR_CALLS_AGAIN_AFTER_IT_DROPS`; `AnOriginsCallIsAnsweredOverTheLineAPlaceHoldsTest` over a real door and `HttpLane`, mutation-checked) |
| 4 | **The person verified at the place for calls only**: the place's authority trusts its origin's authority's keys for the call surface — never as a sign-in on the place's own pages | **DONE** 2026-12-10 — a call carries the token its origin signed the asker in with; the place fetches its origin's issuer and keys over its own link (the `callers` verb, a place's credential only) and checks the token itself (`OriginCallers`: its signature, issuer and expiry, no refresh token, a practitioner rather than a system), answering nobody it cannot check and telling the answerer who asked (`Calls.Asker`). `OriginCallers` is never registered with the place's authority, so the origin's people sign in on none of its pages — by construction here; step 8 proves it on the harness's two nodes (`SYNC_A_PLACE_ANSWERS_ONLY_A_PERSON_ITS_ORIGIN_SIGNED_IN`; `ACallsAskerIsCheckedAgainstItsOriginsKeysTest`, `AnOriginsCallIsAnsweredOverTheLineAPlaceHoldsTest`, mutation-checked) |
| 5 | **The membrane**: the kind declared at the place, the person's scope for its step and a role they hold, the register permitting its purpose, a rate per person and kind; the answer cut to its declared fields | **DONE** 2026-12-10 — `CallMembrane` in front of every answerer at a place, read at each call: the kind a step the place's declaration answers live, the asker's scopes covering it (`work/<step>` or its process's, which a role they hold grants), every register row of the step standing as the place holds the register, only the step's slots asked; the answer cut to `live.answers`. The rate is step 7's (`PROC_A_CALL_IS_ANSWERED_ONLY_WITHIN_WHAT_ITS_STEP_DECLARES`; `ACallIsAnsweredOnlyWithinWhatItsStepDeclaresTest`, mutation-checked) |
| 6 | **The audit entry**: for every call answered or refused — who, in which role, which kind, when, the outcome, how many matched, the subject named only by the answering system's own reference — on the place's trail, home with the rest | **DONE** 2026-12-10 — the place's `CallLine` tells a `Calls.Trail` how each call ended (answered, refused — unchecked asker, no answerer, or the membrane's `Calls.Refused` — or failed); `CallTrail` records it on the place's own recorder as the person who asked (`unchecked-caller` where nobody could be checked), code `call`, with the kind, roles, outcome, reason, how many matched and the subject the answerer named (`Calls.Answer`) — never the slots or the answer's fields; a call the trail cannot take is not answered. Home with the rest of the trail as every custom entry goes (`SYNC_WHAT_WAS_SAID_OF_A_PLACES_WORK_GOES_HOME_WITH_IT`, its basis) (`SYNC_EVERY_CALL_TO_A_PLACE_IS_ON_ITS_TRAIL`; `EveryCallToAPlaceIsOnItsTrailTest`, `AnOriginsCallIsAnsweredOverTheLineAPlaceHoldsTest`, mutation-checked) |
| 7 | **A rate limiter**: per person and kind at the place, refusing past it, the refusal on the trail | **DONE** 2026-12-10 — `CallRate` in the membrane, first of its checks: thirty calls of one kind per person in any sliding minute, every call counted refused or not, past it refused (`Calls.Refused`, so on the trail as refused); counted in memory per place and kept across its line re-opening (`SYNC_A_PERSON_ASKS_A_PLACE_ONLY_SO_OFTEN`; `APersonAsksAPlaceOnlySoOftenTest`, mutation-checked) |
| 8 | **Proof on a harness origin and place**, a promise per behaviour, naming no consumer — among them that the origin's people sign in on none of the place's pages | NEXT |

Critical path: 8.

## Decisions

- **Thirty calls of one kind a minute from one person, counted in memory** (2026-12-10, assumed): enough for a person
  typing and refining a search, not for a script; a count kept on disk would write at every call, which a call is
  never to do. Fixed for now; a step may come to declare its own.
- **A call the trail cannot take is not answered** (2026-12-10, assumed): every call is to be on the place's trail, so
  a place whose recorder refuses answers nothing rather than answering unrecorded.

- **Calls only read; work writes.** What changes data stays a run, guaranteed and recorded; a call is fast and kept
  nowhere.
- **A call waits 5 seconds**, then the asker is told the place did not answer.
- **Calls have a connection of their own beside the lane**: the lane catches up in sweeps that can run long, and a call
  waiting a second must never queue behind one; either may fail without the other.
- **The audit entry names the subject by the answering system's own reference**, never by an identifying code or name,
  so the identity stays where it is held and the trail can still say who looked at whom there.
- **A role per kind, and the tenant's agreed purpose behind it**: each kind names who may ask it, and the place refuses
  a kind whose purpose the tenant has not agreed.
- **The place opens the connection and holds a plain HTTP request open; the origin answers it with a call**
  (decision 014): the store's server speaks no WebSocket and a place's network passes plain HTTP; one round trip more
  per call is within its five seconds. A WebSocket carrier may come later behind the same SPI.

## Traps

- **A held request holds a handler thread**: the store's servers run every exchange on a virtual thread, which is
  what makes a request per place affordable; a server given a bounded pool would run out of threads with its places.
- **The answerer is a host's service, not the step's own**: a place answers a kind through `Calls.Answerer`, behind
  the membrane; a kind with no answerer is told at once its place is not connected, as one the place does not answer.
- **A role is checked through the scope it grants**: the membrane asks whether the asker's scopes cover the step,
  which the roles they hold at the origin grant; the roles themselves travel to the answerer, unchecked here.
- **A live step with no register row is refused**: a step stands only where it has rows and all of them stand, so a
  step answered live names the purpose it serves or is never answered.
- **The origin's keys are fetched again at most every half minute**: a token signed with a key the place has not seen
  is refused until then, so an origin turning to a new key may see a call or two refused.
- **A place answering no kind holds no line**: `CallLine` opens only while something answers, so an origin asking
  such a place is told at once it is not connected.

- **The store's stance is that it holds no channel** (`Lanes`): this item changes it, so the decision record says so
  in as many words, and the carrier stays outside core as every network transport does.
- **A place verifies no token its origin issued**: its keys are its own and not replicated. Trusting the origin for
  calls must not become a sign-in on the place's pages.
- **The JDK `HttpServer` speaks no WebSocket**: a WebSocket carrier lives only in an assembly with a servlet container;
  long-held HTTP works on the shared server as the lane does.
- **A place's counts live in memory**: a restart forgets them, letting at most one more minute's calls through; the
  planned `TEN_FAIRNESS_QUOTAS` is not this.

## Not done here

- Writes over a call.
- A place asking its origin, or one place asking another.
- A place's own pages asking the same kinds locally while its origin is away.

## Proof

`./gradlew :core:dbo-tenant:test --tests '*AStepAnsweredLiveOnlyReadsTest'` — a call declared, and refused where it
would keep anything. `./gradlew :core:dbo-runner:test --tests '*AnOriginsCallIsAnsweredOverTheLineAPlaceHoldsTest'` —
a call carried over a real door and answered, refused, given up on, and its line opened again. The model for the harness: `ASecondPlaceComesUpFromItsOriginIT` (two nodes, the place on its own Postgres,
the lane credential, a sync round).
