package cloud.jengu.dbo.runner.http;

import cloud.jengu.dbo.runner.transport.LaneVerbs;

import cloud.jengu.dbo.core.api.StoredObject;
import cloud.jengu.dbo.core.process.StepDeclaration;
import cloud.jengu.dbo.core.wire.RecordWire;
import cloud.jengu.dbo.runner.Lane;
import cloud.jengu.dbo.runner.Wakeups;
import cloud.jengu.dbo.work.Declarations;
import cloud.jengu.dbo.work.Executor;
import cloud.jengu.dbo.work.Run;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A tenant's lane, held by a host on the far side of some wire.
 *
 * <p>The verbs as bodies and answers, over whatever carries them. HTTP is one
 * carrier and the store's own stream is another; this class is what makes a
 * runner unable to tell, because the verbs are encoded once and the carrier
 * only moves bytes. A verb that only one carrier could serve does not belong
 * on the lane, and this is where that would show.
 *
 * <p><b>Two things are answered without asking.</b> {@link #tenant()} and
 * {@link #identity()} are what this lane was built with, so they cost no
 * round trip and cannot fail while the link is down. Everything else is a
 * verb.
 *
 * <p><b>A refusal arrives as a refusal.</b> The far side answers with the
 * lane's own reason and this rethrows it, so a run this identity has not
 * claimed reads here exactly as it reads in-process. A link that is simply
 * down throws too, and says so differently — the two need different
 * recovery, and a lane that returned an empty list for both would hide the
 * one that is worth fixing.
 */
public class WireLane implements Lane {

    /** What a carrier answers: a status in HTTP's vocabulary, and the envelope. */
    public record Reply(int status, String body) {}

    /**
     * Moves one verb's body across and brings the reply back; decides nothing
     * on the way.
     *
     * <p>Every verb waits for its answer. A runner says a declaration once and
     * believes it landed when the answer says so, so a carrier that could drop
     * one without saying would leave a worker declared nowhere.
     */
    @FunctionalInterface
    public interface Transport {
        Reply post(LaneVerbs verb, String body);
    }

    private final Transport transport;
    private final Set<String> boundTo;
    private final String tenant;
    private final String participant;
    private final Executor identity;
    /** The private half of this participant's enrolment keypair, or null for one that offered none. */
    private final java.security.PrivateKey holding;
    /** The private half of the key this participant signs its links with, beside {@code holding}. */
    private final java.security.PrivateKey signing;
    /** The head of each run's chain as this side last saw it: what the next link commits to. */
    private final Map<String, String> heads = new java.util.concurrent.ConcurrentHashMap<>();

    protected WireLane(Transport transport, String tenant, String participant, Executor identity,
            Set<String> boundTo, java.security.PrivateKey holding,
            java.security.PrivateKey signing) {
        this.transport = transport;
        this.tenant = tenant;
        this.participant = participant;
        this.identity = identity;
        this.boundTo = boundTo;
        this.holding = holding;
        this.signing = signing;
    }

    @Override
    public String tenant() {
        return tenant;
    }

    @Override
    public Executor identity() {
        return identity;
    }

    /**
     * Nothing, because plain HTTP has no way back: this lane asks and is
     * answered, and the far side holds no channel on which to say that work
     * appeared. A runner over one of these waits out its tick, which is what
     * every runner did before a lane could say anything at all.
     */
    @Override
    public Optional<Wakeups> wakeups() {
        return Optional.empty();
    }

    @Override
    public List<Run> poll(Set<String> steps, int limit) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.STEPS, RecordWire.encode(List.copyOf(steps)));
        body.put(LaneVerbs.LIMIT, limit);
        return RecordWire.decodeList(post(LaneVerbs.POLL, body), Run.class);
    }

    @Override
    public Optional<Run> claim(Run run, Duration holdFor) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        body.put(LaneVerbs.HOLD_FOR_MILLIS, holdFor.toMillis());
        return Optional.ofNullable(RecordWire.decode(post(LaneVerbs.CLAIM, body), Run.class));
    }

    @Override
    public Run checkpoint(Run run, Map<String, Long> counts, Duration holdFor) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        body.put(LaneVerbs.COUNTS, RecordWire.encode(counts));
        body.put(LaneVerbs.HOLD_FOR_MILLIS, holdFor.toMillis());
        return RecordWire.decode(post(LaneVerbs.CHECKPOINT, body), Run.class);
    }

    @Override
    public Run milestone(Run run, String milestone, Map<String, Long> counts,
            Duration holdFor) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        body.put(LaneVerbs.MILESTONE_NAME, milestone);
        body.put(LaneVerbs.COUNTS, RecordWire.encode(counts));
        body.put(LaneVerbs.HOLD_FOR_MILLIS, holdFor.toMillis());
        return RecordWire.decode(post(LaneVerbs.MILESTONE, body), Run.class);
    }

    @Override
    public void released(Run run, String reason, cloud.jengu.dbo.work.Failure failure) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        body.put(LaneVerbs.REASON, reason);
        if (failure != null) {
            body.put(LaneVerbs.FAILURE, failure.wire());
        }
        post(LaneVerbs.RELEASED, body);
    }

    @Override
    public Run refused(Run run, String because) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        body.put(LaneVerbs.REASON, because);
        return RecordWire.decode(post(LaneVerbs.REFUSE, body), Run.class);
    }

    @Override
    public void closed(Run run) {
        // A participant that signs closes with the head it commits to — the
        // last link it made or saw — without the runner having to know
        // chains exist.
        closed(run, signing == null ? null : heads.get(run.key()));
    }

    @Override
    public void closed(Run run, String head) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        if (head != null) {
            body.put(LaneVerbs.HEAD, head);
        }
        post(LaneVerbs.CLOSED, body);
        heads.remove(run.key());
    }

    @Override
    public Run committed(Run run, String head, List<cloud.jengu.dbo.runner.Outcome.Write> result) {
        return committed(run, head, result, List.of());
    }

    @Override
    public Run committed(Run run, String head, List<cloud.jengu.dbo.runner.Outcome.Write> result,
            List<cloud.jengu.dbo.runner.Outcome.Part> parts) {
        return committed(run, head, result, parts, null);
    }

    @Override
    public java.util.Optional<Run> partOf(Run run) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        Object answered = post(LaneVerbs.PART_OF, body);
        return answered == null ? java.util.Optional.empty()
                : java.util.Optional.of(RecordWire.decode(answered, Run.class));
    }

    @Override
    public Run committed(Run run, String head, List<cloud.jengu.dbo.runner.Outcome.Write> result,
            List<cloud.jengu.dbo.runner.Outcome.Part> parts,
            cloud.jengu.dbo.runner.Outcome.Said said) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        // As closed(): a participant that signs commits to the head it last
        // made or saw, whether or not the runner passed one.
        String committedTo = head != null ? head : signing == null ? null : heads.get(run.key());
        if (committedTo != null) {
            body.put(LaneVerbs.HEAD, committedTo);
        }
        body.put(LaneVerbs.WRITES, RecordWire.encode(List.copyOf(result)));
        if (!parts.isEmpty()) {
            body.put(LaneVerbs.PARTS, RecordWire.encode(List.copyOf(parts)));
        }
        if (said != null) {
            body.put(LaneVerbs.SAID, RecordWire.encode(said));
        }
        Run ended = RecordWire.decode(post(LaneVerbs.COMMITTED, body), Run.class);
        heads.remove(run.key());
        return ended;
    }

    @Override
    public void reopen(Run run, String because) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        body.put(LaneVerbs.REASON, because);
        post(LaneVerbs.REOPEN, body);
    }

    @Override
    public int releaseLapsed() {
        Object released = post(LaneVerbs.RELEASE_LAPSED, verb());
        return released instanceof Number n ? n.intValue() : 0;
    }

    @Override
    public void declare(Declarations.Declared declared) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.DECLARED, RecordWire.encode(declared));
        post(LaneVerbs.DECLARE, body);
    }

    /**
     * Asked, not told: a node refuses statistics over its limit, and a worker
     * that never heard so would go on sending what nobody reads.
     */
    @Override
    public void heartbeat(Map<String, Object> statistics) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.STATISTICS, RecordWire.encode(
                statistics == null ? Map.of() : statistics));
        post(LaneVerbs.HEARTBEAT, body);
    }

    @Override
    public void routes(java.util.List<cloud.jengu.dbo.work.Trackable> behind) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.BEHIND, RecordWire.encode(behind));
        post(LaneVerbs.ROUTES, body);
    }

    @Override
    public void introduce(StepDeclaration step) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.STEP, RecordWire.encode(step));
        post(LaneVerbs.INTRODUCE, body);
    }

    @Override
    public void withdraw(Declarations.Declared declared) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.DECLARED, RecordWire.encode(declared));
        post(LaneVerbs.WITHDRAW, body);
    }

    @Override
    public Map<String, java.util.List<StoredObject>> inputs(Run run) {
        if (holding != null) {
            // What this participant holds decides how its work arrives. The
            // far side refuses the clear verb to a keyed identity anyway;
            // asking sealed first is the runner not needing to know that.
            return open(sealed(run), run);
        }
        return inputsInTheClear(run);
    }

    /** The clear verb as such — what a keyless participant asks, and what a keyed one never does. */
    protected Map<String, java.util.List<StoredObject>> inputsInTheClear(Run run) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        // A LIST PER SLOT, because a slot may repeat. Walked rather than
        // decoded in one call: the answer is a map of LISTS, and asking the
        // wire for a map of one type reads each list as that type — which is
        // the flattening a repeat introduces, and it fails loudly rather than
        // quietly only because nothing can decode a list as a record.
        Map<String, java.util.List<StoredObject>> resolved = new LinkedHashMap<>();
        if (post(LaneVerbs.INPUTS, body) instanceof Map<?, ?> slots) {
            slots.forEach((slot, node) -> resolved.put(String.valueOf(slot),
                    RecordWire.decodeList(node, StoredObject.class)));
        }
        return java.util.Collections.unmodifiableMap(resolved);
    }

    @Override
    public cloud.jengu.dbo.work.SealedPayload identified(Run run, String reference,
            String purpose) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        body.put(LaneVerbs.REFERENCE, reference);
        body.put(LaneVerbs.PURPOSE, purpose);
        return RecordWire.decode(post(LaneVerbs.IDENTIFIED, body),
                cloud.jengu.dbo.work.SealedPayload.class);
    }

    @Override
    public byte[] secret(Run run, String name) {
        if (holding == null) {
            throw new IllegalStateException("a secret leaves the tenant only sealed, and "
                    + identity.name() + " holds no key to open one");
        }
        try {
            return sealedSecret(run, name).open(identity.name(), holding).payload();
        } catch (java.security.GeneralSecurityException unopened) {
            // Sealed to the key the tenant knows for this participant, which
            // is not the one it holds: its keys were made again since it was
            // enrolled, and the tenant has not been told.
            throw new IllegalStateException("the secret '" + name + "' was sealed to a key "
                    + identity.name() + " no longer holds: its keys were made again since it "
                    + "was enrolled, so ensure its client again with the keys it holds now",
                    unopened);
        }
    }

    @Override
    public cloud.jengu.dbo.work.SealedPayload sealedSecret(Run run, String name) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        body.put(LaneVerbs.SECRET_NAME, name);
        return RecordWire.decode(post(LaneVerbs.SECRET, body),
                cloud.jengu.dbo.work.SealedPayload.class);
    }

    @Override
    public cloud.jengu.dbo.work.SealedWork sealed(Run run) {
        return sealed(run, null);
    }

    @Override
    public cloud.jengu.dbo.work.SealedWork sealed(Run run, List<String> recipients) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        if (recipients != null) {
            body.put(LaneVerbs.RECIPIENTS, RecordWire.encode(recipients));
        }
        cloud.jengu.dbo.work.SealedWork work = RecordWire.decode(post(LaneVerbs.SEALED, body),
                cloud.jengu.dbo.work.SealedWork.class);
        // A router forwarding sealed work carries its routee's openings home
        // and closes on the head they leave; the manifest says where the
        // chain stands when the work leaves.
        if (work.manifest().head() != null) {
            heads.put(run.key(), work.manifest().head());
        }
        return work;
    }

    @Override
    public String opened(Run run, String reference, cloud.jengu.dbo.work.RunChain.Link link) {
        Map<String, Object> body = verb();
        body.put(LaneVerbs.RUN, RecordWire.encode(run));
        body.put(LaneVerbs.REFERENCE, reference);
        body.put(LaneVerbs.PREVIOUS, link.previous());
        body.put(LaneVerbs.LINK, link.link());
        if (link.author() != null) {
            // Who opened: this participant, or the routee whose signed link
            // it is carrying home.
            body.put(LaneVerbs.AUTHOR, link.author());
        }
        if (link.signature() != null) {
            body.put(LaneVerbs.SIGNATURE, link.signature());
        }
        String head = String.valueOf(post(LaneVerbs.OPENED, body));
        heads.put(run.key(), head);
        return head;
    }

    /** This side's link for an opening: computed here, signed here, committing to the head it holds. */
    private cloud.jengu.dbo.work.RunChain.Link linkFor(Run run, String reference) {
        String previous = heads.get(run.key());
        if (previous == null) {
            throw new IllegalStateException(tenant + ": '" + identity.name()
                    + "' holds no head for run '" + run.key() + "' to chain an opening to");
        }
        String link = cloud.jengu.dbo.work.RunChain.accessLink(previous, run.key(), reference,
                identity.name());
        String signature = signing == null ? null
                : cloud.jengu.dbo.core.api.seal.SigningKey.sign(
                        link.getBytes(StandardCharsets.UTF_8), signing);
        return new cloud.jengu.dbo.work.RunChain.Link("access", previous, link, identity.name(),
                reference, signature);
    }

    /**
     * Opens each document with the key held here and says so home, one
     * document at a time and the saying before the handing on: a document
     * the service receives is one whose opening the tenant already holds.
     */
    private Map<String, java.util.List<StoredObject>> open(
            cloud.jengu.dbo.work.SealedWork work, Run run) {
        Map<String, java.util.List<StoredObject>> resolved = new LinkedHashMap<>();
        // The manifest says where the chain stands; every opening from here
        // commits to that, then to the one before it.
        if (work.manifest().head() != null) {
            heads.put(run.key(), work.manifest().head());
        }
        for (cloud.jengu.dbo.work.SealedPayload payload : work.payload()) {
            StoredObject document;
            try {
                document = payload.open(identity.name(), holding);
            } catch (java.security.GeneralSecurityException cannot) {
                // Sealed to the key the tenant knows for this participant: one
                // it does not hold was made again since it was enrolled.
                throw new IllegalStateException(tenant + ": '" + identity.name()
                        + "' cannot open " + payload.reference() + " with the key it holds: "
                        + "it was sealed to a key " + identity.name() + " no longer holds, so "
                        + "its keys were made again since it was enrolled; ensure its client "
                        + "again with the keys it holds now", cannot);
            }
            opened(run, payload.reference(), linkFor(run, payload.reference()));
            // ACCUMULATED, not replaced. Payloads arrive in the order the
            // slot was filled, and a repeating slot is several of them under
            // one name — putting each would leave the last and lose the rest,
            // silently, which is the shape of defect a repeat introduces.
            resolved.computeIfAbsent(payload.slot(), slot -> new java.util.ArrayList<>())
                    .add(document);
        }
        return java.util.Collections.unmodifiableMap(resolved);
    }

    /**
     * One of the tenant's feeds, as a place of it reads them: over this lane's
     * carrier and credential, from the position the tenant keeps for this
     * participant.
     *
     * <p>A {@link cloud.jengu.dbo.core.api.feed.ChangeFeed}, so the engine that
     * keeps a dependent up to date reads it as it reads a feed beside it.
     * Only what that engine asks of a feed crosses: a read from where this
     * place stands, and an acknowledgement. The position is the tenant's to
     * keep, so the consumer the engine names is not sent — the participant
     * is the place, and the tenant names the position after it.
     *
     * @param domain {@link cloud.jengu.dbo.runner.transport.Place#RECORDS},
     *               {@link cloud.jengu.dbo.runner.transport.Place#DEFINITIONS} or
     *               {@link cloud.jengu.dbo.runner.transport.Place#AUTHORISATION}
     */
    public cloud.jengu.dbo.core.api.feed.ChangeFeed placeFeed(String domain) {
        return new PlaceFeed(domain, false);
    }

    /**
     * The tenant's definitions without what it took from its face root: for
     * a place that takes its face from a root of its own.
     */
    public cloud.jengu.dbo.core.api.feed.ChangeFeed definitionsWithoutTheFace() {
        return new PlaceFeed(cloud.jengu.dbo.runner.transport.Place.DEFINITIONS, true);
    }

    /**
     * The tenant this lane reaches, as a place of it reads it: its
     * declaration, its two feeds and what it authorised, on this lane's
     * carrier and credential. The credential must hold a place for any of it
     * to answer.
     */
    public cloud.jengu.dbo.runner.transport.Origin origin() {
        cloud.jengu.dbo.core.api.feed.ChangeFeed records =
                placeFeed(cloud.jengu.dbo.runner.transport.Place.RECORDS);
        cloud.jengu.dbo.core.api.feed.ChangeFeed definitions =
                placeFeed(cloud.jengu.dbo.runner.transport.Place.DEFINITIONS);
        cloud.jengu.dbo.core.api.feed.ChangeFeed withoutTheFace = definitionsWithoutTheFace();
        cloud.jengu.dbo.core.api.feed.ChangeFeed authorisation =
                placeFeed(cloud.jengu.dbo.runner.transport.Place.AUTHORISATION);
        cloud.jengu.dbo.runner.transport.Trail trail = new cloud.jengu.dbo.runner.transport.Trail() {
            @Override
            public Position position() {
                return positionIn(post(LaneVerbs.TRAIL_POSITION, verb()));
            }

            @Override
            public Position handed(String feed, List<Entry> entries, String through) {
                Map<String, Object> body = verb();
                body.put(LaneVerbs.FEED, feed);
                body.put(LaneVerbs.THROUGH, through);
                body.put(LaneVerbs.ENTRIES, RecordWire.encode(List.copyOf(entries)));
                return positionIn(post(LaneVerbs.TRAIL_PUSH, body));
            }
        };
        cloud.jengu.dbo.runner.transport.Handover work = new cloud.jengu.dbo.runner.transport.Handover() {
            @Override
            public Taken handed(Object batch) {
                Map<String, Object> body = verb();
                body.put(LaneVerbs.BATCH, batch);
                Map<?, ?> said = post(LaneVerbs.RUNS_PUSH, body) instanceof Map<?, ?> map
                        ? map : Map.of();
                return new Taken(
                        said.get(LaneVerbs.APPLIED) instanceof Number n ? n.longValue() : 0,
                        said.get(LaneVerbs.SKIPPED) instanceof Number n ? n.longValue() : 0,
                        named(said.get(LaneVerbs.REFUSED)), named(said.get(LaneVerbs.HELD)),
                        named(said.get(LaneVerbs.KEPT)));
            }

            @Override
            public List<String> holds(List<String> versions) {
                Map<String, Object> body = verb();
                body.put(LaneVerbs.VERSIONS, List.copyOf(versions));
                Map<?, ?> said = post(LaneVerbs.RUNS_HELD, body) instanceof Map<?, ?> map
                        ? map : Map.of();
                return named(said.get(LaneVerbs.HELD));
            }

            @Override
            public List<String> declined(String after, int limit) {
                Map<String, Object> body = verb();
                if (after != null) {
                    body.put(LaneVerbs.CURSOR, after);
                }
                body.put(LaneVerbs.LIMIT, limit);
                Map<?, ?> said = post(LaneVerbs.RUNS_DECLINED, body) instanceof Map<?, ?> map
                        ? map : Map.of();
                return named(said.get(LaneVerbs.DECLINED));
            }

            @Override
            public Object toPerform(String through) {
                Map<String, Object> body = verb();
                if (through != null) {
                    body.put(LaneVerbs.THROUGH, through);
                }
                Map<?, ?> said = post(LaneVerbs.RUNS_HANDED, body) instanceof Map<?, ?> map
                        ? map : Map.of();
                return said.get(LaneVerbs.BATCH);
            }

            @Override
            public Object brought(List<String> references) {
                Map<String, Object> body = verb();
                body.put(LaneVerbs.REFERENCES, List.copyOf(references));
                Map<?, ?> said = post(LaneVerbs.RUNS_BROUGHT, body) instanceof Map<?, ?> map
                        ? map : Map.of();
                return said.get(LaneVerbs.BATCH);
            }

            private static List<String> named(Object said) {
                List<String> named = new java.util.ArrayList<>();
                if (said instanceof List<?> listed) {
                    listed.forEach(one -> named.add(String.valueOf(one)));
                }
                return named;
            }
        };
        cloud.jengu.dbo.runner.transport.Calls calls = new cloud.jengu.dbo.runner.transport.Calls() {
            @Override
            public java.util.Optional<cloud.jengu.dbo.runner.transport.Call> hold(
                    java.util.Set<String> kinds, cloud.jengu.dbo.runner.transport.CallAnswer answered) {
                Map<String, Object> body = verb();
                body.put(LaneVerbs.KINDS, List.copyOf(kinds));
                body.put(LaneVerbs.QUIET_MILLIS,
                        cloud.jengu.dbo.runner.transport.PlaceCalls.QUIET.toMillis());
                if (answered != null) {
                    Map<String, Object> answer = new LinkedHashMap<>();
                    answer.put(LaneVerbs.KEY, answered.key());
                    answer.put(LaneVerbs.FIELDS, RecordWire.encode(answered.fields()));
                    if (answered.failure() != null) {
                        answer.put(LaneVerbs.FAILURE, answered.failure());
                    }
                    body.put(LaneVerbs.ANSWERED, answer);
                }
                Map<?, ?> said = post(LaneVerbs.CALLS, body) instanceof Map<?, ?> map ? map : Map.of();
                if (!(said.get(LaneVerbs.CALL) instanceof Map<?, ?> call)) {
                    return java.util.Optional.empty();
                }
                Object askedBy = call.get(LaneVerbs.ASKED_BY);
                return java.util.Optional.of(new cloud.jengu.dbo.runner.transport.Call(
                        String.valueOf(call.get(LaneVerbs.KEY)), String.valueOf(call.get(LaneVerbs.KIND)),
                        cloud.jengu.dbo.runner.transport.CallAnswer.fieldsOf(call.get(LaneVerbs.SLOTS)),
                        askedBy == null ? null : String.valueOf(askedBy)));
            }

            @Override
            public Vouching vouching() {
                Map<?, ?> said = post(LaneVerbs.CALLERS, verb()) instanceof Map<?, ?> map ? map : Map.of();
                Object issuer = said.get(LaneVerbs.ISSUER);
                Object jwks = said.get(LaneVerbs.JWKS);
                if (issuer == null || jwks == null) {
                    throw new IllegalStateException(tenant + ": the origin named nobody who signs its people in");
                }
                return new Vouching(String.valueOf(issuer), String.valueOf(jwks));
            }
        };
        return new cloud.jengu.dbo.runner.transport.Origin() {
            @Override
            public cloud.jengu.dbo.runner.transport.Calls calls() {
                return calls;
            }

            @Override
            public cloud.jengu.dbo.runner.transport.Trail trail() {
                return trail;
            }

            @Override
            public cloud.jengu.dbo.runner.transport.Handover work() {
                return work;
            }

            @Override
            public cloud.jengu.dbo.core.api.feed.ChangeFeed definitionsWithoutTheFace() {
                return withoutTheFace;
            }

            @Override
            public cloud.jengu.dbo.core.api.feed.ChangeFeed authorisation() {
                return authorisation;
            }

            @Override
            public String tenant() {
                return tenant;
            }

            @Override
            public String declaration() {
                Object answer = post(LaneVerbs.DECLARATION, verb());
                Object text = answer instanceof Map<?, ?> map
                        ? map.get(LaneVerbs.DECLARATION_TEXT) : null;
                if (text == null) {
                    throw new IllegalStateException(tenant + ": the declaration came back empty");
                }
                return String.valueOf(text);
            }

            @Override
            public cloud.jengu.dbo.core.api.feed.ChangeFeed records() {
                return records;
            }

            @Override
            public cloud.jengu.dbo.core.api.feed.ChangeFeed definitions() {
                return definitions;
            }
        };
    }

    /** Where the tenant said it holds the trail, or null when it has taken none. */
    private static cloud.jengu.dbo.runner.transport.Trail.Position positionIn(Object answer) {
        Map<?, ?> said = answer instanceof Map<?, ?> map ? map : Map.of();
        Object feed = said.get(LaneVerbs.FEED);
        if (feed == null) {
            return null;
        }
        Object through = said.get(LaneVerbs.THROUGH);
        return new cloud.jengu.dbo.runner.transport.Trail.Position(String.valueOf(feed),
                through == null ? null : String.valueOf(through));
    }

    private final class PlaceFeed implements cloud.jengu.dbo.core.api.feed.ChangeFeed {

        private final String domain;
        private final boolean withoutFace;

        private PlaceFeed(String domain, boolean withoutFace) {
            this.domain = domain;
            this.withoutFace = withoutFace;
        }

        @Override
        public cloud.jengu.dbo.core.api.feed.FeedChunk<cloud.jengu.dbo.core.api.feed.FeedItem> readFor(
                String consumer, int limit, cloud.jengu.dbo.core.api.feed.FeedSelection wanted) {
            Map<String, Object> body = verb();
            body.put(LaneVerbs.DOMAIN, domain);
            body.put(LaneVerbs.TYPES, RecordWire.encode(List.copyOf(wanted.types())));
            body.put(LaneVerbs.LIMIT, limit);
            if (withoutFace) {
                body.put(LaneVerbs.WITHOUT_FACE, true);
            }
            Object answer = post(LaneVerbs.FEED_READ, body);
            Map<?, ?> chunk = answer instanceof Map<?, ?> map ? map : Map.of();
            Object items = chunk.get(LaneVerbs.ITEMS);
            return new cloud.jengu.dbo.core.api.feed.FeedChunk<>(
                    items == null ? List.of() : RecordWire.decodeList(items,
                            cloud.jengu.dbo.core.api.feed.FeedItem.class),
                    chunk.get(LaneVerbs.CURSOR) == null
                            ? null : String.valueOf(chunk.get(LaneVerbs.CURSOR)),
                    Boolean.TRUE.equals(chunk.get(LaneVerbs.DRAINED)));
        }

        @Override
        public cloud.jengu.dbo.core.api.feed.FeedChunk<cloud.jengu.dbo.core.api.feed.FeedItem> readFor(
                String consumer, int limit) {
            return readFor(consumer, limit, cloud.jengu.dbo.core.api.feed.FeedSelection.EVERYTHING);
        }

        @Override
        public void ack(String consumer, String cursor) {
            if (cursor == null) {
                return;
            }
            Map<String, Object> body = verb();
            body.put(LaneVerbs.DOMAIN, domain);
            body.put(LaneVerbs.CURSOR, cursor);
            post(LaneVerbs.FEED_ACK, body);
        }

        // What a place may not ask, refused by name. Its position is the
        // tenant's and moves forward only: a place that could rewind it, or
        // read from a position of its choosing, could read past what it has
        // been told to apply.

        @Override
        public cloud.jengu.dbo.core.api.feed.FeedChunk<cloud.jengu.dbo.core.api.feed.FeedItem> read(
                String cursor, int limit) {
            throw new UnsupportedOperationException(tenant + ": a place reads from where it "
                    + "stands, never from a position of its choosing");
        }

        @Override
        public void resetConsumer(String consumer, String cursor) {
            throw new UnsupportedOperationException(tenant + ": a place's position is the "
                    + "tenant's to keep, and moves forward only");
        }

        @Override
        public String cursorOf(String consumer) {
            throw new UnsupportedOperationException(tenant + ": a place's position is kept "
                    + "by the tenant, and read there");
        }

        @Override
        public long lag(String consumer) {
            throw new UnsupportedOperationException(tenant + ": how far a place is behind is "
                    + "read at the tenant, where its position is kept");
        }
    }

    /** Who is asking and who is working — on every verb, because the surface is stateless. */
    private Map<String, Object> verb() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(LaneVerbs.PARTICIPANT, participant);
        body.put(LaneVerbs.IDENTITY, RecordWire.encode(identity));
        if (boundTo != null) {
            body.put(LaneVerbs.ENTITLED_STEPS, RecordWire.encode(List.copyOf(boundTo)));
        }
        return body;
    }

    /** The verb's answer, or the refusal it was met with. */
    private Object post(LaneVerbs verb, Map<String, Object> body) {
        Reply reply = transport.post(verb, RecordWire.write(body));
        Object envelope;
        try {
            envelope = reply.body() == null || reply.body().isEmpty()
                    ? Map.of() : RecordWire.read(reply.body());
        } catch (IllegalArgumentException notTheTenants) {
            // An answer that is not JSON is not the tenant's: the lane surface answers in JSON,
            // refusals included. It is what stands in front of the tenant — a proxy with no
            // server behind it while the tenant restarts, a door still coming up — and is said
            // as that, by its status and its own words, never as a fault reading it.
            String said = tenant + ": " + verb.path() + " was answered by something other than "
                    + "the tenant (" + reply.status() + ") — " + notTheTenants.getMessage();
            if (reply.status() >= 500 || reply.status() == 200) {
                throw new cloud.jengu.dbo.core.api.StoreUnreachableException(said);
            }
            throw new IllegalStateException(said);
        }
        if (reply.status() >= 500) {
            // 5xx is the store failing to answer, never a decision about the
            // asker — including the ambiguous ones, which is the point of
            // drawing the line where HTTP already draws it, whatever the wire.
            throw new cloud.jengu.dbo.core.api.StoreUnreachableException(
                    tenant + ": " + verb.path() + " did not complete ("
                            + reply.status() + ") — " + reason(envelope));
        }
        if (reply.status() != 200) {
            String said = tenant + ": " + verb.path() + " refused (" + reply.status() + ") — "
                    + reason(envelope);
            if (envelope instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get(LaneVerbs.LOST))) {
                // The run is no longer this participant's, said as the
                // in-process lane says it, so a runner across a wire drops
                // the work as one beside the tenant does.
                throw new cloud.jengu.dbo.work.Runs.NotHeld(said);
            }
            throw new IllegalStateException(said);
        }
        return envelope instanceof Map<?, ?> map ? map.get(LaneVerbs.RESULT) : null;
    }

    private static String reason(Object envelope) {
        Object reason = envelope instanceof Map<?, ?> map ? map.get(LaneVerbs.REASON) : null;
        return reason == null ? "no reason given" : String.valueOf(reason);
    }
}
