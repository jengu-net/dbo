package cloud.jengu.dbo.runner;

import cloud.jengu.dbo.core.api.StoredObject;
import cloud.jengu.dbo.core.api.feed.ChangeFeed;
import cloud.jengu.dbo.work.Declarations;
import cloud.jengu.dbo.work.Executor;
import cloud.jengu.dbo.work.Participation;
import cloud.jengu.dbo.work.Run;
import cloud.jengu.dbo.work.Runs;
import cloud.jengu.dbo.work.Trackable;
import cloud.jengu.dbo.work.Trackables;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One tenant's lane into a runner — the participation protocol, whole, and
 * nothing else.
 *
 * <p><b>The runner must not have access to the tenant's dbo.</b> Not a
 * narrowed store handle — none. Everything it does travels as these verbs:
 * poll, claim, checkpoint, report, declare, and one read of an object the
 * work names. In-process, the host implements this over the tenant's own
 * objects ({@link #inProcess}) and the store handle stays on the host's side
 * of the line; a remote lane (the consumer's socket) implements
 * the same interface over its transport, shipping the named objects with
 * the work. The runner cannot tell which it holds, and that indistinction
 * is the contract: a verb that only the in-process side could serve does
 * not belong here.
 *
 * <p><b>A refusal and a store that did not answer are different, and the
 * difference is on the exception</b>. Everything a verb throws is
 * settled — the identity did not claim that run, the step was not granted,
 * the action was never declared — <em>except</em>
 * {@link cloud.jengu.dbo.core.api.StoreUnreachableException}, which says the
 * far side never spoke. The two want opposite recoveries: stop asking, or ask
 * again. A caller that cannot tell them apart backs off from work it is
 * entitled to and, because a claim it is holding lapses on the deadline,
 * loses that work to somebody else while nothing was actually wrong. So a
 * remote lane raises the second and no other kind, and an in-process lane
 * hands the host's own store failure through unchanged — the host holds that
 * store and is the one party that can say what its failure meant.
 *
 * <p><b>The runner is stateless over tenants.</b> Every tenant it serves
 * arrives as one of these; the runner holds only the task in hand and the
 * documents the task names. In an OSGi container the host registers one
 * {@code Lane} service per tenant it offers work from, and the runner's
 * activator tracks them — installing the bundle into the existing container
 * (a server, a worker, a dev embedding) is the whole deployment.
 */
public interface Lane {

    /**
     * What the identity behind this lane is entitled to work.
     *
     * <p>"What a participant may claim is the intersection of its scopes and
     * what the step admits." The step's half is decided at the primitive,
     * where the declaration is; <b>this</b> half is the credential's, and only
     * the host knows the credential — which is why it is provisioned with the
     * lane rather than asked for by the runner.
     *
     * <p>There is no implicit default. {@link #everything()} is a host saying
     * it <em>is</em> the tenant and takes responsibility; {@link #ofSteps} is
     * a host bounding a participant to what its credential covers. A silent
     * "unrestricted when unset" would make the security of every remote
     * participant depend on a parameter somebody forgot.
     */
    final class Entitlement {

        private final Set<String> steps;
        private final Set<String> supervised;

        private Entitlement(Set<String> steps, Set<String> supervised) {
            this.steps = steps;
            this.supervised = supervised;
        }

        /**
         * The host is the tenant: nothing is narrowed here.
         *
         * <p><b>It supervises nothing.</b> Undoing a judgment somebody made
         * about work is never a consequence of being entitled to perform it —
         * the same rule that keeps a broad write grant from erasing a person.
         * A host that may also overturn a closure says so with
         * {@link #supervising} or {@link #supervisingEverything}.
         */
        public static Entitlement everything() {
            return new Entitlement(null, Set.of());
        }

        /** Bounded to what this credential covers, and nothing else. */
        public static Entitlement ofSteps(String... steps) {
            return new Entitlement(Set.of(steps), Set.of());
        }

        /** The same reach, also supervising the steps named. */
        public Entitlement supervising(String... steps) {
            return new Entitlement(this.steps, Set.of(steps));
        }

        /** The same reach, supervising every step — a bare supervisory scope. */
        public Entitlement supervisingEverything() {
            return new Entitlement(this.steps, null);
        }

        /**
         * Whether this entitlement may undo a judgment about a step, named
         * either way — the credential's half of a supervisory act, meeting
         * the step's declared {@code reopen} action as the other half.
         */
        public boolean supervises(String step) {
            if (supervised == null) {
                return true;
            }
            if (supervised.contains(step)) {
                return true;
            }
            return supervised.stream().anyMatch(entitled -> bare(entitled).equals(step));
        }

        /**
         * Whether this entitlement covers a step, named either way.
         *
         * <p><b>A run speaks its step name bare; the catalogue speaks it
         * fully.</b> An entitlement is written in the catalogue's words —
         * {@code <module>.<process>.<step>}, because that is the id a
         * credential can name and the only one that is globally stable — but
         * {@code poll} is asked in the run's words. Comparing the two
         * literally would narrow every entitlement to nothing, which is the
         * failure this method exists to avoid: a lane that silently offers no
         * work looks exactly like a lane with no work.
         */
        public boolean covers(String step) {
            if (steps == null) {
                return true;
            }
            if (steps.contains(step)) {
                return true;
            }
            return steps.stream().anyMatch(entitled -> bare(entitled).equals(step));
        }

        /**
         * This entitlement bounded to the steps asked for — <b>both halves</b>,
         * each filtered by what the credential already covers, so an ask can
         * only ever narrow.
         *
         * <p>Both, because a lane bounded to some steps is bounded for every
         * purpose: keeping the supervisory half whole while narrowing the
         * working one would let an ask that reads as "this lane is for these
         * steps" leave a reach nobody asked to keep, and dropping it entirely
         * would take away a credential's grant on a field that says it
         * narrows work.
         */
        public Entitlement narrowedTo(java.util.Collection<String> asked) {
            return new Entitlement(
                    asked.stream().filter(this::covers)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet()),
                    asked.stream().filter(this::supervises)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet()));
        }

        /** What this lane will offer, of what was asked for. */
        Set<String> narrow(Set<String> asked) {
            if (steps == null) {
                return asked;
            }
            java.util.Set<String> allowed = new java.util.LinkedHashSet<>();
            asked.stream().filter(this::covers).forEach(allowed::add);
            return allowed;
        }

        private static String bare(String stepId) {
            int dot = stepId.lastIndexOf('.');
            return dot > 0 ? stepId.substring(dot + 1) : stepId;
        }

        @Override
        public String toString() {
            return "work=" + (steps == null ? "everything" : steps.toString())
                    + " supervise=" + (supervised == null ? "everything" : supervised.toString());
        }
    }

    /** Which tenant this lane serves — the runner's key, and its log word. */
    String tenant();

    /** Who claims and reports on this lane — name, version, provider, scope. */
    Executor identity();

    /** The work waiting for {@code steps}, from where this lane left off. */
    List<Run> poll(Set<String> steps, int limit);

    /**
     * How this lane says it may have work, when it can say so at all.
     *
     * <p>Empty is the honest default and the honest answer for a binding whose
     * far side cannot reach back. A runner holding one of those waits out its
     * tick exactly as every runner did before this existed, which is why
     * nothing above the facade can tell which binding it has — only how long
     * it waited.
     *
     * <p>What arrives is a nudge and never work: see {@link Wakeups}.
     *
     * <p>Abstract, not defaulted, for the reason every verb here is: a lane
     * that inherited this would be a lane nothing ever wakes, and it would say
     * so nowhere. Empty is the right answer for most bindings and it is worth
     * one line to say it, because the binding that could have woken and
     * forgot to is indistinguishable from the one that cannot — by design,
     * from above the facade, which is exactly why it cannot be left to a
     * default down here.
     */
    Optional<Wakeups> wakeups();

    /** Takes one, or does not — the claim race is the scheduler. */
    Optional<Run> claim(Run run, Duration holdFor);

    /** Progress, which extends the claim — evidence, never a tick. */
    Run checkpoint(Run run, Map<String, Long> counts, Duration holdFor);

    /**
     * Progress that also names the milestone reached. Deliberately
     * abstract, not defaulted: a default degrading this to a bare checkpoint
     * would be a step reporting where it is into a void, and a remote lane
     * that forgot to carry it would pass every test while dropping the one
     * thing the report said. Every lane decides; none inherits a drop.
     */
    Run milestone(Run run, String milestone, Map<String, Long> counts, Duration holdFor);

    /**
     * Not done, and why — for the next taker, and routed by what failed.
     *
     * <p>The failure decides where the run goes: back to automation later
     * for a fault the step declared will pass, ended for a record fault, and
     * to people otherwise. Null is a hand-back that is not a failure, which
     * leaves who may take it as it was.
     */
    void released(Run run, String reason, cloud.jengu.dbo.work.Failure failure);

    /**
     * Will not be done, and why: the run ends failed with the reason, as the
     * holder's act, rather than being handed to anybody else. Abstract for
     * the reason {@link #milestone} is: a lane that degraded it to a release
     * would have the work tried again by somebody who would refuse it too.
     *
     * @return the run as it ended
     */
    Run refused(Run run, String because);

    /** Done. */
    void closed(Run run);

    /**
     * Done, committing to the head of the run's chain. The result is the
     * chain's last link and always was: the store walks the chain when the
     * result lands and refuses a completion with a hole, naming the missing
     * link, so the run stays owed rather than closed on its own word. A
     * participant that signs its links closes this way; one that holds no
     * key closes with none and the store checks what it has.
     */
    void closed(Run run, String head);

    /**
     * Done, with a result the tenant is asked to hold: the records are
     * written, the run names each version it produced, and it closes — or the
     * tenant refuses the result and the run ends saying why.
     *
     * <p><b>The lane carries the records; the tenant writes them.</b> A
     * participant holds no records credential and is not given one for this.
     * What it sends is what its step produced, and the tenant commits it
     * under the run, through the same write path any other write takes — so
     * the profile validates it, the identity rules hold for it, and what
     * identifies a person is sealed as it is for any write.
     *
     * <p><b>Two ways a result can fail to land, and they are not the same
     * thing.</b> A result the tenant refuses for what it says ends the run
     * with the tenant's reason, which is the answer returned here: a run
     * whose {@link Run#refused} is set. A lane that could not carry it at all
     * — the link was down, the tenant could not be reached — throws, and the
     * runner releases the run for another attempt, because that one may
     * succeed.
     *
     * <p>Abstract, not defaulted: a lane that dropped a result would close a
     * run whose records were never written, which is the one lie a run must
     * not tell.
     *
     * @param head   the chain head the result commits to, or null for a
     *               participant that signs nothing
     * @param result what the step's {@link Outcome.Done} carried
     * @return the run as the tenant left it: closed and naming what it
     *         produced, or ended with the reason the result was refused
     */
    Run committed(Run run, String head, List<Outcome.Write> result);

    /**
     * The same, also starting the runs the result names as parts of this one:
     * checked before anything is written, started once the records are, and
     * then the run closes.
     *
     * <p>Abstract, not defaulted: a lane that inherited this would close a
     * run that set nothing going, its parts dropped.
     */
    Run committed(Run run, String head, List<Outcome.Write> result,
            List<Outcome.Part> parts);

    /**
     * The same, also saying something of the lasting work this run is a
     * part of: checked before anything is written, said once its records and
     * parts are. Abstract for the reason the one above is: what a part said
     * of its work would be lost by a lane that inherited it.
     */
    Run committed(Run run, String head, List<Outcome.Write> result,
            List<Outcome.Part> parts, Outcome.Said said);

    /**
     * The run this one is a part of, as it stands, for the holder of this
     * one: what lasting work's parts read of it — the request it fulfils and
     * its stage. Empty for a run that is a part of nothing — and abstract,
     * because a lane that inherited empty would hand a part its work as
     * though it had none.
     */
    java.util.Optional<Run> partOf(Run run);

    /**
     * A closed run, deliberately open again, with the reason recorded
     * (REQ-DBO-PROC-CLOSED-CAN-BE-REOPENED).
     *
     * <p><b>The supervisory verb, and the only one.</b> Every other verb here
     * is a participant acting on work it holds; this one overturns a judgment
     * somebody else already made, so it is the one act reached by the
     * supervisory half of an entitlement rather than the working half. A
     * credential that performs a step does not thereby overturn its closures,
     * and a supervisor performs no work.
     *
     * <p>Both halves must admit it: the entitlement names the step, and the
     * step declares the {@code reopen} action. A step whose declaration omits
     * it has said its closures are final, and says so by name rather than
     * quietly doing nothing.
     *
     * <p>Abstract, not defaulted, like the other verbs whose silent loss
     * would be invisible: a lane that dropped a reopen would leave an
     * operator looking at a run they were told is claimable and nobody can
     * claim.
     */
    void reopen(Run run, String because);

    /** The tenant's housekeeping: lapsed claims handed back. Anybody may. */
    int releaseLapsed();

    /** Announces or re-announces a candidate — idempotent by key. */
    void declare(Declarations.Declared declared);

    /**
     * Still here, and how it is going.
     *
     * <p>A worker on a carrier that wakes it rather than being polled, or one
     * holding a long claim, may otherwise say nothing for a long time — and
     * a node reading contact from ordinary requests alone would lose exactly
     * those workers. So a heartbeat counts as activity for every step this
     * worker has declared on this lane.
     *
     * <p><b>It writes nothing and extends nothing.</b> The tenant's records do
     * not change, and a claim is extended only by progress on the run: a
     * heartbeat is evidence the worker is there, never that its work is.
     *
     * <p><b>The statistics are opaque, nested, and bounded.</b> One JSON
     * object per heartbeat, keys namespaced by whoever contributed them; the
     * store reserves {@code dbo.} and reads none of it. A node refuses one
     * over its limit, naming the limit. They travel authenticated and outside
     * any sealed work, so they carry nothing about a person — a rule for the
     * sender, because the store cannot check it.
     *
     * <p>Abstract, not defaulted: a lane that dropped a heartbeat would leave
     * its worker unknown to every node while it was working.
     *
     * @param statistics what the worker says about itself and what it routes,
     *                   or empty
     */
    void heartbeat(Map<String, Object> statistics);

    /**
     * Brings the step this participant performs into the catalogue —
     * the declaration arriving over a lane instead of by installation.
     * Abstract, not defaulted: a lane that quietly dropped an
     * introduction would leave the participant declaring candidacy for a
     * step the catalogue never learned. The introducer is this lane's
     * identity; an introduction grants it nothing.
     */
    void introduce(cloud.jengu.dbo.core.process.StepDeclaration step);

    /** A candidate going away for good, rather than being quiet. */
    void withdraw(Declarations.Declared declared);

    /**
     * What this participant routes: every participant behind it, to any
     * depth, as one whole report. The counterpart to {@link #declare}: one
     * says what it can do, this says whom it can hand work to.
     *
     * <p><b>The reporter is this lane's participant, never the body's.</b> A
     * routee named with no participant in front of it sits directly behind
     * this one, so a router cannot report routees for somebody else.
     *
     * <p><b>A report is the whole set.</b> A routee this participant routed
     * before and leaves out now is no longer behind it, and {@link #sealed}
     * refuses to seal to it from then on. What a routee is and how it is
     * doing travel in this participant's heartbeat statistics, not here.
     *
     * <p>Abstract, not defaulted: a lane that quietly dropped a report would
     * leave a router sealing to routees it stopped routing.
     */
    void routes(List<Trackable> behind);

    /**
     * The claimed run's inputs, resolved — and the runner's ONLY read.
     *
     * <p>The verb takes a run, never a reference, and that is the security
     * boundary (review decision): a runner cannot ask for data, relevant or
     * not — it receives what the step's own declaration entitles the run to
     * carry, resolved by the party that legitimately holds the objects. The
     * step declaration is the central profile of what a step consumes;
     * the run's inputs are instances filling those slots; joining a
     * step is agreeing to that API, automatically, because there is nothing
     * else to receive. A lane may — should — refuse a run this identity has
     * not claimed.
     *
     * <p>Empty today: a claimable run names no inputs yet, and
     * an empty map is the honest answer rather than a placeholder.
     */
    Map<String, java.util.List<StoredObject>> inputs(Run run);

    /**
     * What the manifest calls each slot's values.
     *
     * <p>A reference names itself. A given object does not go here at all: the
     * manifest is readable by whoever carries the work, so a token stands in
     * its place and the object travels as a sealed payload under that name.
     */
    /**
     * Whether this run names that input, by the name the wire calls it.
     *
     * <p>Asked through the tokens rather than the recorded values, because for
     * a referred slot the two are the same string and for a given one they are
     * not: what travels is a token, what is recorded is the object, and a
     * check against the object would refuse every opening of something given
     * with the run.
     */
    private static boolean names(Run run, String reference, Trail trail) {
        return run.inputs().entrySet().stream()
                .anyMatch(slot -> slot.getValue().tokens(slot.getKey()).contains(reference))
                || answeredWith(run, trail).stream()
                        .anyMatch(sealed -> sealed.reference().equals(reference));
    }

    /**
     * What came back on a crossing this run asked across: the owner's answer,
     * sealed to the run's reader, as the tenant holds it beside the run. Empty
     * for a run that stays where it is, one nothing has come back on yet, or
     * one whose answer has gone with its purpose.
     */
    private static java.util.List<cloud.jengu.dbo.work.SealedPayload> answeredWith(Run run,
            Trail trail) {
        if (run.crossing() == null || run.crossing().arrived() == null || trail == null) {
            return java.util.List.of();
        }
        return trail.held(run).map(answer -> cloud.jengu.dbo.core.wire.RecordWire.decode(
                        cloud.jengu.dbo.core.wire.RecordWire.read(answer),
                        cloud.jengu.dbo.work.SealedWork.class).payload())
                .orElse(java.util.List.of());
    }

    private static Map<String, java.util.List<String>> named(Run run) {
        Map<String, java.util.List<String>> named = new java.util.LinkedHashMap<>();
        run.inputs().forEach((slot, filled) -> named.put(slot, filled.tokens(slot)));
        return named;
    }

    /**
     * The same inputs as work leaves the tenant: a manifest anybody carrying
     * it may read, and each document sealed under a key of its own, wrapped
     * to this identity's enrolment key. What a participant that offered a
     * key gets instead of {@link #inputs}, so a carrier between the two
     * holds the manifest and nothing readable. Refused, by name, for an
     * identity that offered no key — a seal to nobody is not a seal.
     */
    cloud.jengu.dbo.work.SealedWork sealed(Run run);

    /**
     * The same, sealed to the participants named — this identity, or things
     * it has declared behind it. This is the router's verb: a router holds
     * the claim on work it cannot read and names its routee as the recipient,
     * so what it forwards is sealed past it. Naming a routee is handing the
     * work on, and leaves the travel link that makes the routee the next
     * author; naming something not declared behind this participant, or a
     * routee that offered no key, is refused by name.
     */
    cloud.jengu.dbo.work.SealedWork sealed(Run run, List<String> recipients);

    /**
     * Identity, reassembled by the tenant and sealed back to the asker.
     *
     * <p>Opening a sealed payload yields the <b>carrier form</b>: the record
     * with its identifying elements still under the person's key. That is
     * enough for most work, and it is why a runner needs no vault to do its
     * job. Putting a person back together is a further act, and this is it.
     *
     * <p><b>A callback, everywhere, and not only where the runner is far
     * away.</b> Handing a runner the vault would put identity reassembly
     * somewhere nothing records it, and the trail exists to answer who saw
     * whom. Asking the tenant makes every reassembly an act performed where
     * it can be written down, with the run that occasioned it and the purpose
     * that was stated for it. In an embedded store this is a local call, so the one
     * rule costs nothing to keep.
     *
     * <p><b>The answer comes back sealed.</b> On the stream it crosses a plane
     * that holds nothing readable, and returning reassembled identity in the
     * clear there would put identifying data on the one plane a ratchet reads
     * every row of. Sealed to the asker alone — not to the recipients a
     * payload may be shared with, because this is the answer to a question
     * this participant asked.
     *
     * <p>Refused for a reference the run does not name, which is the same
     * boundary every other reach has, and refused without a stated purpose,
     * because an identifying read with no reason is what the store refuses
     * everywhere else.
     *
     * @param purpose an HL7 PurposeOfUse code, recorded with the disclosure
     */
    cloud.jengu.dbo.work.SealedPayload identified(Run run, String reference, String purpose);

    /**
     * This identity opened one sealed document of the run, with the key it
     * holds. Reported from where the key is used, because that is the only
     * place the opening is a fact; lands on the document as its access
     * entry, with the run as the occasion.
     */
    String opened(Run run, String reference, cloud.jengu.dbo.work.RunChain.Link link);

    /**
     * The in-process implementation, built and held by the HOST — the party
     * that legitimately has the tenant's objects. The runner receives the
     * interface and never the parts.
     */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity) {
        return inProcess(tenant, runs, feed, declarations, participant, identity, null);
    }

    /**
     * The same, with the host's objects — what makes {@link #inputs} deliver
     *. The store handle stays on this side of the line: the runner
     * receives resolved objects, never the handle.
     */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity,
            cloud.jengu.dbo.core.api.ObjectStore objects) {
        return inProcess(tenant, runs, feed, declarations, participant, identity, objects,
                null);
    }

    /**
     * The same, with the catalogue's second door: a service that
     * brings its own step introduces it through here. A host that wires no
     * {@code introductions} refuses an introduction loudly rather than
     * recording it nowhere.
     */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity,
            cloud.jengu.dbo.core.api.ObjectStore objects,
            cloud.jengu.dbo.work.Introductions introductions) {
        return inProcess(tenant, runs, feed, declarations, participant, identity, objects,
                introductions, Entitlement.everything());
    }

    /**
     * The same, bounded to what this participant's credential covers.
     *
     * <p>A participant with no privileges beyond its own step sees only that
     * step's work: the entitlement narrows what {@code poll} offers and
     * refuses what {@code claim} may take. Enforced here because the lane is
     * the only door a participant has, and because the credential is the
     * host's knowledge rather than the engine's.
     */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity,
            cloud.jengu.dbo.core.api.ObjectStore objects,
            cloud.jengu.dbo.work.Introductions introductions,
            Entitlement entitlement) {
        return inProcess(tenant, runs, feed, declarations, participant, identity, objects,
                introductions, entitlement, null);
    }

    /**
     * Where a hop is written down.
     *
     * <p>A hop is a travel entry about the <em>task</em> — who handed the work
     * to whom — and it is deliberately not a reading: it says the work moved,
     * not that anybody looked at it. The lane knows the hop happened; where
     * the entry lands is the host's business, because the host holds the trail.
     */
    interface Trail {
        /** A hop, with its link: the store hands the run to a participant. */
        void handedTo(Run run, String participant, cloud.jengu.dbo.work.RunChain.Link link);

        /**
         * A participant opened one sealed document of a run, where its key
         * is. The access entry: on the DOCUMENT, naming the run as its
         * occasion — the place every other reading of that document lands —
         * carrying the link the participant computed and signed.
         */
        void opened(Run run, String participant, String typeName, String id,
                cloud.jengu.dbo.work.RunChain.Link link);

        /** The run's chain as the trail holds it, in any order; the links say their order. */
        List<cloud.jengu.dbo.work.RunChain.Link> links(Run run);

        /**
         * What came back on a crossing this run asked across, held beside the
         * run for as long as its purpose lasts; empty once it has gone, or
         * where nothing came back.
         */
        default Optional<String> held(Run run) {
            return Optional.empty();
        }
    }

    /**
     * What a host knows about its participants' enrolment keys — the public
     * half each offered when it enrolled. What payload data keys are wrapped
     * to; a participant that offered none is sealed to by nobody, and a host
     * that wires none seals nothing.
     */
    /**
     * The tenant's secrets, as the host keeps them: reached for a run of a
     * step that declares the secret, and for nothing else.
     */
    @FunctionalInterface
    interface Secrets {

        /**
         * @param run the run reaching it, held by {@code by}
         * @param by  who reaches it
         * @throws IllegalStateException when the run's step does not declare it
         */
        Optional<byte[]> reach(Run run, String by, String name);

        /**
         * Whether a step declares any secret at all — which a participant
         * over a wire can reach only if it holds a key to seal them to.
         */
        default boolean declaredBy(String step) {
            return false;
        }
    }

    /**
     * A secret of the tenant's, for the run this participant holds, its step
     * declaring it — in the clear, which is why no verb carries this one
     * across a wire. Abstract: every lane says how it reaches one, or that
     * it reaches none.
     */
    byte[] secret(Run run, String name);

    /**
     * The same secret, sealed to this participant's enrolment key: the only
     * form one leaves the tenant in.
     */
    cloud.jengu.dbo.work.SealedPayload sealedSecret(Run run, String name);

    interface Keys {
        /** The key a participant is sealed to. */
        Optional<cloud.jengu.dbo.core.api.seal.ParticipantKey> of(String participant);

        /** The key a participant signs its links with. */
        Optional<cloud.jengu.dbo.core.api.seal.SigningKey> signing(String participant);

        /**
         * The organisations, by identifier, whose held records a run of this
         * step is sealed: what the step declares it reads, and none where it
         * declares nothing. A participant acts at no organisation of the
         * tenant's, so this is the only way one of those records reaches it.
         */
        default java.util.Set<String> readsHeldTo(String step) {
            return java.util.Set.of();
        }
    }

    /**
     * Where a result is written.
     *
     * <p>The host's, for the reason the trail is: the lane knows a result
     * arrived for a run, and the tenant holds the records, the profiles and
     * the rules they are written under. A host that wires none refuses a
     * result loudly, so a step that writes is never closed over records
     * nobody wrote.
     */
    interface Results {

        /**
         * Commits one result, all of it or none of it, under the run.
         *
         * @return each version written, as {@code Type/id/version}, in the
         *         order the result carried them
         * @throws Refused when the tenant will not hold what the result says;
         *         anything else thrown is a failure to write, and the run is
         *         released rather than ended
         */
        List<String> commit(Run run, List<Outcome.Write> result);

        /**
         * Refuses, before anything is written, a part this tenant would not
         * start: a step it does not offer, or slots that do not fill it.
         *
         * @throws Refused naming the part and why
         */
        default void requireStartable(Run run, List<Outcome.Part> parts) {
            if (!parts.isEmpty()) {
                throw new Refused("this tenant starts no runs as parts of another, and the "
                        + "result names " + parts.size());
            }
        }

        /**
         * Starts each part, as a part of the run: found rather than started
         * again where a result given twice names it twice.
         *
         * @return the keys of the parts, in the order the result named them
         */
        default List<String> start(Run run, List<Outcome.Part> parts) {
            requireStartable(run, parts);
            return List.of();
        }

        /**
         * A whole result, under the run: its parts checked before anything is
         * written, then its records, then its parts started once what the run
         * wrote is there to read. Whoever gives a result, a participant or a
         * person, gives it in this order, so a refusal strands nothing.
         *
         * @return each version written, as {@link #commit} returns them
         * @throws Refused when the tenant will not hold all of it
         */
        default List<String> given(Run run, List<Outcome.Write> result,
                List<Outcome.Part> parts) {
            requireStartable(run, parts);
            List<String> versions = result.isEmpty() ? List.of() : commit(run, result);
            // Not in the records' commit — runs are the work's and the
            // records the tenant's — and so keyed: a result given again after
            // a failure between the two finds its parts started.
            start(run, parts);
            return versions;
        }

        /** What the tenant answered a result it will not hold, in its own words. */
        final class Refused extends RuntimeException {
            public Refused(String reason) {
                super(reason);
            }

            public Refused(String reason, Throwable cause) {
                super(reason, cause);
            }

            /** Whether what was refused is a write over a record that has changed since. */
            public boolean moved() {
                return getCause() instanceof cloud.jengu.dbo.core.api.VersionConflictException;
            }
        }
    }

    /**
     * The same, able to commit what a step's result carries. A host that
     * wires none refuses every result that writes anything, by name.
     */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity,
            cloud.jengu.dbo.core.api.ObjectStore objects,
            cloud.jengu.dbo.work.Introductions introductions,
            Entitlement entitlement, Trackables trackables, Trail trail, Keys keys,
            Wakeups wakeups) {
        return inProcess(tenant, runs, feed, declarations, participant, identity, objects,
                introductions, entitlement, trackables, trail, keys, wakeups, null);
    }

    /**
     * The same, able to record what a participant routes.
     *
     * <p>Wired where the tenant's own records are, for the same reason
     * {@code introductions} is: a host that wires none refuses a report
     * loudly rather than accepting one it will drop.
     */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity,
            cloud.jengu.dbo.core.api.ObjectStore objects,
            cloud.jengu.dbo.work.Introductions introductions,
            Entitlement entitlement, Trackables trackables) {
        return inProcess(tenant, runs, feed, declarations, participant, identity, objects,
                introductions, entitlement, trackables, null);
    }

    /**
     * The same, with a trail to write hops into. A host that wires none
     * records no travel, which is honest for a host with no trail — an
     * embedded runner over a bare store — and wrong for a tenant, which is why
     * the tenant wires one.
     */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity,
            cloud.jengu.dbo.core.api.ObjectStore objects,
            cloud.jengu.dbo.work.Introductions introductions,
            Entitlement entitlement, Trackables trackables, Trail trail) {
        return inProcess(tenant, runs, feed, declarations, participant, identity, objects,
                introductions, entitlement, trackables, trail, null);
    }

    /**
     * The same, knowing its participants' enrolment keys, so a run's inputs
     * can leave sealed. A host that wires none serves work in the clear to
     * every asker, which is right for a tenant's own machinery and is what
     * every host did before there was anything to seal to.
     */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity,
            cloud.jengu.dbo.core.api.ObjectStore objects,
            cloud.jengu.dbo.work.Introductions introductions,
            Entitlement entitlement, Trackables trackables, Trail trail, Keys keys) {
        return inProcess(tenant, runs, feed, declarations, participant, identity, objects,
                introductions, entitlement, trackables, trail, keys, null);
    }

    /**
     * The same, able to say when it has work.
     *
     * <p>A host that wires none is not degraded: its runner waits out the poll
     * interval exactly as every runner did before wake-ups existed, which is
     * the property that keeps the poll a fallback rather than a thing this
     * replaced. What is wired here is the same object the tenant's {@code Runs}
     * was given as its {@link Runs.Claimable} — it has to be, or the store
     * tells nobody and the runner listens to nothing, and neither half looks
     * wrong on its own.
     */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity,
            cloud.jengu.dbo.core.api.ObjectStore objects,
            cloud.jengu.dbo.work.Introductions introductions,
            Entitlement entitlement, Trackables trackables, Trail trail, Keys keys,
            Wakeups wakeups, Results results) {
        return inProcess(tenant, runs, feed, declarations, participant, identity, objects,
                introductions, entitlement, trackables, trail, keys, wakeups, results, null);
    }

    /** The same, reaching the tenant's secrets for the steps that declare them. */
    static Lane inProcess(String tenant, Runs runs, ChangeFeed feed,
            Declarations declarations, String participant, Executor identity,
            cloud.jengu.dbo.core.api.ObjectStore objects,
            cloud.jengu.dbo.work.Introductions introductions,
            Entitlement entitlement, Trackables trackables, Trail trail, Keys keys,
            Wakeups wakeups, Results results, Secrets secrets) {
        return new Lane() {

            @Override
            public byte[] secret(Run run, String name) {
                Run current = claimedByThisIdentity(run);
                if (secrets == null) {
                    throw new IllegalStateException(tenant + ": this host keeps no secrets");
                }
                return secrets.reach(current, identity.name(), name)
                        .orElseThrow(() -> new IllegalStateException(tenant + " holds no "
                                + "secret '" + name + "'"));
            }

            @Override
            public cloud.jengu.dbo.work.SealedPayload sealedSecret(Run run, String name) {
                cloud.jengu.dbo.core.api.seal.ParticipantKey key = keys == null
                        ? null : keys.of(identity.name()).orElse(null);
                if (key == null) {
                    throw new IllegalStateException(tenant + ": '" + identity.name()
                            + "' offered no key at enrolment, and a secret leaves the tenant "
                            + "only sealed");
                }
                byte[] value = secret(run, name);
                return cloud.jengu.dbo.work.SealedPayload.seal("secret", "HeldSecret/" + name,
                        new StoredObject(name, "HeldSecret", 1, java.time.Instant.now(), value,
                                false, null),
                        Map.of(identity.name(), key));
            }

            @Override
            public Optional<Wakeups> wakeups() {
                return Optional.ofNullable(wakeups);
            }

            @Override
            public String tenant() {
                return tenant;
            }

            @Override
            public Executor identity() {
                return identity;
            }

            @Override
            public List<Run> poll(Set<String> steps, int limit) {
                // Narrowed rather than refused: a runner holding services for
                // more steps than this credential covers is a deployment
                // shape, not an attack, and it should work for the steps it
                // is entitled to instead of failing wholesale.
                Set<String> mine = entitlement.narrow(steps);
                if (mine.isEmpty()) {
                    return List.of();
                }
                // The client as the claim records it, so what is offered here
                // is what a claim from here is admitted to.
                return new Participation(runs, feed, participant, mine, identity,
                        cloud.jengu.dbo.core.api.Caller.authenticated()).poll(limit);
            }

            @Override
            public Optional<Run> claim(Run run, Duration holdFor) {
                // Against the run as the STORE has it, never as the asker
                // described it. A body crosses this lane, so the process and
                // step in it are the caller's words, and a credential bounded
                // to one step could otherwise reach another's work simply by
                // naming it wrongly — the primitive re-reads before it writes,
                // so the lie would pass the check and the claim would land on
                // the real run.
                Run stored = runs.byKey(run.key()).orElse(null);
                if (stored == null) {
                    return Optional.empty();
                }
                // Refused rather than narrowed: taking one run is a decision,
                // and a decision outside the entitlement is an error somebody
                // has to see.
                String step = stored.process() + "." + stored.step();
                if (!entitlement.covers(step)) {
                    throw new IllegalStateException(tenant + ": '" + identity.name()
                            + "' is not entitled to claim '" + step + "' — it holds "
                            + entitlement);
                }
                // A STEP DECLARING SECRETS, asked for over a wire by a
                // participant holding no key: every secret it reaches would be
                // refused at its first use, so its run is refused here, before
                // it is taken, saying which step and why. A participant in this
                // process reaches them in the clear and is not asked.
                if (secrets != null
                        && cloud.jengu.dbo.runner.transport.LaneVerbService.overAWire()
                        && secrets.declaredBy(step)
                        && (keys == null || keys.of(identity.name()).isEmpty())) {
                    throw new IllegalStateException(tenant + ": '" + step + "' declares "
                            + "secrets, and '" + identity.name() + "' holds no key they could "
                            + "be sealed to: enrol it with its keys to perform this step");
                }
                // Claimed by the credential the door validated, which is who
                // may then read the run's context and end it — the client
                // set as the caller, not the executor named in the body.
                // For a duration, not until an instant: the deadline is read
                // from the store's clock where the claim is written, so a hold
                // is never short by the round trips that carried the ask.
                Optional<Run> claimed = runs.claim(stored, identity, holdFor,
                        cloud.jengu.dbo.core.api.Caller.authenticated());
                // The hop. Taking the work is the store handing it to this
                // participant, and that is a fact about the task's journey —
                // recorded as travel, never as a reading, because nothing has
                // been looked at yet.
                if (claimed.isPresent() && trail != null) {
                    // The link: the store knows who claimed, so the store
                    // makes this one, committing to what the trail holds.
                    Run taken = claimed.get();
                    String previous = head(taken);
                    trail.handedTo(taken, identity.name(), new cloud.jengu.dbo.work.RunChain.Link(
                            "travel", previous,
                            cloud.jengu.dbo.work.RunChain.travelLink(previous, taken.key(),
                                    identity.name()),
                            identity.name(), identity.name(), null));
                }
                return claimed;
            }

            @Override
            public Run checkpoint(Run run, Map<String, Long> counts, Duration holdFor) {
                // Every verb a holder says lands only while this identity
                // holds the run — asked by the primitive of the version it
                // replaces, so nothing between the asking and the write can
                // slip past it.
                return runs.checkpoint(run, identity, counts, holdFor);
            }

            @Override
            public Run milestone(Run run, String milestone, Map<String, Long> counts,
                    Duration holdFor) {
                return runs.milestone(run, identity, milestone, counts, holdFor);
            }

            @Override
            public void released(Run run, String reason,
                    cloud.jengu.dbo.work.Failure failure) {
                // Never narrowed by the step's actions — a step must hear that
                // its executor failed — but said only by the executor holding
                // the run. A participant whose claim somebody else ended has
                // nothing to hand back, and a release in its name would undo
                // what the other did.
                runs.released(run, identity, reason, failure);
            }

            @Override
            public Run refused(Run run, String because) {
                // Said only by the holder, under its claim, as a release is.
                return runs.refused(run, identity, because);
            }

            @Override
            public void closed(Run run) {
                closed(run, null);
            }

            @Override
            public void closed(Run run, String head) {
                Run current = claimedByThisIdentity(run);
                requireCompleteChain(current, head);
                // The asker's run, not the store's: the claim is read off it.
                runs.closed(run, identity);
            }

            @Override
            public Run committed(Run run, String head, List<Outcome.Write> result) {
                return committed(run, head, result, List.of());
            }

            @Override
            public Run committed(Run run, String head, List<Outcome.Write> result,
                    List<Outcome.Part> parts) {
                return committed(run, head, result, parts, null);
            }

            @Override
            public java.util.Optional<Run> partOf(Run run) {
                Run current = runs.byKey(run.key()).orElseThrow(() -> new IllegalStateException(
                        tenant + ": no run '" + run.key() + "'"));
                if (!heldByThisIdentity(current)) {
                    throw new Runs.NotHeld(tenant + ": run '" + run.key()
                            + "' is not claimed by " + identity.name()
                            + " — what it is a part of is read with a claim");
                }
                return current.parent() == null ? java.util.Optional.empty()
                        : runs.byKey(current.parent());
            }

            @Override
            public Run committed(Run run, String head, List<Outcome.Write> result,
                    List<Outcome.Part> parts, Outcome.Said said) {
                if (result.isEmpty() && parts.isEmpty() && said == null) {
                    closed(run, head);
                    return runs.byKey(run.key()).orElse(run);
                }
                // Held by THIS identity, now. A result is the strongest thing
                // a participant says about a run, and it is said only by the
                // one the store handed the run to — never by a participant
                // naming somebody else's work.
                Run current = claimedByThisIdentity(run);
                requireCompleteChain(current, head);
                // Asked before anything is written: the one refusal closing
                // can make, made while it still strands nothing.
                runs.requireClosable(current);
                if (results == null) {
                    throw new IllegalStateException(tenant + ": this lane commits no results, "
                            + "and run '" + current.key() + "' answered with "
                            + result.size() + " record(s) to write");
                }
                List<String> versions;
                String outer = cloud.jengu.dbo.core.api.Caller.run();
                cloud.jengu.dbo.core.api.Caller.setRun(current.key());
                try {
                    // A result is refused whole, so what it says of the work
                    // it is a part of is checked before anything is written.
                    Run lasting = said == null ? null : lastingOf(current);
                    versions = results.given(current, result, parts);
                    // And what it says of the work it is a part of, as the
                    // part that said it.
                    if (lasting != null && said.stage() != null) {
                        lasting = runs.reached(lasting, said.stage(), identity.name(),
                                said.because());
                    }
                    if (lasting != null && said.ending() != null) {
                        runs.ended(lasting, cloud.jengu.dbo.work.Status.of(said.ending()),
                                identity.name(), said.because());
                    }
                } catch (Results.Refused refused) {
                    if (refused.moved() && runs.passes(current,
                            cloud.jengu.dbo.work.Failure.MOVED)) {
                        // Nothing is written, and performed again the step is
                        // handed the record as it now stands.
                        return runs.released(run, identity, refused.getMessage(),
                                cloud.jengu.dbo.work.Failure.MOVED);
                    }
                    // ENDED, with the tenant's words: the same result would be
                    // refused the same way next time, so nobody is asked to
                    // try again.
                    return runs.refused(run, identity, refused.getMessage());
                } finally {
                    if (outer == null) {
                        cloud.jengu.dbo.core.api.Caller.clearRun();
                    } else {
                        cloud.jengu.dbo.core.api.Caller.setRun(outer);
                    }
                }
                // Conditional on the claim, like every other verb a holder
                // says. The records are written by now and are the tenant's;
                // what a lost claim refuses is the run's account of them,
                // because the run is somebody else's to finish.
                return runs.closed(run, identity, versions);
            }

            /**
             * The lasting work a run is a part of, as what its result may say
             * something of: refused whole where there is none to say it of.
             */
            private Run lastingOf(Run current) {
                Run parent = current.parent() == null ? null
                        : runs.byKey(current.parent()).orElse(null);
                if (parent == null || !parent.lasting()) {
                    throw new Results.Refused(tenant + ": run '" + current.key() + "' says "
                            + "something of the work it is a part of, and it is a part of "
                            + "no work that lasts");
                }
                if (parent.status().over()) {
                    throw new Results.Refused(tenant + ": run '" + current.key() + "' says "
                            + "something of '" + parent.key() + "', which is over ("
                            + parent.status().wire() + ")");
                }
                return parent;
            }

            /**
             * The store walks the chain when a result lands and refuses a
             * completion with a hole, naming the missing link.
             */
            private void requireCompleteChain(Run current, String head) {
                if (trail != null) {
                    cloud.jengu.dbo.work.RunChain.Verdict verdict =
                            cloud.jengu.dbo.work.RunChain.verify(current, trail.links(current));
                    if (!verdict.complete()) {
                        // Told which link, so what gets investigated is a
                        // named run and a named hole rather than a suspicion.
                        throw new IllegalStateException(tenant + ": run '" + current.key()
                                + "' cannot close — its chain commits to link '"
                                + verdict.missingBefore() + "' the store never received");
                    }
                    boolean signs = keys != null && keys.signing(identity.name()).isPresent();
                    if (head == null && signs) {
                        throw new IllegalStateException(tenant + ": '" + identity.name()
                                + "' signs its links and closes with the head it commits to, "
                                + "and this result carries none");
                    }
                    if (head != null && !head.equals(verdict.head())) {
                        throw new IllegalStateException(tenant + ": run '" + current.key()
                                + "' cannot close — the result commits to head '" + head
                                + "' and the trail's head is '" + verdict.head() + "'");
                    }
                }
            }

            @Override
            public void reopen(Run run, String because) {
                // The run as the STORE has it, for both halves of what
                // follows: the asker says which run, and nothing else about
                // it. Believing the body's process and step would let a
                // credential bounded to one step reopen another's work by
                // naming it wrongly, and writing from the body would let a
                // reopening rewrite the envelope it reopens.
                Run stored = runs.byKey(run.key()).orElseThrow(
                        () -> new IllegalStateException(tenant + ": no run '" + run.key()
                                + "' to reopen"));
                // Refused rather than narrowed, for the reason a claim is:
                // overturning one closure is a decision, and a decision
                // outside the entitlement is an error somebody has to see.
                String step = stored.process() + "." + stored.step();
                if (!entitlement.supervises(step)) {
                    throw new IllegalStateException(tenant + ": '" + identity.name()
                            + "' is not entitled to reopen '" + step + "' — it holds "
                            + entitlement);
                }
                // The step's half. A declaration omitting reopen refuses here,
                // by name, whatever the credential says.
                runs.reopen(stored, because);
            }

            @Override
            public int releaseLapsed() {
                return Participation.releaseLapsed(runs);
            }

            @Override
            public void declare(Declarations.Declared declared) {
                declarations.declare(declared);
            }

            /**
             * Nothing to write and nobody to tell: contact is the host's, and
             * a host that notices it hears this lane rather than this lane
             * hearing anybody.
             */
            @Override
            public void heartbeat(Map<String, Object> statistics) {
            }

            @Override
            public void introduce(cloud.jengu.dbo.core.process.StepDeclaration step) {
                if (introductions == null) {
                    // Loud, not lost: recording it nowhere would leave the
                    // participant declaring candidacy for a step the
                    // catalogue never learned.
                    throw new IllegalStateException(tenant + ": this lane records no "
                            + "introductions, and '" + step.id() + "' was brought to it");
                }
                introductions.introduce(step, identity.name());
            }

            @Override
            public void withdraw(Declarations.Declared declared) {
                declarations.withdraw(declared);
            }

            @Override
            public void routes(List<Trackable> behind) {
                if (trackables == null) {
                    throw new IllegalStateException(tenant + ": this lane records nothing "
                            + "routed, and '" + participant + "' reported " + behind.size()
                            + " behind it");
                }
                // The participant, not the identity: presence derives from the
                // cursor, and the cursor is the participant's. A connector's
                // own row is found under the same name it is watched by.
                trackables.routes(participant, behind);
            }

            @Override
            public Map<String, java.util.List<StoredObject>> inputs(Run run) {
                // The read the javadoc above promises to guard: a run this
                // identity has not claimed is refused, because the claim is
                // the entitlement — not the asking.
                Run current = runs.byKey(run.key()).orElseThrow(() -> new IllegalStateException(
                        tenant + ": no run '" + run.key() + "' to read inputs of"));
                if (!heldByThisIdentity(current)) {
                    throw new Runs.NotHeld(tenant + ": run '" + run.key()
                            + "' is not claimed by " + identity.name()
                            + " — inputs travel with a claim, never with a question");
                }
                // Resolution is this side's act: references stay
                // opaque to the engine and the runner, and only what the
                // host legitimately holds — Type/id, present here — arrives.
                // What cannot be resolved does not, which is the honest
                // answer for what is not in this store.
                if (keys != null && keys.of(identity.name()).isPresent()) {
                    // What a participant holds decides how its work arrives:
                    // one that offered a key is sealed to, and its inputs
                    // never leave in the clear — not even when it asks.
                    throw new IllegalStateException(tenant + ": '" + identity.name()
                            + "' enrolled with a key, and its inputs travel sealed");
                }
                Map<String, java.util.List<StoredObject>> resolved =
                        new java.util.LinkedHashMap<>();
                if (objects != null) {
                    // This read IS the opening, today: the objects arrive in
                    // the clear, so resolving them is the moment the participant
                    // sees them, and the entry for it lands on each DOCUMENT
                    // with this run as its occasion. When payloads travel
                    // sealed, this read yields ciphertext and records nothing,
                    // and the opening moves to wherever the key is used.
                    String outer = cloud.jengu.dbo.core.api.Caller.run();
                    cloud.jengu.dbo.core.api.Caller.setRun(current.key());
                    try {
                        current.inputs().forEach((slot, filled) -> {
                            java.util.List<StoredObject> held = new java.util.ArrayList<>();
                            for (String value : filled.values()) {
                                if (!filled.referred()) {
                                    // Already here. A given object was carried
                                    // by the run and there is nothing to look
                                    // up — which is the whole difference
                                    // between the two forms from this side.
                                    held.add(cloud.jengu.dbo.work.RunSlot.asObject(value));
                                    continue;
                                }
                                int slash = value.indexOf('/');
                                if (slash > 0 && value.indexOf('/', slash + 1) < 0) {
                                    objects.get(value.substring(0, slash),
                                                    value.substring(slash + 1))
                                            .ifPresent(held::add);
                                }
                            }
                            if (!held.isEmpty()) {
                                resolved.put(slot, java.util.List.copyOf(held));
                            }
                        });
                    } finally {
                        if (outer == null) {
                            cloud.jengu.dbo.core.api.Caller.clearRun();
                        } else {
                            cloud.jengu.dbo.core.api.Caller.setRun(outer);
                        }
                    }
                }
                return java.util.Collections.unmodifiableMap(resolved);
            }

            @Override
            public cloud.jengu.dbo.work.SealedWork sealed(Run run) {
                return sealed(run, List.of(identity.name()));
            }

            @Override
            public cloud.jengu.dbo.work.SealedWork sealed(Run run, List<String> named) {
                Run current = readableByThisIdentity(run);
                java.util.List<cloud.jengu.dbo.work.SealedPayload> answer =
                        answeredWith(current, trail);
                if (!answer.isEmpty()) {
                    // WHAT CAME BACK, as it came: sealed by the owner to the
                    // reader and nobody else, so nothing is sealed here and
                    // nobody but the reader is given it. The manifest is made
                    // now, because the head it names is the run's as it
                    // stands when the reader opens it.
                    String reader = current.crossing().reader();
                    if (!named.equals(List.of(identity.name())) || !reader.equals(participant)) {
                        throw new IllegalStateException(tenant + ": run '" + current.key()
                                + "' came back sealed to '" + reader + "', and is opened by "
                                + "that reader alone");
                    }
                    return new cloud.jengu.dbo.work.SealedWork(
                            new cloud.jengu.dbo.work.Manifest(tenant,
                                    current.process() + "." + current.step(), current.key(),
                                    Map.of("shared", answer.stream()
                                            .map(cloud.jengu.dbo.work.SealedPayload::reference)
                                            .toList()),
                                    List.of(reader), head(current)),
                            answer);
                }
                if (named == null || named.isEmpty()) {
                    throw new IllegalStateException(tenant + ": a payload is sealed to somebody, "
                            + "and nobody was named");
                }
                Map<String, cloud.jengu.dbo.core.api.seal.ParticipantKey> recipients =
                        new java.util.LinkedHashMap<>();
                for (String recipient : named) {
                    if (!recipient.equals(identity.name()) && !routee(recipient)) {
                        // Only what this participant has declared behind it:
                        // a router seals past itself to its own routees, and
                        // to nothing it merely knows the name of.
                        throw new IllegalStateException(tenant + ": '" + identity.name()
                                + "' has not declared '" + recipient
                                + "' behind it, and may not seal to it");
                    }
                    cloud.jengu.dbo.core.api.seal.ParticipantKey key = keys == null
                            ? null : keys.of(recipient).orElse(null);
                    if (key == null) {
                        throw new IllegalStateException(tenant + ": '" + recipient
                                + "' offered no key at enrolment; there is nothing to seal to");
                    }
                    recipients.put(recipient, key);
                }
                // Naming a routee is handing the work on. The forward is a
                // hop on the task's journey — a travel link, authored by the
                // router, naming the routee — and it is what makes the
                // routee the next author the chain expects. Once per routee
                // per run: asking for the seal again is not a second hop.
                if (trail != null) {
                    for (String recipient : recipients.keySet()) {
                        if (recipient.equals(identity.name())) {
                            continue;
                        }
                        boolean forwarded = trail.links(current).stream().anyMatch(link ->
                                "travel".equals(link.code()) && recipient.equals(link.subject()));
                        if (!forwarded) {
                            String previous = head(current);
                            trail.handedTo(current, recipient, new cloud.jengu.dbo.work.RunChain.Link(
                                    "travel", previous,
                                    cloud.jengu.dbo.work.RunChain.travelLink(previous,
                                            current.key(), recipient),
                                    identity.name(), recipient, null));
                        }
                    }
                }
                List<cloud.jengu.dbo.work.SealedPayload> payload = new java.util.ArrayList<>();
                if (objects != null) {
                    // The machinery's own read, in the carrier form, sealed
                    // before anything present can look: not a disclosure, and
                    // recorded as none. The opening is recorded where the key
                    // is used, through opened().
                    cloud.jengu.dbo.core.api.Disclosure.toSeal();
                    java.util.Set<String> before = cloud.jengu.dbo.core.api.Reach.actsAt();
                    cloud.jengu.dbo.core.api.Reach.actingAt(keys == null ? java.util.Set.of()
                            : keys.readsHeldTo(current.process() + "." + current.step()));
                    try {
                        current.inputs().forEach((slot, filled) -> {
                            for (int at = 0; at < filled.values().size(); at++) {
                                String value = filled.values().get(at);
                                if (!filled.referred()) {
                                    // SEALED LIKE ANY OTHER, under the token
                                    // the manifest names it by. The manifest
                                    // is readable by whoever carries the work,
                                    // so the object goes here and its name
                                    // goes there.
                                    payload.add(cloud.jengu.dbo.work.SealedPayload.seal(
                                            slot, cloud.jengu.dbo.work.RunSlot.token(slot, at),
                                            cloud.jengu.dbo.work.RunSlot.asObject(value),
                                            recipients));
                                    continue;
                                }
                                int slash = value.indexOf('/');
                                if (slash > 0 && value.indexOf('/', slash + 1) < 0) {
                                    String reference = value;
                                    objects.get(value.substring(0, slash),
                                                    value.substring(slash + 1))
                                            .ifPresent(object -> payload.add(
                                                    cloud.jengu.dbo.work.SealedPayload.seal(
                                                            slot, reference, object, recipients)));
                                }
                            }
                        });
                    } finally {
                        cloud.jengu.dbo.core.api.Disclosure.clear();
                        cloud.jengu.dbo.core.api.Reach.actingAt(before);
                    }
                }
                return new cloud.jengu.dbo.work.SealedWork(
                        // The step as it was declared — process and step —
                        // because that is the name a fleet routes on.
                        new cloud.jengu.dbo.work.Manifest(tenant,
                                current.process() + "." + current.step(), current.key(),
                                named(current), List.copyOf(recipients.keySet()),
                                head(current)),
                        payload);
            }

            @Override
            public cloud.jengu.dbo.work.SealedPayload identified(Run run, String reference,
                    String purpose) {
                Run current = readableByThisIdentity(run);
                if (!names(current, reference, trail)) {
                    throw new IllegalStateException(tenant + ": run '" + current.key()
                            + "' names no input '" + reference + "' to identify");
                }
                if (!cloud.jengu.dbo.core.api.Disclosure.statable(purpose)) {
                    throw new IllegalStateException(tenant + ": putting a person back together "
                            + "is an identifying read and needs a stated purpose — an HL7 "
                            + "PurposeOfUse code such as TREAT or PATRQT");
                }
                cloud.jengu.dbo.core.api.seal.ParticipantKey key = keys == null
                        ? null : keys.of(identity.name()).orElse(null);
                if (key == null) {
                    // Not an oversight to seal to nobody: the answer is the
                    // one thing on this lane that must not travel readable,
                    // so a participant with no key cannot be given it at all.
                    throw new IllegalStateException(tenant + ": '" + identity.name()
                            + "' offered no key at enrolment, and reassembled identity is "
                            + "not handed over in the clear");
                }
                if (objects == null) {
                    throw new IllegalStateException(tenant + ": this host holds no records to "
                            + "identify from");
                }
                if (trail == null) {
                    // The same rule an opening is held to, and this is the
                    // stronger case: what is handed back here is the person,
                    // so a host with nowhere to write that down may not do it
                    // at all. Refused here rather than performed quietly,
                    // because the callback's entire advantage over handing
                    // the vault to the runner is that it is recorded.
                    throw new IllegalStateException(tenant + ": this host keeps no trail to "
                            + "record a reassembly in, and identity is not put back together "
                            + "off the record");
                }
                int slash = reference.indexOf('/');
                if (slash <= 0 || reference.indexOf('/', slash + 1) >= 0) {
                    throw new IllegalStateException(tenant + ": '" + reference
                            + "' is not a Type/id");
                }
                String slot = current.inputs().entrySet().stream()
                        .filter(input -> input.getValue().values().contains(reference))
                        .map(Map.Entry::getKey).findFirst().orElseThrow();
                // The read that reassembles, performed HERE: the run is named
                // so the entry lands on the document with this run as its
                // occasion, and the purpose is stated so the entry says what
                // it was said to be for. Both are why this is a callback
                // rather than a vault handed over.
                String outer = cloud.jengu.dbo.core.api.Caller.run();
                cloud.jengu.dbo.core.api.Caller.setRun(current.key());
                cloud.jengu.dbo.core.api.Disclosure.set(
                        cloud.jengu.dbo.core.api.Disclosure.Mode.INCLUDE, purpose);
                StoredObject whole;
                try {
                    whole = objects.get(reference.substring(0, slash),
                                    reference.substring(slash + 1))
                            .orElseThrow(() -> new IllegalStateException(tenant + ": '"
                                    + reference + "' is not here to identify"));
                } finally {
                    cloud.jengu.dbo.core.api.Disclosure.clear();
                    if (outer == null) {
                        cloud.jengu.dbo.core.api.Caller.clearRun();
                    } else {
                        cloud.jengu.dbo.core.api.Caller.setRun(outer);
                    }
                }
                // Authored by the store, and unsigned by the participant on
                // purpose. An opening reported through opened() carries the
                // participant's signature because the participant did it
                // somewhere the store cannot see; this one the store did
                // itself, at the participant's request, so there is nothing
                // for the participant to attest and nothing it could refuse
                // to have attested.
                String previous = head(current);
                String link = cloud.jengu.dbo.work.RunChain.accessLink(previous, current.key(),
                        reference, identity.name());
                trail.opened(current, identity.name(), reference.substring(0, slash),
                        reference.substring(slash + 1),
                        new cloud.jengu.dbo.work.RunChain.Link("access", previous, link,
                                identity.name(), reference, null));
                return cloud.jengu.dbo.work.SealedPayload.seal(slot, reference, whole,
                        Map.of(identity.name(), key));
            }

            @Override
            public String opened(Run run, String reference,
                    cloud.jengu.dbo.work.RunChain.Link link) {
                Run current = readableByThisIdentity(run);
                if (!names(current, reference, trail)) {
                    throw new IllegalStateException(tenant + ": run '" + current.key()
                            + "' names no input '" + reference + "' to have opened");
                }
                if (trail == null) {
                    // An opening nobody records is a disclosure nobody can
                    // answer for; a host with no trail may not serve sealed
                    // work, and this is where it finds out.
                    throw new IllegalStateException(tenant + ": this host keeps no trail "
                            + "to record an opening in");
                }
                // The link the participant computed, checked against what
                // the store holds: it must commit to the trail's head — a
                // link that commits to something else was made after one
                // that never came home — and it must be the link the store
                // computes from the same facts, under the participant's own
                // signature.
                // Who opened: this identity, or a routee behind it whose
                // signed link the router is carrying home. A router cannot
                // open, so an opening it forwards is its routee's, signed with
                // the routee's own key — which is what stops a router
                // manufacturing one.
                String by = link == null || link.author() == null ? identity.name() : link.author();
                if (!by.equals(identity.name()) && !routee(by)) {
                    throw new IllegalStateException(tenant + ": '" + identity.name()
                            + "' has not declared '" + by + "' behind it, and cannot report "
                            + "an opening of its");
                }
                String previous = head(current);
                if (link == null || !previous.equals(link.previous())) {
                    throw new IllegalStateException(tenant + ": run '" + current.key()
                            + "' — this opening commits to '"
                            + (link == null ? "nothing" : link.previous())
                            + "' and the trail's head is '" + previous
                            + "'; a link is missing before it");
                }
                String expected = cloud.jengu.dbo.work.RunChain.accessLink(previous,
                        current.key(), reference, by);
                if (!expected.equals(link.link())) {
                    throw new IllegalStateException(tenant + ": run '" + current.key()
                            + "' — the opening's link is not the link of what it says");
                }
                cloud.jengu.dbo.core.api.seal.SigningKey signer = keys == null
                        ? null : keys.signing(by).orElse(null);
                if (signer == null) {
                    throw new IllegalStateException(tenant + ": '" + by
                            + "' offered no signing key at enrolment; an opening is signed");
                }
                if (!signer.verifies(link.link().getBytes(
                        java.nio.charset.StandardCharsets.UTF_8), link.signature())) {
                    throw new IllegalStateException(tenant + ": run '" + current.key()
                            + "' — the opening is not signed by '" + by + "'");
                }
                cloud.jengu.dbo.work.RunChain.Link recorded =
                        new cloud.jengu.dbo.work.RunChain.Link("access", previous, link.link(),
                                by, reference, link.signature());
                int slash = reference.indexOf('/');
                if (slash < 0) {
                    // A GIVEN object, named by its token. No record holds it
                    // — the run carried it — so there is no document for the
                    // entry to land on, and the run that carried it is where
                    // the opening is recorded. Not recording it is not an
                    // option: the participant's next link commits to this
                    // one, and a chain missing it cannot close.
                    trail.opened(current, by, cloud.jengu.dbo.work.WorkModel.TYPE, current.id(),
                            recorded);
                } else {
                    trail.opened(current, by, reference.substring(0, slash),
                            reference.substring(slash + 1), recorded);
                }
                return link.link();
            }

            /** Whether this participant has declared the named thing behind it, at any depth. */
            private boolean routee(String name) {
                return trackables != null && trackables.isBehind(participant, name);
            }

            /** The chain's head as the trail holds it; the root when the trail holds nothing. */
            private String head(Run run) {
                if (trail == null) {
                    return cloud.jengu.dbo.work.RunChain.root(run);
                }
                return cloud.jengu.dbo.work.RunChain.head(run, trail.links(run))
                        .orElseThrow(() -> new IllegalStateException(tenant + ": run '"
                                + run.key() + "' — the trail's chain already has a hole"));
            }

            /**
             * The guard a holder's write is put to before anything is
             * written in its name: the run still stands under the claim the
             * asker carries — the run its claim handed it, or one a verb
             * handed back since. Judged by the claim and not by this
             * identity, because a replica of the same executor shares the
             * identity and the credential, and its claim is not this one.
             * The write itself is judged again, conditionally, where it
             * lands.
             */
            private Run claimedByThisIdentity(Run run) {
                Run current = runs.byKey(run.key()).orElseThrow(() -> new IllegalStateException(
                        tenant + ": no run '" + run.key() + "'"));
                if (!current.heldUnder(identity, run.hold())) {
                    throw new Runs.NotHeld(tenant + ": run '" + run.key()
                            + "' is not claimed by " + identity.name()
                            + " — only the participant holding a run acts on it");
                }
                return current;
            }

            /**
             * The guard a read against a claim is put to: the run is held by
             * this identity, under whichever of its claims. A read is
             * authorised by the credential, which a replica of the same
             * executor shares, so it is judged by the identity; what a holder
             * says is judged by its claim, {@link #claimedByThisIdentity}.
             */
            private Run readableByThisIdentity(Run run) {
                Run current = runs.byKey(run.key()).orElseThrow(() -> new IllegalStateException(
                        tenant + ": no run '" + run.key() + "'"));
                if (!heldByThisIdentity(current)) {
                    throw new Runs.NotHeld(tenant + ": run '" + run.key()
                            + "' is not claimed by " + identity.name()
                            + " — only the participant holding a run acts on it");
                }
                return current;
            }

            /**
             * Whether the run's claim is this identity's and nobody has acted on
             * it since — judged by what is written on the run, never by the
             * clock.
             *
             * <p>The deadline is for everybody else: past it, the tenant's
             * housekeeping may hand the run back and another participant may
             * take it, and either is a write that ends this claim. Until one of
             * them happens nobody else holds the run, and the holder is the
             * only one who can do its work. Reading the clock here told a holder
             * that had merely paused — a collector, a swapped-out page, a short
             * hold on a loaded machine — that it held nothing, before the work
             * reached its service. Its runner then released the run as the
             * service's own failure, an unknown one, and it went to people
             * having been attempted by nobody.
             */
            private boolean heldByThisIdentity(Run current) {
                return current.heldBy(identity);
            }
        };
    }
}
