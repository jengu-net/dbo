package cloud.jengu.dbo.work;

import cloud.jengu.dbo.core.api.Criteria;
import cloud.jengu.dbo.core.api.EnvelopeValue;
import cloud.jengu.dbo.core.api.IdentityRef;
import cloud.jengu.dbo.core.api.ObjectStore;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.PutResult;
import cloud.jengu.dbo.core.api.StoredObject;
import cloud.jengu.dbo.core.UuidV7;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The runs of one tenant's store.
 *
 * <p>Everything that advances a run goes through here, because every advance is
 * a version, a history link and a feed event: a caller holding a payload and
 * writing it itself would be free to write a heartbeat, and a heartbeat is a
 * feed event per tick for a fact nobody asked about.
 */
public final class Runs {

    private final ObjectStore store;
    private final Automations automations;
    private final Claimable claimable;

    /**
     * Whose clock a deadline is read from: the store's, read where the write
     * lands. A deadline computed by whoever asked, before the round trips that
     * carry the ask here, can already have passed when the claim is written.
     */
    private final java.time.Clock clock;

    /**
     * The step catalogue, for reporting through declared actions.
     * Empty means nothing is declared here and no verb is narrowed.
     */
    private final cloud.jengu.dbo.core.process.Steps steps;

    /**
     * Told when a run becomes claimable, so whoever is waiting for work need
     * not wait out its next look.
     *
     * <p><b>A nudge, never a handover.</b> What arrives is that something
     * changed, and the taker still polls and claims through the ordinary path
     * — because the claim race is what decides who gets the work, and a second
     * mechanism that decided it would be a second answer to the question the
     * run record already answers.
     *
     * <p>Told after the write has landed, so anybody woken by it finds the run
     * rather than racing the transaction that created it. Told on a best
     * effort: a listener that throws is not allowed to fail the write that
     * happened, because the work is real whether or not anyone was told, and
     * the taker's own poll is underneath this.
     *
     * <p><b>A listener reports its own failures.</b> This module carries the
     * core and nothing else, so there is no logger here to say that nobody was
     * told — and buying one for that line would be paid by every bundle that
     * embeds this. An implementation that can fail silently should not: it has
     * a logger where it lives.
     */
    @FunctionalInterface
    public interface Claimable {

        /** Nobody is waiting, which is the ordinary case and costs nothing. */
        Claimable NOBODY = run -> { };

        void appeared(Run run);
    }

    public Runs(ObjectStore store) {
        this(store, cloud.jengu.dbo.core.process.Steps.of());
    }

    /**
     * @param steps the declarations reports are checked against
     *              (REQ-DBO-PROC-REPORT-THROUGH-DECLARED-ACTIONS). Checked
     *              HERE, at the primitive, because the lane, the console and
     *              whatever comes next all pass through it — a check at any
     *              one caller leaves the others to grow a second copy of the
     *              rule, and two copies is how a rule forks.
     */
    public Runs(ObjectStore store, cloud.jengu.dbo.core.process.Steps steps) {
        this(store, steps, Claimable.NOBODY);
    }

    /**
     * The same, telling somebody when a run becomes claimable.
     *
     * @param claimable told after the write lands; see {@link Claimable}
     */
    public Runs(ObjectStore store, cloud.jengu.dbo.core.process.Steps steps,
            Claimable claimable) {
        this(store, steps, claimable, java.time.Clock.systemUTC());
    }

    /**
     * The same, reading deadlines from the clock given — the store's own,
     * and a test's where how long something took is what is asked.
     *
     * @param clock what a deadline is measured from, at the write
     */
    public Runs(ObjectStore store, cloud.jengu.dbo.core.process.Steps steps,
            Claimable claimable, java.time.Clock clock) {
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        this.claimable = claimable == null ? Claimable.NOBODY : claimable;
        this.store = store;
        this.steps = steps;
        // Built here rather than passed in, for the reason the note above
        // gives about steps: every claim goes through this primitive, and a
        // switch read at one caller leaves the others to grow a second copy
        // of the rule.
        this.automations = new Automations(store);
    }

    /**
     * A report verb the step does not declare, refused naming both sides
     *: the act, and what the step actually contains. A step that has
     * not declared actions is not narrowed — empty means "has not said",
     * never "admits nothing" — and an undeclared step is not narrowed
     * either, because a run may name a step nothing has declared yet.
     */
    public static final class NotAnAction extends RuntimeException {
        NotAnAction(String stepId, String action, java.util.Set<String> declared) {
            super("step '" + stepId + "' does not contain the action '" + action
                    + "'; it declares: " + declared);
        }
    }

    /**
     * An executor the step does not admit, refused naming both sides.
     *
     * <p>Half of "what a participant may claim is the intersection of its
     * scopes and what the step admits"; the other half — what the credential
     * holds — is the lane's, because only the host knows the credential.
     *
     * <p><b>An {@link IllegalStateException} because that is how a lane tells
     * a refusal from a fault</b> (REQ-DBO-PROC-REFUSED-IS-NOT-UNANSWERED).
     * This was a plain {@code RuntimeException}, which the verb surface does
     * not recognise, so it left as a 500 and reached the participant as <i>the
     * store did not answer</i> — a transient fault, about which the only
     * correct behaviour is to ask again. It is the opposite: settled, and
     * asking again is wrong. What made it worse than a misleading message is
     * that an offer comes off a feed whose cursor is acknowledged either way,
     * so a run refused this way was never offered to anybody again.
     */
    public static final class NotAdmitted extends IllegalStateException {
        NotAdmitted(String stepId, Executor by, String overridable) {
            super("step '" + stepId + "' does not admit an executor at scope "
                    + by.scope().wire() + " ('" + by.name() + "'); it is "
                    + (overridable == null
                            ? "not open to local execution at all (not overridable "
                                    + "is the default)"
                            : "open to " + overridable + " and wider"));
        }
    }

    /**
     * A run automation may not take, refused naming why: it is open to people
     * alone, and the reason it was given to them is on it.
     *
     * <p>An {@link IllegalStateException}, because it is settled — asking
     * again changes nothing until somebody returns the run to automation —
     * and a lane tells a refusal from a fault by that.
     */
    public static final class ClosedToAutomation extends IllegalStateException {
        ClosedToAutomation(Run run) {
            super("run '" + run.key() + "' is open to people alone"
                    + (run.statusReason() == null ? "" : ": " + run.statusReason()));
        }
    }

    /**
     * A run addressed to another participant, refused naming who it is for.
     *
     * <p>Settled as {@link ClosedToAutomation} is: nothing this participant
     * does makes the run its own, and it waits for the one it names.
     */
    public static final class NotForThisParticipant extends IllegalStateException {
        NotForThisParticipant(Run run) {
            super("run '" + run.key() + "' is for " + run.addressee() + " alone");
        }
    }

    /**
     * Whether this step admits an executor at that scope.
     *
     * <p>The baseline always may — it is not an override, it is the rule — and
     * anything more local may only where the step said so. A step cannot grant
     * its executor more than the executor already holds, so this narrows and
     * never widens.
     */
    private void requireAdmits(Run run, Executor by) {
        String stepId = run.process() + "." + run.step();
        steps.byId(stepId).ifPresent(declaration -> {
            String overridable = declaration.overridable().orElse(null);
            ScopeClass openTo = overridable == null ? null
                    : ScopeClass.valueOf(overridable.toUpperCase(java.util.Locale.ROOT));
            if (!StepGrant.of(run.process(), run.step()).overridableBy(openTo)
                    .admits(by.scope())) {
                throw new NotAdmitted(stepId, by, overridable);
            }
        });
    }

    private void requireAction(Run run, String action) {
        String stepId = run.process() + "." + run.step();
        steps.byId(stepId).ifPresent(declaration -> {
            if (!declaration.actions().isEmpty()
                    && !declaration.actions().contains(action)) {
                throw new NotAnAction(stepId, action, declaration.actions());
            }
        });
    }

    /**
     * A pipeline run: one per attempt at a body of work, closing when every
     * item is terminal.
     */
    public Run pipeline(String process, String step) {
        return pipeline(process, step, UuidV7.newId());
    }

    /** The same over declared storage domains. */
    public Run pipeline(String process, String step, String key, List<String> domains) {
        return byKey(key).orElseGet(() -> write(new State(key, process, step, RunKind.PIPELINE,
                Standing.OPEN, null, null, null, Map.of(), null, List.copyOf(domains),
                null, Run.Produced.NOTHING, null)));
    }

    /**
     * A run of a <b>declared</b> step.
     *
     * <p>The run records the step's version alongside the executor's, because
     * reproducing last year's decision needs the definition as well as the
     * runner — and retrofitting that later means every run written before the
     * retrofit cannot be reproduced at all.
     *
     * <p>The domains come from the declaration rather than from the caller: a
     * step says what it reads and writes, and a run that claimed others would
     * be a second answer to the same question.
     */
    public Run of(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind, String scope) {
        return of(step, kind, scope, Map.of());
    }

    /**
     * The same, with inputs filling the step's declared slots
     * (REQ-DBO-PROC-RUN-INPUTS-FILL-THE-SLOTS).
     *
     * <p>Fixed at creation — what the work is over is part of what the work
     * <em>is</em> — and refused at the door, both ways: a slot the step does
     * not declare, and a declared slot left unfilled. Every declared slot is
     * mandatory, because an input the step can do without is not a slot.
     * Half-fed work discovered at claim time, three steps from the cause, is
     * what checking here prevents.
     *
     * <p>The references are opaque to the engine, exactly like the item's:
     * resolution is the lane's act, by the party that legitimately holds the
     * objects, and shape validation is the face's, where a payload is at
     * hand.
     */
    public Run of(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind, String scope,
            Map<String, String> inputs) {
        // ONE REFERENCE EACH, which is what a slot meant before it could mean
        // anything else. Kept as its own overload rather than made the general
        // case: almost every caller fills a slot with one reference, and asking
        // each to say so twice would be ceremony over the ordinary thing.
        Map<String, RunSlot> filled = new LinkedHashMap<>();
        inputs.forEach((slot, reference) -> filled.put(slot, RunSlot.referring(reference)));
        return filling(step, kind, scope, filled);
    }

    /**
     * The same, for slots that carry objects, or several of anything.
     *
     * <p>What a slot may hold is the step's to declare and this does not check
     * it: the declaration lives where the step is declared, and the door that
     * takes a request is where a request is measured against it. What is
     * checked here is what has always been checked here — that the slots
     * filled are the slots declared, and that none is left empty.
     */
    public Run filling(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind,
            String scope, Map<String, RunSlot> inputs) {
        return filling(step, kind, scope, inputs, null);
    }

    /**
     * The same, asked for by a client at the tenant's step door.
     *
     * <p>The requester is recorded on the run because the run answers it:
     * the application that asked reads how the work ended, and what it
     * produced, at the run's own address — and nobody else may. Fixed at
     * creation, like the inputs, because who asked is part of what the work
     * is; a run found rather than started keeps the requester it was
     * started with.
     *
     * <p><b>And the requester holds it, until a lane takes it.</b> This is the
     * synchronous half: whoever starts a run at the step door may read what
     * it was given and say it is done, with nothing in between, so starting
     * it is taking it. Recorded as the claimant rather than inferred from the
     * requester, because the two part company the moment a participant claims
     * the run on a lane — the asker is still owed the answer, and the context
     * is the performer's.
     *
     * @param requester the client id of the credential that asked, as the
     *                  authority read it — never as the request said it
     */
    public Run filling(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind,
            String scope, Map<String, RunSlot> inputs, String requester) {
        return filling(step, kind, scope, inputs, requester, null);
    }

    /**
     * The same, for a run its step's condition did not admit to automation
     * (REQ-DBO-PROC-AUTOMATION-TAKES-ONLY-WHAT-ITS-STEP-ADMITS): authored
     * open to people alone, with why.
     *
     * <p>Decided by whoever authored the run, once, because its inputs are
     * fixed now and the answer cannot change — and by the store, because the
     * executor could only learn it by reading what a claim would give it.
     *
     * @param forPeopleBecause why automation may not take it, or null when it
     *                         may
     */
    public Run filling(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind,
            String scope, Map<String, RunSlot> inputs, String requester,
            String forPeopleBecause) {
        return filling(step, kind, scope, inputs, requester, forPeopleBecause, null);
    }

    /**
     * The same, for a step that gives its requester a window to collect in
     * once the work is over.
     *
     * <p>The length is recorded as the run is authored, as the retry is, so
     * the run is held to what its step said when it was asked for wherever it
     * is performed — and so the close that opens the window needs nothing
     * but the run.
     *
     * @param collect how long after the result is written the requester may
     *                collect, or null for a step that declares no answer
     */
    public Run filling(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind,
            String scope, Map<String, RunSlot> inputs, String requester,
            String forPeopleBecause, java.time.Duration collect) {
        return filling(step, kind, scope, inputs, requester, forPeopleBecause, collect, null);
    }

    /**
     * The same, for work only one participant can do: offered to the one
     * named and taken by no other, whatever else holds the step.
     *
     * @param addressee who alone may take it, as a {@link ContactListener}
     *                  named the worker; null for whoever holds the step
     */
    public Run filling(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind,
            String scope, Map<String, RunSlot> inputs, String requester,
            String forPeopleBecause, java.time.Duration collect, Run.Addressee addressee) {
        return filling(step, kind, scope, inputs, requester, forPeopleBecause, collect,
                addressee, null, null);
    }

    /**
     * A run of a step the tenant started itself, on an occasion the step
     * declared, as a child of the run that stands for the tenant's own work.
     *
     * <p>Keyed by the occasion, so every node that notices the same tick or
     * the same version of a record finds the one run of it; and nobody asked,
     * so it has no requester. Its reason is its parent and its key.
     *
     * @param occasion what started it — {@code tick/<instant>},
     *                 {@code change/<id>/<version>}, {@code due/<id>} or
     *                 {@code now/<id>} — which is its scope
     * @param parent   the tenant's system run
     */
    public Run started(cloud.jengu.dbo.core.process.StepDeclaration step, String occasion,
            Map<String, RunSlot> inputs, String forPeopleBecause, Run parent) {
        return started(step, occasion, inputs, forPeopleBecause, parent, null);
    }

    /**
     * The same, started outside its occasion by somebody who asked — the one
     * a person or a test calls run now, which is the tenant's own work and
     * theirs both, so it has a parent and a requester.
     */
    public Run started(cloud.jengu.dbo.core.process.StepDeclaration step, String occasion,
            Map<String, RunSlot> inputs, String forPeopleBecause, Run parent, String by) {
        return filling(step, RunKind.PIPELINE, occasion, inputs, by, forPeopleBecause, null,
                null, parent, null);
    }

    /**
     * The same, as a part of another run: started for it, and read as one of
     * the things it set going.
     *
     * @param parent the run this one is part of, or null for a root
     */
    public Run filling(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind,
            String scope, Map<String, RunSlot> inputs, String requester,
            String forPeopleBecause, java.time.Duration collect, Run.Addressee addressee,
            Run parent) {
        return filling(step, kind, scope, inputs, requester, forPeopleBecause, collect,
                addressee, parent, null);
    }

    /**
     * The same, for work that leaves this tenant for the one whose data it
     * is, or arrives here from the one that asked: the crossing is fixed as
     * the run is authored, like the requester, because where the work goes
     * is part of what it is.
     *
     * @param crossing the crossing it is one end of, or null for work that
     *                 stays here
     */
    public Run filling(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind,
            String scope, Map<String, RunSlot> inputs, String requester,
            String forPeopleBecause, java.time.Duration collect, Run.Addressee addressee,
            Run.Crossing crossing) {
        return filling(step, kind, scope, inputs, requester, forPeopleBecause, collect,
                addressee, null, crossing);
    }

    /**
     * The same, a part of another run and one end of a crossing at once — the
     * one every other way of filling a run comes to.
     */
    public Run filling(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind,
            String scope, Map<String, RunSlot> inputs, String requester,
            String forPeopleBecause, java.time.Duration collect, Run.Addressee addressee,
            Run parent, Run.Crossing crossing) {
        // ASKING ACROSS IS THE CARRIER'S ALONE, however the run was started:
        // at the door, by a host, or as a part of a result.
        if (crossing != null && crossing.askerRun() == null) {
            if (addressee != null && !addressee.equals(Run.Crossing.CARRIER)) {
                throw new IllegalArgumentException(step.id() + " asks across to "
                        + crossing.to() + ", so it is for what carries it alone, not for "
                        + addressee);
            }
            addressee = Run.Crossing.CARRIER;
        }
        for (String slot : inputs.keySet()) {
            if (!step.slots().containsKey(slot)) {
                throw new IllegalArgumentException(step.id() + " declares no slot '" + slot
                        + "'; it takes: " + step.slots().keySet());
            }
        }
        for (String slot : step.slots().keySet()) {
            if (!inputs.containsKey(slot)) {
                throw new IllegalArgumentException(step.id() + ": slot '" + slot
                        + "' is unfilled — every declared slot is mandatory, because an "
                        + "input the step can do without is not a slot");
            }
        }
        // Kept in DECLARATION order regardless of how the caller's map
        // iterates — the projection renders slots in the step's order.
        Map<String, RunSlot> ordered = new LinkedHashMap<>();
        step.slots().keySet().forEach(slot -> ordered.put(slot, inputs.get(slot)));
        String key = step.id() + "/" + scope;
        Optional<Run> already = byKey(key);
        if (already.isPresent()) {
            return already.get();
        }
        Run written = writeFilling(step, kind, key, ordered, requester, forPeopleBecause,
                collect, addressee, parent, crossing);
        partStarted(parent);
        return written;
    }

    private Run writeFilling(cloud.jengu.dbo.core.process.StepDeclaration step, RunKind kind,
            String key, Map<String, RunSlot> ordered, String requester, String forPeopleBecause,
            java.time.Duration collect, Run.Addressee addressee, Run parent,
            Run.Crossing crossing) {
        return byKey(key).orElseGet(() -> write(new State(key, step.id().processId(),
                step.id().step(), kind, (forPeopleBecause == null ? Standing.OPEN
                        : Standing.OPEN.openTo(false).because(forPeopleBecause))
                        .retrying(step.retry()).addressedTo(addressee),
                parent == null ? null : parent.key(),
                parent == null ? null : parent.correlation(),
                parent == null ? null : parent.trace(),
                Map.of(), null,
                List.copyOf(step.writes()),
                // Work a place performs is its runners' to take: who asked
                // for it here is owed the answer and holds nothing.
                requester == null || addressee != null && addressee.place() != null ? null
                        : new Run.Assignment(null, null, null, null, requester),
                Run.Produced.NOTHING, step.version(),
                java.util.Collections.unmodifiableMap(ordered), null, requester, null,
                collect == null ? null : new Run.Window(collect, null), crossing)));
    }

    /**
     * Work that lasts, opened for the request in its one slot: found again
     * when the same request is handed in again, because what it fulfils is
     * what makes it this work.
     *
     * <p>Received, held by nobody and offered to nobody: what moves it is the
     * runs that are its parts and the acts said of it.
     *
     * @param request   the request it fulfils, as {@code Type/id}
     * @param requester who asked, or null
     * @param parent    the run it is a part of, or null
     */
    public Run opening(cloud.jengu.dbo.core.process.StepDeclaration step, String slot,
            String request, String requester, Run parent) {
        return opening(step, slot, request, requester, parent, null);
    }

    /**
     * The same, handed to the service provider as it is opened, and said so
     * under it. Work found again is returned as it stands: handing it over is
     * then an act of its own.
     *
     * @param provider the provider it is handed to, or null for work kept here
     */
    public Run opening(cloud.jengu.dbo.core.process.StepDeclaration step, String slot,
            String request, String requester, Run parent, String provider) {
        return opening(step, slot, request, requester, parent, provider, null);
    }

    /**
     * The same, naming who holds the work from the start — a device it is
     * done at, a person, a team — as a Task's {@code owner} names them, so the
     * work a holder has been given is a question of the work. Work found
     * again is returned as it stands, its owner the one it was opened with.
     *
     * @param owner who holds it, by reference, such as {@code Device/<id>}, or
     *              by identifier, {@code Device?identifier=<system>|<value>};
     *              null for nobody named
     */
    public Run opening(cloud.jengu.dbo.core.process.StepDeclaration step, String slot,
            String request, String requester, Run parent, String provider, String owner) {
        if (owner != null && !Run.namesAHolder(owner)) {
            throw new IllegalArgumentException("who holds work is named by reference, such as "
                    + "Device/<id> or Device?identifier=<system>|<value>, and '" + owner
                    + "' is neither");
        }
        if (!step.slots().keySet().equals(java.util.Set.of(slot))) {
            throw new IllegalArgumentException(step.id() + " lasts, and is opened for the one "
                    + "request in its one slot; it takes " + step.slots().keySet());
        }
        String key = step.id() + "/" + request;
        Optional<Run> already = byKey(key);
        if (already.isPresent()) {
            return already.get();
        }
        partStarted(parent);
        Optional<Run> raced = byKey(key);
        if (raced.isPresent()) {
            return raced.get();
        }
        Run opened = write(new State(key, step.id().processId(),
                step.id().step(), RunKind.LASTING,
                Standing.OPEN.as(Status.RECEIVED).openTo(false).addressedTo(
                        provider == null ? null : Run.Addressee.provider(provider)),
                parent == null ? null : parent.key(),
                parent == null ? null : parent.correlation(),
                parent == null ? null : parent.trace(),
                Map.of(), null, List.copyOf(step.writes()),
                requester == null ? null : new Run.Assignment(null, null, null, null, requester),
                Run.Produced.NOTHING, step.version(),
                Map.of(slot, RunSlot.referring(request)), null, requester, null, null, null,
                owner));
        if (provider != null) {
            act(opened, ACTS, "handed", opened.id() + "/" + UuidV7.newId(), requester,
                    "handed to the provider '" + provider + "' as it was opened");
        }
        return opened;
    }

    /**
     * Work that lasts until it is ended or nobody keeps it, taken on as it is
     * opened: a session somebody signed in to, kept by each refresh and ended
     * by signing out, by being revoked, or by lapsing.
     *
     * <p>Found again by its scope, so a second opening of the same work is
     * the run already open. Never claimed: the deadline is how long it lasts
     * unkept, which {@link #overdue} reads, and not a claim that
     * {@link #lapsed} hands back.
     *
     * @param scope     what makes this work one, such as a session's id
     * @param slot      the one input it is over
     * @param reference what is in it, such as {@code Person/<id>}
     * @param requester the client that asked
     * @param until     when it lapses unless it is kept
     */
    public Run held(String process, String step, String scope, String slot, String reference,
            String requester, java.time.Instant until) {
        String key = process + "/" + step + "/" + scope;
        return byKey(key).orElseGet(() -> write(new State(key, process, step, RunKind.LASTING,
                Standing.OPEN.as(Status.ACCEPTED).openTo(false), null, null, null, Map.of(),
                null, List.of(), new Run.Assignment(null, null, null, until, requester),
                Run.Produced.NOTHING, null, Map.of(slot, RunSlot.referring(reference)), null,
                requester, null)));
    }

    /**
     * Held work kept for longer: its deadline moved to {@code until}.
     *
     * @return the run kept, or empty when it is over and nothing keeps it
     */
    public Optional<Run> kept(Run held, java.time.Instant until) {
        return advanceIf(held, "kept", current -> !current.status().over(),
                snapshot -> snapshot.withAssignment(new Run.Assignment(null, null, null, until,
                        snapshot.requester())));
    }

    /**
     * Held work of a step that nobody kept past its deadline, so it can be
     * ended as having lapsed. Judged where the run lives, as a claim is.
     */
    public List<Run> overdue(String process, String step, java.time.Instant now) {
        return cloud.jengu.dbo.core.api.Answered.pagedBy(store::page,
                        Criteria.of(WorkModel.TYPE)
                                .eq("process", EnvelopeValue.of(process))
                                .eq("step", EnvelopeValue.of(step))
                                .eq("status", EnvelopeValue.of(Status.ACCEPTED.wire())))
                .map(Run::of)
                .filter(run -> run.lasting() && run.assignment() != null
                        && run.assignment().until() != null
                        && !run.assignment().until().isAfter(now))
                .filter(run -> !WorkModel.authoredElsewhere(run.key()))
                .toList();
    }

    /**
     * Work that lasts, turned away as it was asked for: over before it
     * began, with why. One run per asking, because each was an attempt.
     *
     * @param requester the client that asked
     * @param because   why it was turned away
     */
    public Run turnedAway(String process, String step, String requester, String because) {
        requireBecause("turned away", because);
        return write(new State(process + "/" + step + "/" + UuidV7.newId(), process, step,
                RunKind.LASTING, Standing.OPEN.as(Status.REJECTED).openTo(false)
                        .because(because),
                null, null, null, Map.of(), null, List.of(),
                requester == null ? null
                        : new Run.Assignment(null, null, null, null, requester),
                Run.Produced.NOTHING, null, Map.of(), null, requester, null));
    }

    /** The process an act said of lasting work is recorded under. */
    public static final String ACTS = "dbo.run.act";

    /**
     * Lasting work said to be taken on. Only while it is received: once
     * work has started, or it is over, there is nothing left to accept.
     */
    public Run accepted(Run lasting, String by, String because) {
        return said(lasting, "accepted", by, because, Status.RECEIVED,
                snapshot -> snapshot.withStanding(snapshot.standing().as(Status.ACCEPTED)));
    }

    /** Lasting work said not to be taken on, and why: over before it began. */
    public Run rejected(Run lasting, String by, String because) {
        requireBecause("rejected", because);
        return said(lasting, "rejected", by, because, Status.RECEIVED,
                snapshot -> snapshot.withStanding(snapshot.standing().as(Status.REJECTED)
                        .because(because)));
    }

    /**
     * The stage lasting work has reached, kept as its current stage — the one
     * a reader of it is shown — and said as an act, so the stages it went
     * through are its trail.
     */
    public Run reached(Run lasting, String stage, String by, String because) {
        if (stage == null || stage.isBlank()) {
            throw new IllegalArgumentException("a stage is named");
        }
        return said(lasting, "reached", by, "reached " + stage
                        + (because == null ? "" : ": " + because), null,
                snapshot -> snapshot.withMilestone(new Run.Milestone(stage, 0, 0)));
    }

    /**
     * Lasting work ended: completed, failed or cancelled, and why — always
     * why, because work that lasted days ends for a reason somebody reads.
     */
    public Run ended(Run lasting, Status how, String by, String because) {
        if (how != Status.COMPLETED && how != Status.FAILED && how != Status.CANCELLED) {
            throw new IllegalArgumentException("lasting work ends completed, failed or "
                    + "cancelled, not " + how.wire());
        }
        requireBecause("ended", because);
        return said(lasting, "ended", by, how.wire() + ": " + because, null,
                snapshot -> snapshot.withStanding(snapshot.standing().as(how).because(because)));
    }

    /**
     * Lasting work handed to the service provider, for its people to take:
     * offered to no participant from here, and said so under the work with
     * who handed it and why. Work already handed is not handed again.
     */
    public Run handed(Run lasting, String provider, String by, String because) {
        java.util.Objects.requireNonNull(provider, "provider");
        requireBecause("handed", because);
        return said(lasting, "handed", by, "to the provider '" + provider + "': " + because,
                null, snapshot -> {
                    if (snapshot.standing().addressee() != null) {
                        throw new IllegalStateException("'" + lasting.key() + "' is handed "
                                + "to " + snapshot.standing().addressee() + " already");
                    }
                    return snapshot.withStanding(snapshot.standing()
                            .addressedTo(Run.Addressee.provider(provider)));
                });
    }

    /**
     * Lasting work the tenant takes back from the provider: whoever of the
     * provider's people held it holds it no longer, and it is the tenant's
     * own again, as it was opened.
     */
    public Run takenBack(Run lasting, String by, String because) {
        requireBecause("taken back", because);
        return said(lasting, "taken-back", by, because, null, snapshot -> {
            if (snapshot.standing().addressee() == null
                    || snapshot.standing().addressee().provider() == null) {
                throw new IllegalStateException("'" + lasting.key() + "' is not handed to "
                        + "the provider, so there is nothing to take back");
            }
            return snapshot.withStanding(snapshot.standing().addressedTo(null))
                    .withAssignment(snapshot.requester() == null ? null
                            : new Run.Assignment(null, null, null, null, snapshot.requester()));
        });
    }

    /**
     * Lasting work handed to the provider, taken by one of its people as a
     * role the provider vouched for, and said so under the work.
     *
     * <p><b>Held with no deadline.</b> The work lasts days, so it is held
     * until it ends, the holder lets it go, or the tenant takes it back.
     * Taking it does not move where it stands; its parts and acts do.
     *
     * @param role     the role taken as, by absolute reference to the
     *                 provider's base, which this tenant does not hold
     * @param claimant who then reads its context and acts on it
     * @return the work as taken, or empty when one of the provider's people
     *         holds it already
     * @throws IllegalArgumentException where the work is not open, lasting
     *         and handed to that provider
     */
    public Optional<Run> takenForTheProvider(Run handed, String provider, String role,
            String claimant) {
        refuseIfAuthoredElsewhere(handed, "taken");
        Run current = byKey(handed.key()).orElse(null);
        if (current == null || !current.lasting() || !current.open()
                || current.addressee() == null
                || !provider.equals(current.addressee().provider())) {
            throw new IllegalArgumentException("'" + handed.key() + "' is not open work handed "
                    + "to the provider '" + provider + "'");
        }
        if (current.assignment() != null && current.assignment().role() != null) {
            return Optional.empty();
        }
        State taken = state(current).withAssignment(new Run.Assignment(null, null, null, null,
                claimant, role, UuidV7.newId()));
        try {
            store.put(new PutRequest(WorkModel.TYPE, current.id(), current.versionId(),
                    authored(taken.payload(), current.authored())));
        } catch (cloud.jengu.dbo.core.api.VersionConflictException lost) {
            return Optional.empty();
        }
        Run moved = byKey(handed.key()).orElseThrow();
        act(moved, ACTS, "taken", moved.id() + "/" + UuidV7.newId(), claimant, "as " + role);
        return Optional.of(moved);
    }

    /**
     * Lasting work one of the provider's people lets go of: still handed to
     * the provider, for another of its people to take, and held by nobody.
     *
     * @param claimant who holds it, which nobody else may let go for them
     */
    public Run letGo(Run lasting, String claimant, String because) {
        requireBecause("let go", because);
        return said(lasting, "let-go", claimant, because, null, snapshot -> {
            if (snapshot.assignment() == null || snapshot.assignment().role() == null
                    || !java.util.Objects.equals(claimant, snapshot.assignment().claimant())) {
                throw new IllegalStateException("'" + lasting.key() + "' is not held by "
                        + claimant + ", so it is not theirs to let go");
            }
            return snapshot.withAssignment(snapshot.requester() == null ? null
                    : new Run.Assignment(null, null, null, null, snapshot.requester()));
        });
    }

    /**
     * Records written under lasting work while it is open, by somebody working
     * it: kept among what the work produced, and an act under it naming who.
     *
     * @param versions what was written, as {@code Type/id/version}
     */
    public Run written(Run lasting, List<String> versions, String by) {
        if (versions.isEmpty()) {
            throw new IllegalArgumentException("nothing was written under '" + lasting.key()
                    + "'");
        }
        return said(lasting, "written", by, String.join(" ", versions), null,
                producing(versions));
    }

    /**
     * One of the provider's people joined to handed work by whoever holds
     * it: they read it and write in it, and act on nothing else under it.
     *
     * @param person the colleague, by absolute reference to the provider's base
     * @param by     the holder naming them
     */
    public Run joined(Run lasting, String person, String by) {
        java.util.Objects.requireNonNull(person, "person");
        return said(lasting, "joined", by, person, null, snapshot -> {
            Run.Addressee handed = snapshot.standing().addressee();
            if (handed == null || handed.provider() == null) {
                throw new IllegalStateException("'" + lasting.key() + "' is not handed to the "
                        + "provider, and only the provider's people join it");
            }
            if (handed.joined().contains(person) || (snapshot.assignment() != null
                    && person.equals(snapshot.assignment().claimant()))) {
                throw new IllegalStateException(person + " works '" + lasting.key()
                        + "' already");
            }
            return snapshot.withStanding(snapshot.standing().addressedTo(handed.joining(person)));
        });
    }

    /**
     * One of the provider's people taken off handed work they joined, by the
     * tenant or by whoever holds it.
     */
    public Run left(Run lasting, String person, String by) {
        java.util.Objects.requireNonNull(person, "person");
        return said(lasting, "left", by, person, null, snapshot -> {
            Run.Addressee handed = snapshot.standing().addressee();
            if (handed == null || !handed.joined().contains(person)) {
                throw new IllegalStateException(person + " has not joined '" + lasting.key()
                        + "'");
            }
            return snapshot.withStanding(snapshot.standing().addressedTo(handed.leaving(person)));
        });
    }

    private static void requireBecause(String act, String because) {
        if (because == null || because.isBlank()) {
            throw new IllegalArgumentException("lasting work " + act + " says why");
        }
    }

    /**
     * One act said of lasting work: the work moved, and the act recorded
     * under it naming who and why — refused for a run that is not lasting,
     * one that is over, or one not standing where the act needs it.
     */
    private Run said(Run lasting, String act, String by, String because, Status only,
            java.util.function.UnaryOperator<State> change) {
        Run current = byKey(lasting.key()).orElseThrow(
                () -> new IllegalArgumentException("no run '" + lasting.key() + "' here"));
        if (!current.lasting()) {
            throw new IllegalArgumentException("'" + current.key() + "' is not work that "
                    + "lasts, and is " + act + " by whoever holds it, not said to be");
        }
        if (current.status().over()) {
            throw new IllegalStateException("'" + current.key() + "' is over ("
                    + current.status().wire() + "), and nothing more is said of it");
        }
        if (only != null && current.status() != only) {
            throw new IllegalStateException("'" + current.key() + "' is "
                    + current.status().wire() + ", and is " + act + " only while "
                    + only.wire());
        }
        Run moved = update(current, change);
        act(moved, ACTS, act, current.id() + "/" + UuidV7.newId(), by, because);
        return moved;
    }

    /**
     * Lasting work one of whose parts has started: in progress, from here,
     * where it was received or accepted. Said by the part, not by anybody.
     */
    private void partStarted(Run parent) {
        if (parent == null || !parent.lasting()) {
            return;
        }
        advanceIf(parent, "in progress",
                current -> current.status() == Status.RECEIVED
                        || current.status() == Status.ACCEPTED,
                snapshot -> snapshot.withStanding(snapshot.standing().as(Status.IN_PROGRESS)));
    }

    /**
     * A pipeline run over something that already has a name — a delivery, an
     * import of a named file, a job somebody can point at.
     *
     * <p>Found rather than started, like a sweep, and for the same reason: the
     * work that calls this can be re-executed after a crash, and a second run
     * for the same attempt would double every count taken from it.
     */
    public Run pipeline(String process, String step, String key) {
        return pipeline(process, step, key, List.of());
    }

    /**
     * The sweep for this scope — found, not started, because the operator's
     * question is about the thing rather than about the pass
     * (REQ-DBO-PROC-RUN-KINDS). One durable run per (process, step, scope),
     * checkpointed.
     */
    public Run sweep(String process, String step, String scope) {
        return sweep(process, step, scope, List.of());
    }

    /**
     * The same over declared storage domains — what a face needs in order to
     * know whether this run is one it renders at all.
     */
    public Run sweep(String process, String step, String scope, List<String> domains) {
        String key = process + "/" + step + "/" + scope;
        return byKey(key).orElseGet(() -> write(new State(key, process, step, RunKind.SWEEP,
                Standing.OPEN, null, null, null, Map.of(), null, List.copyOf(domains),
                null, Run.Produced.NOTHING, null)));
    }

    /**
     * An act somebody did to the tenant's own work — a step paused, resumed —
     * recorded as a run that is over as it is written, under the run it
     * acted on, saying who and why.
     *
     * <p>A run and not a log line, because every change is read for its
     * reason in the same place: the trail of the work it changed.
     *
     * @param scope   what makes this act one — found again rather than written
     *                twice when the same act is recorded again
     * @param by      who did it
     * @param because what they said, or null
     */
    public Run act(Run parent, String process, String step, String scope, String by,
            String because) {
        String key = process + "/" + step + "/" + scope;
        return byKey(key).orElseGet(() -> completed(write(new State(key, process, step,
                RunKind.PIPELINE, Standing.OPEN, parent.key(), parent.correlation(),
                parent.trace(), Map.of(), null, List.of(),
                new Run.Assignment(null, null, because, null, by), Run.Produced.NOTHING,
                null))));
    }

    /** A pass over a sweep: what this round found, and what it therefore closes. */
    public Pass pass(Run sweep) {
        return new Pass(sweep);
    }

    /**
     * One <b>outcome somebody must see</b>, as a child run.
     *
     * <p><b>Children are exceptions, not an enumeration.</b> A run over forty
     * thousand concepts records a tally of forty thousand and three children,
     * because three of them need a person. One child per item processed would
     * make a large run forty thousand records, forty thousand feed events and a
     * history nobody can page through — every advance is a version, a history
     * link and a feed event, and that is the cost of being a record rather than
     * a row. What everything did is the tally's job; what somebody must act on
     * is a child's.
     *
     * <p>The failure class decides who holds it: a record that is wrong is a
     * person's, a store that was unavailable is a retry and nobody's card
     * (REQ-DBO-PROC-ESCALATION-BY-FAILURE-CLASS).
     */
    public Run item(Run parent, String reference, Failure failure, String message) {
        return write(new State(UuidV7.newId(), parent.process(), parent.step(), parent.kind(),
                // A child inherits its parent's chain: correlation because the
                // caller tied this work together, trace because a step that
                // failed and its retry are one causal thread. A child minting
                // or dropping either would break the join at exactly the
                // moment somebody is reading the trace to find out why.
                Standing.forItem(failure), parent.key(), parent.correlation(),
                parent.trace(), Map.of(),
                new Run.Item(reference, failure, message), parent.domains(),
                parent.assignment(), Run.Produced.NOTHING, parent.stepVersion()));
    }

    /**
     * What resolution chose, recorded on the run.
     *
     * <p>All four facts, because each answers a different question later:
     * what ran, which behaviour that was, whose code it was, and under whose
     * declaration it was chosen.
     *
     * @param at where the work is happening — the chain's own tip, which is not
     *           necessarily the scope the executor was declared at
     */
    public Run selected(Run run, Scope at, Executor executor) {
        return selected(run, at, executor, null);
    }

    /**
     * The same, with what resolution refused on the way — an override a
     * narrower scope attempted against a step that does not allow one. The
     * step's own executor still ran; that somebody tried to displace it is a
     * fact about their rule, and a run is where it stays readable.
     */
    public Run selected(Run run, Scope at, Executor executor, String note) {
        return update(run, snapshot -> snapshot.withAssignment(
                new Run.Assignment(at, executor, note, null, claimantOf(snapshot),
                        roleOf(snapshot), holdOf(snapshot))));
    }

    /**
     * Nothing automated took it, so it waits for a person — and the reason is
     * part of the record.
     *
     * <p>"Nobody automated this step yet", "this zone switched it off" and "a
     * narrower scope tried to override a step that is not overridable" are
     * three different facts, and the person holding the work is the one who
     * needs to know which they are looking at. Counted per step and per zone,
     * this is the automation backlog.
     */
    public Run fellThrough(Run run, Scope at, String reason) {
        Run recorded = update(run, snapshot -> snapshot.withAssignment(
                new Run.Assignment(at, null, reason, null, claimantOf(snapshot),
                        roleOf(snapshot), holdOf(snapshot))));
        return forPeople(recorded, reason);
    }

    /**
     * Takes this run, or does not.
     *
     * <p><b>At-most-one actor needs no lease service.</b> The claim is a
     * conditional write against the version the claimant saw: two participants
     * racing one run produce one winner and one {@link
     * cloud.jengu.dbo.core.api.VersionConflictException}, and the loser takes
     * the next run rather than coordinating about this one.
     *
     * <p><b>This is also the dedup point.</b> Delivery is at-least-once, so a
     * participant will see the same run twice; a run already claimed and still
     * inside its deadline is refused, including to whoever claimed it. A
     * participant's own bookkeeping must not be the thing that saves it.
     *
     * <p><b>And this is where automation being switched off takes effect.</b>
     * Every claim taken here is automation's, so this is the one place that
     * can stop new automatic claims without stopping anything else. A switch is read rather than a code path consulted: it is declared
     * configuration, and where it is read decides what it can promise.
     *
     * <p>What it cannot do from here is strand somebody. A run already held
     * carries its status, its executor and its deadline on the run itself, and
     * nothing re-resolves a claim once taken — so a switch thrown while a
     * participant is working changes nothing about the work in its hands.
     * That is a property of where the check sits rather than a rule anybody
     * has to remember, which is the only kind worth promising.
     *
     * @param until when the claim lapses. A dead participant must not hold work
     *              for ever, and nothing but the clock is going to notice.
     * @return the claimed run, or empty when somebody else holds it — or when
     *         automation is switched off for this step where this executor
     *         stands, which is the same answer to the same question: not now
     */
    public Optional<Run> claim(Run seen, Executor by, java.time.Instant until) {
        return claim(seen, by, until, null);
    }

    /**
     * The same, naming the client whose credential took it.
     *
     * <p>Recorded on the run as its claimant, replacing whoever held it
     * before — the starter of a run asked for at the step door among them —
     * because who holds a run is who may read its context and end it, and a
     * run that could not say so would leave that to whoever learned its id.
     *
     * @param claimant the client id the authority read off the credential
     *                 that asked, or null for a claim taken in process
     */
    public Optional<Run> claim(Run seen, Executor by, java.time.Instant until,
            String claimant) {
        return claiming(seen, by, landed -> until, claimant);
    }

    /**
     * Takes this run for as long as given, measured from when the claim is
     * written (REQ-DBO-PROC-A-HOLD-RUNS-FROM-WHEN-THE-CLAIM-LANDS).
     *
     * <p>What a participant knows is how long its work takes; when that
     * duration starts is the store's to say. A deadline the participant
     * computed before asking is short by every round trip between its clock
     * and this write — and under load, with a short hold, it has passed
     * before the claim lands: the run is anybody's to take again the moment
     * it is taken, and the claim settles nothing.
     */
    public Optional<Run> claim(Run seen, Executor by, java.time.Duration holdFor) {
        return claim(seen, by, holdFor, null);
    }

    /** The same, naming the client whose credential took it. */
    public Optional<Run> claim(Run seen, Executor by, java.time.Duration holdFor,
            String claimant) {
        java.util.Objects.requireNonNull(holdFor, "holdFor");
        return claiming(seen, by, landed -> landed.plus(holdFor), claimant);
    }

    private Optional<Run> claiming(Run seen, Executor by,
            java.util.function.UnaryOperator<java.time.Instant> deadline, String claimant) {
        refuseIfAuthoredElsewhere(seen, "claimed");
        requireAdmits(seen, by);
        Run current = byKey(seen.key()).orElse(null);
        java.time.Instant now = clock.instant();
        if (current == null || !current.open() || current.claimed(now) || current.lasting()) {
            return Optional.empty();
        }
        if (!current.automation()) {
            // Refused, not "not now": a machine is never eligible for this
            // run, and it was checked here as well as at the poll because a
            // run's eligibility can change between the two.
            throw new ClosedToAutomation(current);
        }
        if (!current.forParticipant(claimant, by.name())) {
            // Refused rather than empty, and here as well as at the poll: a
            // participant on the fleet's path is offered every run of its
            // step, and this is the one check every claim passes.
            throw new NotForThisParticipant(current);
        }
        if (current.notBefore() != null && current.notBefore().isAfter(now)) {
            return Optional.empty();
        }
        if (!automations.automated(current.process(), current.step(), by.scope())) {
            // Empty rather than a fault: the runner asks on every beat and
            // "not now" is a true answer to what it asked. Why not now is a
            // question about configuration, and it is answered where
            // configuration is read — the console names the scope the switch
            // was declared at.
            return Optional.empty();
        }
        // Read as the last thing before the write, after every read the
        // checks above made: this is the moment the claim lands, as near as
        // the store can say it.
        java.time.Instant until = deadline.apply(clock.instant());
        // The claim's own name, minted as it lands: what every verb its
        // holder says is judged by, because the executor and the claimant
        // are shared by every replica of one executor and the claim is not.
        State claimed = state(current).withAssignment(
                new Run.Assignment(current.assignment() == null ? null : current.assignment().at(),
                        by, null, until, claimant, null, UuidV7.newId()))
                .withStanding(Standing.of(current).as(Status.IN_PROGRESS).notBefore(null));
        try {
            store.put(new PutRequest(WorkModel.TYPE, current.id(), current.versionId(),
                    authored(claimed.payload(), current.authored())));
        } catch (cloud.jengu.dbo.core.api.VersionConflictException lost) {
            // Somebody wrote between the read and the write, which for a claim
            // means somebody else took it. Not an error: it is the answer.
            return Optional.empty();
        }
        return byKey(seen.key());
    }

    /**
     * A person takes this run, as the {@code PractitionerRole} they hold.
     *
     * <p>The same conditional write an executor's claim is, on the same
     * lease, so two people opening one task produce one holder — and a person
     * is no more entitled to hold it twice than a process is. What differs is
     * what the run then says holds it: a role the tenant holds, never an
     * executor, because a person is not one.
     *
     * <p>A person may take any open run. Whether automation may also take it
     * is a question about automation, and the switch that stops new automatic
     * claims has nothing to say about a person's.
     *
     * @param role     {@code PractitionerRole/<id>}, which the tenant holds
     * @param until    when the claim lapses
     * @param claimant the client the authority read off the person's token,
     *                 which is who then reads the run's context and ends it
     * @return the claimed run, or empty when somebody holds it already or it
     *         is over
     */
    public Optional<Run> claimAsPerson(Run seen, String role, java.time.Instant until,
            String claimant) {
        return claimingAsPerson(seen, role, landed -> until, claimant);
    }

    /**
     * The same, for as long as given, measured from when the claim is
     * written — as an executor's is.
     */
    public Optional<Run> claimAsPerson(Run seen, String role, java.time.Duration holdFor,
            String claimant) {
        java.util.Objects.requireNonNull(holdFor, "holdFor");
        return claimingAsPerson(seen, role, landed -> landed.plus(holdFor), claimant);
    }

    private Optional<Run> claimingAsPerson(Run seen, String role,
            java.util.function.UnaryOperator<java.time.Instant> deadline, String claimant) {
        refuseIfAuthoredElsewhere(seen, "claimed");
        if (role == null || !role.startsWith("PractitionerRole/")) {
            throw new IllegalArgumentException("a person claims as a PractitionerRole, and '"
                    + role + "' is not one");
        }
        Run current = byKey(seen.key()).orElse(null);
        if (current == null || !current.open() || current.claimed(clock.instant())
                || current.lasting()) {
            return Optional.empty();
        }
        java.time.Instant until = deadline.apply(clock.instant());
        State claimed = state(current).withAssignment(
                new Run.Assignment(current.assignment() == null ? null : current.assignment().at(),
                        null, null, until, claimant, role, UuidV7.newId()))
                .withStanding(Standing.of(current).as(Status.IN_PROGRESS).notBefore(null));
        try {
            store.put(new PutRequest(WorkModel.TYPE, current.id(), current.versionId(),
                    authored(claimed.payload(), current.authored())));
        } catch (cloud.jengu.dbo.core.api.VersionConflictException lost) {
            return Optional.empty();
        }
        return byKey(seen.key());
    }

    /**
     * Progress, which is what extends a claim.
     *
     * <p>A checkpoint and never a heartbeat: a tick proves a process is alive,
     * and what a deadline is protecting against is a process that is alive and
     * getting nowhere. Counts are the evidence, and they are on the record
     * anyway.
     */
    public Run checkpoint(Run run, Map<String, Long> counts, java.time.Instant until) {
        Run tallied = counts.isEmpty() ? run : tally(run, counts);
        return update(tallied, snapshot -> snapshot.withAssignment(new Run.Assignment(
                snapshot.assignment() == null ? null : snapshot.assignment().at(),
                snapshot.assignment() == null ? null : snapshot.assignment().executor(),
                snapshot.assignment() == null ? null : snapshot.assignment().note(), until,
                claimantOf(snapshot), roleOf(snapshot), holdOf(snapshot))));
    }

    /**
     * A checkpoint that also names the milestone reached
     * (REQ-DBO-PROC-PROGRESS-NAMES-THE-MILESTONE).
     *
     * <p>Same act, more said: it extends the claim exactly as counts do —
     * evidence, never a tick — and the run records the named point replaced,
     * never accumulated, surviving release and retake so the next taker
     * resumes from a fact.
     *
     * <p><b>Position is derived here, never asserted.</b> The executor
     * reports only the name; where the step declares its milestones the
     * store computes the position over that order, and a name outside the
     * declared order is refused naming both sides — a vocabulary forks by
     * silently accepting strangers. A step that has not declared any is not
     * narrowed: the name is recorded verbatim with no position, because a
     * completeness nobody declared cannot be derived, only invented.
     */
    public Run milestone(Run run, String name, Map<String, Long> counts,
            java.time.Instant until) {
        Run.Milestone reached = reached(run, name);
        Run tallied = counts.isEmpty() ? run : tally(run, counts);
        // The deadline moves; whose the work is does not. Read from the
        // snapshot rather than from the run this was called with, so an
        // advance that had to try again carries forward what the other writer
        // did instead of restoring what was true before them.
        return update(tallied, snapshot -> snapshot.withMilestone(reached)
                .withAssignment(new Run.Assignment(
                        snapshot.assignment() == null ? null : snapshot.assignment().at(),
                        snapshot.assignment() == null ? null : snapshot.assignment().executor(),
                        snapshot.assignment() == null ? null : snapshot.assignment().note(),
                        until, claimantOf(snapshot), roleOf(snapshot), holdOf(snapshot))));
    }

    /** The named point, positioned over the step's declared order where it has one. */
    private Run.Milestone reached(Run run, String name) {
        String stepId = run.process() + "." + run.step();
        Optional<cloud.jengu.dbo.core.process.StepDeclaration> declaration = steps.byId(stepId);
        if (declaration.isPresent() && !declaration.get().milestones().isEmpty()) {
            List<String> declared = declaration.get().milestones();
            int position = declared.indexOf(name);
            if (position < 0) {
                throw new NotAMilestone(stepId, name, declared);
            }
            return new Run.Milestone(name, position + 1, declared.size());
        }
        return new Run.Milestone(name, 0, 0);
    }

    /** A point the step's own map does not contain, refused naming both sides. */
    public static final class NotAMilestone extends RuntimeException {
        NotAMilestone(String stepId, String name, List<String> declared) {
            super("step '" + stepId + "' declares no milestone '" + name
                    + "'; its order is: " + declared);
        }
    }

    /**
     * Hands back what a claim no longer holds.
     *
     * <p>Released, not done — the difference is the whole point of a deadline.
     * A run that says "done" because whoever held it stopped answering is the
     * failure this exists to prevent.
     */
    public Run released(Run run, String because) {
        return update(run, releasing(run, because, null));
    }

    /**
     * Hands back what failed, routed by what the step declared
     * (REQ-DBO-PROC-ESCALATION-BY-FAILURE-CLASS).
     *
     * <ul>
     * <li>A fault the step declared will pass returns the run held back,
     * open to automation again once its not-before passes, and counts the
     * attempt. Past the declared attempts it goes to a person instead, so a
     * fault that will not pass is seen rather than ended quietly.
     * <li>A record fault ends the run as failed: trying again would be
     * refused in the same words.
     * <li>Anything else returns it to the list open to people alone, with the
     * failure as its reason. Nobody said it would pass, and an unknown fault
     * retried without end is one nobody ever sees.
     * </ul>
     *
     * <p>The policy is the one the run recorded when it was authored, or
     * else the step's declaration in this store's catalogue.
     */
    public Run released(Run run, String because, Failure failure) {
        return update(run, releasing(run, because, failure));
    }

    /** How the reason of a run held back by {@link #waiting} begins. */
    private static final String WAITS = "waits for ";

    /**
     * Handed back to wait for what it needs, held back until a moment and
     * open to automation again then, saying what it waits for. No attempt is
     * counted, as nothing was attempted: what it waits for comes or does not,
     * and whatever brings it ends the wait either way.
     *
     * @param waitsFor what it waits for, as its reason says it after "waits for"
     */
    public Run waiting(Run run, String waitsFor, java.time.Instant until) {
        String because = WAITS + waitsFor;
        return update(run, snapshot -> snapshot.withAssignment(new Run.Assignment(
                        snapshot.assignment() == null ? null : snapshot.assignment().at(),
                        null, because, null))
                .withStanding(snapshot.standing().as(Status.ON_HOLD).openTo(true)
                        .notBefore(until).because(because)));
    }

    /**
     * A run held back by {@link #waiting}, ready again now that what it
     * waited for has come, if it is still held back: one taken or ended
     * meanwhile, or held back for another reason, is left as it is.
     */
    public Optional<Run> waited(Run run) {
        return advanceIf(run, "readied", current -> current.status() == Status.ON_HOLD
                        && current.statusReason() != null
                        && current.statusReason().startsWith(WAITS),
                snapshot -> snapshot.withStanding(
                        snapshot.standing().as(Status.READY).notBefore(null)));
    }

    /** The retry the run recorded when it was authored, or else its step's. */
    private cloud.jengu.dbo.core.process.RetryPolicy retryOf(Run run) {
        return run.retry() != null ? run.retry()
                : steps.byId(run.process() + "." + run.step())
                        .map(cloud.jengu.dbo.core.process.StepDeclaration::retry).orElse(null);
    }

    /** Whether the run's step says a failure of this kind will pass. */
    public boolean passes(Run run, Failure failure) {
        cloud.jengu.dbo.core.process.RetryPolicy declared = retryOf(run);
        return declared != null && declared.passes(failure.wire());
    }

    /** What handing a run back writes, routed by the failure as {@link #released} says. */
    private java.util.function.UnaryOperator<State> releasing(Run run, String because,
            Failure failure) {
        if (failure == null) {
            return snapshot -> snapshot.withAssignment(new Run.Assignment(
                    snapshot.assignment() == null ? null : snapshot.assignment().at(),
                    null, because, null)).withStanding(snapshot.standing().as(Status.READY));
        }
        cloud.jengu.dbo.core.process.RetryPolicy declared = retryOf(run);
        java.time.Instant now = clock.instant();
        return snapshot -> {
            State handed = snapshot.withAssignment(new Run.Assignment(
                    snapshot.assignment() == null ? null : snapshot.assignment().at(),
                    null, because, null));
            Standing standing = snapshot.standing().because(because);
            if (failure == Failure.RECORD) {
                return handed.withStanding(standing.as(Status.FAILED));
            }
            if (declared != null && declared.passes(failure.wire())
                    && standing.attempts() < declared.attempts()) {
                return handed.withStanding(standing.as(Status.ON_HOLD).openTo(true)
                        .notBefore(now.plus(declared.delay()))
                        .attempted(standing.attempts() + 1));
            }
            return handed.withStanding(standing.as(Status.READY).openTo(false).notBefore(null));
        };
    }

    /*
     * What a holder says about the run it holds
     * (REQ-DBO-PROC-ONLY-THE-HOLDER-ACTS-ON-A-RUN).
     *
     * Each verb below is the same act as its namesake above, said by whoever
     * holds the run, and lands only while the run still stands under that
     * holder's claim — judged on the version being replaced, and written
     * conditionally on it, so a hand-back or another claim that lands first
     * leaves this one nothing to write. An executor's claim is named by the
     * hold the store minted when it landed, which the run the holder was
     * handed carries; a client holding a run at the step door is named by its
     * credential. The verbs above stay for the store's own acts —
     * housekeeping, a sweep, the store performing its own run, an operator
     * reopening one — which hold nothing and are not judged by holding.
     */

    /**
     * Progress, said by the holder: counts on the record and the deadline
     * moved, in one advance, measured from when the advance is written.
     *
     * @throws NotHeld when the run no longer names {@code holder} as holding
     *                 it; nothing is written
     */
    public Run checkpoint(Run run, Executor holder, Map<String, Long> counts,
            java.time.Duration holdFor) {
        counts.keySet().forEach(name ->
                cloud.jengu.dbo.core.api.Paths.requireValid("tally_" + name));
        return advanceHeld(run, holder, "checkpointed", snapshot -> extended(
                counts.isEmpty() ? snapshot : snapshot.withTally(counts), holdFor));
    }

    /**
     * A milestone, said by the holder — named, positioned as
     * {@link #milestone(Run, String, Map, java.time.Instant)} says, and
     * extending the claim as a checkpoint does.
     *
     * @throws NotHeld when the run no longer names {@code holder} as holding
     *                 it; nothing is written
     */
    public Run milestone(Run run, Executor holder, String name, Map<String, Long> counts,
            java.time.Duration holdFor) {
        Run.Milestone reached = reached(run, name);
        counts.keySet().forEach(count ->
                cloud.jengu.dbo.core.api.Paths.requireValid("tally_" + count));
        return advanceHeld(run, holder, "advanced to a milestone", snapshot -> extended(
                (counts.isEmpty() ? snapshot : snapshot.withTally(counts))
                        .withMilestone(reached), holdFor));
    }

    /**
     * The holder handing back what it could not finish, routed by what failed
     * as {@link #released(Run, String, Failure)} says.
     *
     * <p>Only the holder hands its own work back. A participant whose claim
     * somebody else has already ended — housekeeping routed it, another
     * participant took it — has nothing left to hand back, and a release in
     * its name would undo what the other did: send a run to people that was
     * already back with automation, or clear somebody else's live claim.
     *
     * @throws NotHeld when the run no longer names {@code holder} as holding
     *                 it; nothing is written
     */
    /**
     * What the owner answered arrived, and the run that asked is the reader's
     * to take: the carrier's claim is let go, the answer kept on the crossing,
     * and the run offered to the client it was asked for and nobody else — in
     * one version, so it is never offered without what it is for.
     *
     * @param sealed the answer, sealed to the reader, in its wire form
     * @throws NotHeld when the run no longer names {@code holder} as holding
     *                 it; nothing is written
     */
    public Run answered(Run run, Executor holder, String sealed) {
        if (run.crossing() == null || run.crossing().reader() == null) {
            throw new IllegalArgumentException("run '" + run.key() + "' asked nobody across, "
                    + "so nothing can come back on it");
        }
        Run.Addressee reader = new Run.Addressee(run.crossing().reader(), null);
        return advanceHeld(run, holder, "answered", snapshot -> snapshot
                .withCrossing(snapshot.crossing().answered(sealed))
                .withAssignment(new Run.Assignment(
                        snapshot.assignment() == null ? null : snapshot.assignment().at(),
                        null, "answered", null))
                .withStanding(snapshot.standing().as(Status.READY).addressedTo(reader)));
    }

    public Run released(Run run, Executor holder, String because, Failure failure) {
        return advanceHeld(run, holder, "released", releasing(run, because, failure));
    }

    /**
     * Done, said by the holder, through the step's declared {@code close}.
     *
     * @throws NotHeld when the run no longer names {@code holder} as holding
     *                 it; nothing is written
     */
    public Run closed(Run run, Executor holder) {
        requireAction(run, "close");
        return advanceHeld(run, holder, "closed", snapshot -> answered(snapshot.withStanding(
                snapshot.standing().as(Status.COMPLETED))));
    }

    /**
     * Done over a committed result, said by the holder, as
     * {@link #closed(Run, List)} says.
     *
     * <p>The records the result carried are already written when this is
     * asked, and are the tenant's; what is refused here is only the run's
     * account of them, because the run is no longer this holder's to close.
     *
     * @throws NotHeld when the run no longer names {@code holder} as holding
     *                 it; nothing is written
     */
    public Run closed(Run run, Executor holder, List<String> versions) {
        requireAction(run, "close");
        return advanceHeld(run, holder, "closed", closing(versions));
    }

    /**
     * A result the tenant would not hold, ending the run the holder held, as
     * {@link #refused(Run, String)} says.
     *
     * @throws NotHeld when the run no longer names {@code holder} as holding
     *                 it; nothing is written
     */
    /**
     * A run that asked across, ended by what carries it as the work it asked
     * for ended at the other end: completed, failed or cancelled, and why —
     * so an asker never stays open because the owner refused.
     *
     * @throws NotHeld when the run no longer stands under the holder's claim
     */
    public Run endedAcross(Run run, Executor holder, Status how, String because) {
        if (!how.over()) {
            throw new IllegalArgumentException("a run asked across ends as its work did, and "
                    + how.wire() + " is not an end");
        }
        return advanceHeld(run, holder, "ended across", snapshot -> {
            State ended = snapshot.withStanding(snapshot.standing().as(how).because(because));
            return how == Status.COMPLETED ? answered(ended) : ended.withRefused(because);
        });
    }

    /**
     * Refused by the holder: its work will not be done, so the run ends
     * failed with why, as the holder's act — neither handed back, retried
     * nor given to people, as a release is.
     *
     * @throws NotHeld when the run no longer stands under the holder's claim
     */
    public Run refused(Run run, Executor holder, String because) {
        return advanceHeld(run, holder, "ended", snapshot -> snapshot.withStanding(
                snapshot.standing().as(Status.FAILED).because(because)).withRefused(because));
    }

    /**
     * Given to people by the holder: what its work found needs somebody, so
     * the run waits for a person, its claim let go — as {@link
     * #forPeople(Run, String)} says.
     *
     * @throws NotHeld when the run no longer stands under the holder's claim;
     *                 nothing is written
     */
    public Run forPeople(Run run, Executor holder, String because) {
        return advanceHeld(run, holder, "given to people", givenToPeople(because));
    }

    /**
     * Progress, said by the client holding the run at the step door — its
     * starter, or a person who claimed it there: the lease moved to
     * {@code holdFor} from when the advance is written.
     *
     * @param claimant the client the authority read off the credential asking
     * @throws NotHeld when the run is not that client's now; nothing is written
     */
    public Run checkpoint(Run run, String claimant, java.time.Duration holdFor) {
        return advanceHeldByClient(run, claimant, "checkpointed",
                snapshot -> extended(snapshot, holdFor));
    }

    /**
     * Done, said by the client holding the run at the step door, through the
     * step's declared {@code close}.
     *
     * @param claimant the client the authority read off the credential asking
     * @throws NotHeld when the run is not that client's now; nothing is written
     */
    public Run closed(Run run, String claimant) {
        requireAction(run, "close");
        return advanceHeldByClient(run, claimant, "closed", snapshot -> answered(
                snapshot.withStanding(snapshot.standing().as(Status.COMPLETED))));
    }

    /**
     * Done over a result the client holding the run at the step door gave,
     * as {@link #closed(Run, Executor, List)} says for a participant.
     *
     * @param claimant the client the authority read off the credential asking
     * @throws NotHeld when the run is not that client's now; nothing is written
     */
    public Run closed(Run run, String claimant, List<String> versions) {
        requireAction(run, "close");
        return advanceHeldByClient(run, claimant, "closed", closing(versions));
    }

    /** The deadline moved to {@code holdFor} from now; whose the work is does not change. */
    private State extended(State snapshot, java.time.Duration holdFor) {
        java.util.Objects.requireNonNull(holdFor, "holdFor");
        return snapshot.withAssignment(new Run.Assignment(
                snapshot.assignment() == null ? null : snapshot.assignment().at(),
                snapshot.assignment() == null ? null : snapshot.assignment().executor(),
                snapshot.assignment() == null ? null : snapshot.assignment().note(),
                clock.instant().plus(holdFor), claimantOf(snapshot), roleOf(snapshot),
                holdOf(snapshot)));
    }

    /**
     * A run its holder no longer holds: somebody acted on it — the housekeeping
     * that hands a lapsed claim back, another participant taking it — or it is
     * over. A refusal and not a failure: the work is not this participant's any
     * more, and nothing was written in its name.
     */
    public static final class NotHeld extends IllegalStateException {

        public NotHeld(String key, Executor holder, String what) {
            super("run '" + key + "' is not claimed by "
                    + (holder == null ? "nobody" : holder.name()) + ", so it is not "
                    + what + " in its name — somebody acted on the run since it was taken");
        }

        /** The same refusal, as another side said it — carried across a lane. */
        public NotHeld(String reason) {
            super(reason);
        }
    }

    /**
     * Runs held back whose not-before has passed, made ready again — and so
     * offered again, because readying one is a version and a version is what
     * a taker's poll sees.
     */
    public List<Run> due(java.time.Instant now) {
        List<Run> due = cloud.jengu.dbo.core.api.Answered.pagedBy(store::page,
                        Criteria.of(WorkModel.TYPE)
                                .eq("status", EnvelopeValue.of(Status.ON_HOLD.wire())))
                .map(Run::of)
                .filter(run -> run.notBefore() != null && !run.notBefore().isAfter(now))
                .filter(run -> !WorkModel.authoredElsewhere(run.key()))
                .toList();
        List<Run> readied = new ArrayList<>();
        for (Run run : due) {
            // Still held back, as of the version this replaces: a run somebody
            // claimed since it was found is theirs, and readying it would say
            // it waits for a taker while it has one.
            advanceIf(run, "readied", current -> current.status() == Status.ON_HOLD
                            && current.notBefore() != null && !current.notBefore().isAfter(now),
                    snapshot -> snapshot.withStanding(
                            snapshot.standing().as(Status.READY).notBefore(null)))
                    .ifPresent(readied::add);
        }
        return readied;
    }

    /**
     * Hands back a claim found lapsed — the tenant's housekeeping, routed as
     * a lapse ({@link Failure#LAPSED}) — if it still is.
     *
     * <p>Asked of the version the hand-back replaces, and written
     * conditionally on it: a holder that reported since it was found has
     * moved its deadline, a run somebody else claimed is theirs, and one its
     * holder finished is over. Each is a write that landed first, and
     * handing the run back on top of it would undo it.
     *
     * @param lapsed the run as {@link #lapsed} found it
     * @param now    what the deadline is judged against
     * @return the run handed back, or empty when the claim found lapsed is no
     *         longer what the run says
     */
    public Optional<Run> handBack(Run lapsed, java.time.Instant now) {
        Run.Assignment found = lapsed.assignment();
        if (found == null || found.until() == null) {
            return Optional.empty();
        }
        return advanceIf(lapsed, "handed back", current -> current.open()
                        && current.status() == Status.IN_PROGRESS
                        && current.assignment() != null
                        && java.util.Objects.equals(current.assignment().executor(),
                                found.executor())
                        && java.util.Objects.equals(current.assignment().claimant(),
                                found.claimant())
                        && java.util.Objects.equals(current.assignment().role(), found.role())
                        && java.util.Objects.equals(current.assignment().hold(), found.hold())
                        && found.until().equals(current.assignment().until())
                        && !found.until().isAfter(now),
                releasing(lapsed, "the claim lapsed at " + found.until()
                        + " — released, which is not the same as done", Failure.LAPSED));
    }

    /**
     * Claims that have lapsed, so somebody can take them again.
     *
     * <p>Walked a page at a time rather than selected whole. What is asked
     * for is every run an automation is holding and what comes back is the
     * few whose deadline has passed, so selecting them all held a tenant's
     * entire outstanding workload in memory to find a handful.
     */
    public List<Run> lapsed(java.time.Instant now) {
        return cloud.jengu.dbo.core.api.Answered.pagedBy(store::page,
                        Criteria.of(WorkModel.TYPE)
                                .eq("status", EnvelopeValue.of(Status.IN_PROGRESS.wire())))
                .map(Run::of)
                .filter(run -> run.assignment() != null && run.assignment().until() != null
                        && !run.assignment().until().isAfter(now))
                // A deadline is judged where the run lives. A mirror's
                // deadline is the other replica's to notice, and this side's
                // clock reading it would release work whose checkpoint is
                // merely still in flight.
                .filter(run -> !WorkModel.authoredElsewhere(run.key()))
                .toList();
    }

    /**
     * How many versions a run names one by one before it keeps a high-water
     * mark instead.
     *
     * <p>Where a manifest meets "children are exceptions, not an enumeration":
     * naming every version of a forty-thousand-record run makes the record
     * itself unreadable, and naming none makes the run a summary of a change
     * rather than an account of it.
     */
    public static final int NAMED_VERSIONS = 200;

    /**
     * Records a version this run produced.
     *
     * <p>Called by whatever wrote it — the store cannot, because a store
     * writing into the work domain on every content write is the engine
     * re-entering itself.
     */
    public Run produced(Run run, String typeName, String id, long versionId) {
        // Accumulated from the snapshot, not from the run this was handed. An
        // advance that has to try again must add to what the other writer
        // produced; computed once outside, a retry would write this version
        // onto a list that no longer has theirs in it.
        return update(run, snapshot -> {
            Run.Produced before = snapshot.produced();
            List<String> versions = new ArrayList<>(before.versions());
            Map<String, Long> watermark = new LinkedHashMap<>(before.watermark());
            if (versions.size() < NAMED_VERSIONS) {
                versions.add(typeName + "/" + id + "/" + versionId);
            } else {
                watermark.merge(typeName, versionId, Math::max);
            }
            return snapshot.withProduced(new Run.Produced(List.copyOf(versions),
                    Map.copyOf(watermark), before.counted() + 1));
        });
    }

    /**
     * A run that succeeded: nothing is owed, and nobody holds it.
     *
     * <p>Closing is an act of judgment and goes through the step's declared
     * actions — a step whose actions omit {@code close} has said its
     * closure is somebody else's act (a human's, typically), and an
     * automated participant reporting done is refused by name. Releasing is
     * NEVER narrowed the same way: released-is-not-done is failure honesty,
     * and a step must not be able to refuse to hear that its executor
     * failed.
     */
    public Run closed(Run run) {
        requireAction(run, "close");
        return completed(run);
    }

    /** Done, said by the store itself — a sweep converging, an item not found again. */
    private Run completed(Run run) {
        return update(run, snapshot -> answered(snapshot.withStanding(
                snapshot.standing().as(Status.COMPLETED))));
    }

    /**
     * The asker's window opened, where its step declared one: from now, which
     * is when the result was written, for as long as the step said.
     *
     * <p>In the advance that completes the run and not after it, so nobody
     * reads a run that is over and not yet collectable, and nothing has to
     * remember to open it.
     */
    private static State answered(State completed) {
        Run.Window window = completed.window();
        return window == null ? completed : completed.withWindow(new Run.Window(
                window.collect(), java.time.Instant.now().plus(window.collect())));
    }

    /**
     * The requester has collected what it wanted: its window shuts now rather
     * than when the step said it would.
     *
     * <p>Only while the window is the requester's to shut, asked of the
     * version the write replaces and written conditionally on it: a run
     * reopened since the requester looked is somebody's work again, and a
     * window already shut, or never opened, has nothing to shut — the
     * requester saying it is done twice asks for nothing new, and nothing is
     * written, because a version saying nothing happened would be a change
     * somebody reads.
     *
     * @param requester the client the authority read off the credential asking
     * @return the run with its window shut, or empty when it was not this
     *         requester's to shut, in which case nothing was written
     */
    public Optional<Run> collected(Run run, String requester, java.time.Instant now) {
        return advanceIf(run, "collected", current -> current.collectableBy(requester, now),
                snapshot -> snapshot.withWindow(new Run.Window(snapshot.window().collect(),
                        now)));
    }

    /**
     * Whether this run may be closed by the step's own declaration — asked
     * before anything is committed in its name.
     *
     * <p>A result is written and THEN the run closes, and the two are not one
     * transaction: the records are the tenant's and the run is the work
     * domain's. So the one refusal closing can make is made first, where it
     * still costs nothing, rather than after the records it would strand.
     */
    public void requireClosable(Run run) {
        requireAction(run, "close");
    }

    /**
     * A run that succeeded and committed what its result carried: the
     * versions it produced, and nobody holding it, in one advance.
     *
     * <p>One advance rather than {@link #produced} once per version and then
     * {@link #closed}: a reader between the two would see a run still held
     * that has already written everything, and a run that names half of what
     * it made.
     *
     * @param versions {@code Type/id/version}, in the order the result
     *                 carried them
     */
    public Run closed(Run run, List<String> versions) {
        requireAction(run, "close");
        return update(run, closing(versions));
    }

    /** What closing over a committed result writes: the versions named, and done. */
    private java.util.function.UnaryOperator<State> closing(List<String> versions) {
        return snapshot -> answered(producing(versions).apply(snapshot)
                .withStanding(snapshot.standing().as(Status.COMPLETED)));
    }

    /** The versions named among what the run produced, beyond a watermark past a few. */
    private java.util.function.UnaryOperator<State> producing(List<String> versions) {
        return snapshot -> {
            Run.Produced before = snapshot.produced();
            List<String> named = new ArrayList<>(before.versions());
            Map<String, Long> watermark = new LinkedHashMap<>(before.watermark());
            for (String version : versions) {
                if (named.size() < NAMED_VERSIONS) {
                    named.add(version);
                } else {
                    String[] parts = version.split("/");
                    watermark.merge(parts[0], Long.parseLong(parts[2]), Math::max);
                }
            }
            return snapshot.withProduced(new Run.Produced(List.copyOf(named),
                    Map.copyOf(watermark), before.counted() + versions.size()));
        };
    }

    /**
     * A run whose result the tenant would not commit: ended, with the
     * tenant's reason, and nothing written.
     *
     * <p>Ended rather than released, which is the whole distinction. A
     * released run is taken again because another attempt may succeed; a
     * result refused for what it says — a record the profile rejects, an
     * identity already held, a type the step never declared it writes —
     * would be refused again in the same words. Retrying it would be a loop
     * nobody is told about, so it ends, and the asker reads why.
     *
     * <p>Not narrowed by the step's actions, for the reason releasing is
     * not: a step must not be able to refuse to hear that its result was
     * refused.
     */
    public Run refused(Run run, String because) {
        return update(run, snapshot -> snapshot.withStanding(
                snapshot.standing().as(Status.FAILED).because(because)).withRefused(because));
    }

    /**
     * A closed run, or one waiting for people, deliberately open to
     * automation again (REQ-DBO-PROC-CLOSED-CAN-BE-REOPENED).
     *
     * <p>Discovering a close was wrong must not require inventing a second
     * run to disagree with the first: the run itself becomes claimable again
     * — ready, with no executor and its attempts counted afresh — with the
     * reason on the record. It goes through the step's declared {@code reopen} action,
     * which is what a supervisor's role will later narrow: reopening
     * is the judgment the action vocabulary exists for.
     */
    public Run reopen(Run run, String because) {
        return reopen(run, because, true);
    }

    /**
     * The same, saying whether automation may take it again or only a
     * person — what a person who has looked at a failure decides.
     */
    public Run reopen(Run run, String because, boolean automation) {
        requireAction(run, "reopen");
        // A refusal is a reason the run ENDED, and a reopened run has not —
        // so the reason goes with the ending rather than outliving it.
        return update(run, snapshot -> snapshot.withStanding(snapshot.standing()
                        .as(Status.READY).openTo(automation).because(because).attempted(0)
                        .notBefore(null)).withRefused(null)
                .withWindow(snapshot.window() == null ? null
                        : new Run.Window(snapshot.window().collect(), null))
                .withAssignment(
                new Run.Assignment(
                        snapshot.assignment() == null ? null : snapshot.assignment().at(),
                        null, because, null)));
    }

    /**
     * Given to people: ready, open to people alone, with why — and let go of
     * any claim it was under, or a run still under somebody's lease could be
     * taken by nobody until the lease ran out, and a list of what waits for a
     * person would not show it meanwhile.
     *
     * <p>What a step's outcome comes to when it needs somebody, what nothing
     * automated took, and what a sweep found wrong.
     */
    public Run forPeople(Run run, String because) {
        return update(run, givenToPeople(because));
    }

    /** What giving a run to people writes: ready for a person, and no claim on it. */
    private static java.util.function.UnaryOperator<State> givenToPeople(String because) {
        return snapshot -> {
            State given = snapshot.withStanding(snapshot.standing().as(Status.READY)
                    .openTo(false).notBefore(null).because(because));
            return snapshot.assignment() == null ? given
                    : given.withAssignment(new Run.Assignment(snapshot.assignment().at(),
                            snapshot.assignment().executor(), snapshot.assignment().note(),
                            null));
        };
    }

    /**
     * A checkpoint: what this run has done so far, counted.
     *
     * <p>A count's name becomes an envelope path, so it is checked here rather
     * than at the write: a hyphen in a name is a mistake the caller made, and
     * finding out at the write means the whole pass is lost for it.
     */
    public Run tally(Run run, Map<String, Long> counts) {
        counts.keySet().forEach(name ->
                cloud.jengu.dbo.core.api.Paths.requireValid("tally_" + name));
        return update(run, snapshot -> snapshot.withTally(counts));
    }

    /**
     * The correlation this work was handed, echoed and never interpreted
     * (REQ-DBO-PROC-CORRELATION-TRAVELS-OPAQUE).
     */
    public Run correlated(Run run, String correlation) {
        return update(run, snapshot -> snapshot.withCorrelation(correlation));
    }

    /**
     * The trace context this work travels under, carried and never read
     * (REQ-DBO-PROC-TRACE-RIDES-THE-LANE).
     *
     * <p>A run claimed here and performed by a worker elsewhere is one causal chain
     * living in two processes, and nothing else can join it: the far end is a
     * process this store does not run, so no workflow engine can supply the
     * link and no counter can show it.
     *
     * <p>Carried, never minted. Where a caller already has a chain, a context
     * invented here would root a second one that looks authoritative and is
     * not — so a run nobody traced has none, and that is the honest answer
     * rather than a gap to fill.
     */
    public Run traced(Run run, String traceContext) {
        return update(run, snapshot -> snapshot.withTrace(traceContext));
    }

    /**
     * What waits for automation at a step now, oldest first, asked of the runs
     * themselves rather than of the work feed.
     *
     * <p>For a participant whose cursor is behind: the feed carries the store's
     * own work as much as anybody's, and reading it fifty events at a time
     * reaches a run started an hour ago only after every event before it.
     *
     * <p>Only runs authored here: another replica's run, kept here as its
     * copy, may be read here and never taken, and it stays ready here for as
     * long as its copy says so. Counted among the oldest, such copies filled
     * every answer at a step and the runs started here behind them were
     * never offered; so the answer reads past them, page by page.
     */
    public List<Run> readyFor(String step, int limit) {
        int asking = limit;
        while (true) {
            List<StoredObject> page = store.select(Criteria.of(WorkModel.TYPE)
                    .eq("step", EnvelopeValue.of(step))
                    .eq("status", EnvelopeValue.of(Status.READY.wire()))
                    .eq("eligible", EnvelopeValue.of("automation"))
                    .sortByLastUpdated(true)
                    .limit(asking));
            List<Run> ready = page.stream().map(Run::of)
                    .filter(run -> !WorkModel.authoredElsewhere(run.key()))
                    .limit(limit).toList();
            // Asked again for more, as many more as were copies: what is read
            // past is counted, never skipped by a moment two runs share.
            if (ready.size() >= limit || page.size() < asking || asking >= READ_PAST) {
                return ready;
            }
            asking = Math.min(READ_PAST, asking * 2);
        }
    }

    /** The most ready runs one answer reads at a step, copies among them, to find its own. */
    private static final int READ_PAST = 10_000;

    /** A run by the store's id, which is what a feed event names. */
    public Optional<Run> byId(String id) {
        return store.get(WorkModel.TYPE, id).map(Run::of);
    }

    /** A run by its own key. */
    public Optional<Run> byKey(String key) {
        return store.getByIdentifier(WorkModel.TYPE, List.of(WorkModel.key(key)))
                .stream().findFirst().map(Run::of);
    }

    /**
     * What is waiting for one kind of actor — the list an operator opens is
     * {@link Awaits#PERSON}: ready, and open to people alone.
     */
    public List<Run> awaiting(Awaits who) {
        return store.select(who.narrowing(Criteria.of(WorkModel.TYPE))).stream()
                .map(Run::of).toList();
    }

    /**
     * The runs an operator is asking about: newest first, narrowed by whatever
     * they said and by nothing they did not.
     *
     * <p>Every filter is an envelope value, so this is a query rather than a
     * scan that reads payloads to decide — which also means it says nothing
     * about what any run was over (REQ-DBO-PROC-RUN-ENVELOPE-DISCLOSES-STATE-NOT-SUBJECT).
     *
     * @param process null for any
     * @param step    null for any
     * @param who     who owes the next act, or null for any
     * @param limit   how many, because a console that prints ten thousand rows
     *                has answered nothing
     */
    public List<Run> matching(String process, String step, Awaits who, int limit) {
        Criteria criteria = Criteria.of(WorkModel.TYPE).sortByLastUpdated(false).limit(limit);
        if (process != null) {
            criteria.eq("process", EnvelopeValue.of(process));
        }
        if (step != null) {
            criteria.eq("step", EnvelopeValue.of(step));
        }
        if (who != null) {
            who.narrowing(criteria);
        }
        return store.select(criteria).stream().map(Run::of).toList();
    }

    /**
     * What was asked across from here at one step and waits to be carried:
     * open to automation, oldest first, so what waited longest is carried
     * first and nothing waits behind a position in the tenant's work.
     */
    public List<Run> askedAcross(String process, String step, int limit) {
        return store.select(Awaits.MACHINE.narrowing(Criteria.of(WorkModel.TYPE)
                        .eq("process", EnvelopeValue.of(process))
                        .eq("step", EnvelopeValue.of(step))
                        .eq("crossing", EnvelopeValue.of("asked")))
                        .sortByLastUpdated(true).limit(limit))
                .stream().map(Run::of).toList();
    }

    /**
     * Why a run that nobody holds is still waiting, said on it without taking
     * it — and only while it is still ready and nobody's, so a claim landing
     * first is never overwritten by somebody's account of why there was none.
     *
     * @return the run as written, or empty when it moved on first
     */
    public Optional<Run> waiting(Run run, String because) {
        return advanceIf(run, "waiting",
                current -> current.status() == Status.READY && (current.assignment() == null
                        || current.assignment().executor() == null),
                snapshot -> snapshot.withStanding(snapshot.standing().because(because)));
    }

    /**
     * The automation backlog: work at this step, here, that nothing automated
     * took and so waits for a person
     * (REQ-DBO-PROC-FALL-THROUGH-IS-COUNTABLE). A number, per step and per
     * zone, rather than an opinion about how much is automated.
     */
    public long backlog(String process, String step, Scope at) {
        return store.count(Awaits.PERSON.narrowing(Criteria.of(WorkModel.TYPE)
                .eq("process", EnvelopeValue.of(process))
                .eq("step", EnvelopeValue.of(step))
                .eq("scope", EnvelopeValue.of(at.wire()))));
    }

    /**
     * The children of a run, of one step, that are over and were last changed
     * before a moment — what a retention over them may remove. Open ones are
     * never among them, however old: work nobody finished is not history.
     */
    public List<String> over(Run parent, String process, String step,
            java.time.Instant before, int limit) {
        return store.select(Criteria.of(WorkModel.TYPE)
                        .eq("parent", EnvelopeValue.of(parent.key()))
                        .eq("process", EnvelopeValue.of(process))
                        .eq("step", EnvelopeValue.of(step))
                        .lastUpdated(Criteria.RangeOp.LT, before)
                        .limit(limit)).stream()
                .filter(stored -> !Run.of(stored).open())
                .map(cloud.jengu.dbo.core.api.StoredObject::id).toList();
    }

    /** The items of a run, open and closed. */
    public List<Run> items(Run parent) {
        return store.select(Criteria.of(WorkModel.TYPE)
                        .eq("parent", EnvelopeValue.of(parent.key()))).stream()
                .map(Run::of).toList();
    }

    /**
     * How many items one pass closes at most, whether for being a second item
     * of a reference or for not being found again.
     *
     * <p>Each close is a version, its history and an outbox row, all under the
     * stream's lock. A store that holds millions of items raised again drains
     * over many rounds this way, and every round stays short.
     */
    static final int CLOSES_PER_PASS = 1000;

    /**
     * The records the work still open here names: each run's item and every
     * record its slots refer to, as {@code type/id} — what a run that has yet
     * to be performed is over, which it needs when it is.
     *
     * <p>The tenant's own work and nothing of the store's: a stream's sweep
     * holds an item for every record it has seen, and is not work about any
     * of them. Nor a mirror, which is an account of work done elsewhere.
     */
    public Set<String> namedByOpenWork() {
        Set<String> named = new java.util.HashSet<>();
        try (java.util.stream.Stream<Run> open = openWork()) {
            open.forEach(run -> named.addAll(over(run).values()));
        }
        return named;
    }

    /**
     * The work still open here, as {@link #namedByOpenWork} reads it, a page
     * at a time. The caller closes it.
     */
    public java.util.stream.Stream<Run> openWork() {
        List<EnvelopeValue> open = java.util.Arrays.stream(Status.values())
                .filter(status -> !status.over())
                .map(status -> EnvelopeValue.of(status.wire())).toList();
        return cloud.jengu.dbo.core.api.Answered
                .pagedBy(store::page, Criteria.of(WorkModel.TYPE).anyOf("status", open)
                        .eq("kind", EnvelopeValue.of(RunKind.PIPELINE.wire())))
                .map(Run::of)
                .filter(run -> !run.process().startsWith("dbo.")
                        && !WorkModel.authoredElsewhere(run.key()));
    }

    /**
     * What a run is over: its item and every record its slots refer to, each
     * {@code type/id} under what names it — {@code item}, or the slot.
     */
    public static java.util.Map<String, String> over(Run run) {
        java.util.Map<String, String> over = new java.util.LinkedHashMap<>();
        if (run.item() != null && run.item().reference() != null) {
            over.put("item: " + run.item().reference(), run.item().reference());
        }
        run.inputs().forEach((slot, filled) -> {
            if (filled.referred()) {
                filled.values().forEach(reference -> over.put(slot + ": " + reference, reference));
            }
        });
        return over;
    }

    /**
     * The open items of a run, every one of them, held at once.
     *
     * <p>For a reader that wants the list. A pass walks them instead and holds
     * one per reference, because a sweep that raised one reference millions of
     * times holds millions of open items.
     */
    public List<Run> openItems(Run parent) {
        try (java.util.stream.Stream<Run> open = openItemsWalked(parent)) {
            return open.toList();
        }
    }

    /**
     * The open items of a run, a page at a time and asked by status. A
     * selection stops at its limit, and a sweep keeps every item it ever
     * closed, so reading them all to find the open ones grows with its history
     * rather than with what is wrong now.
     */
    private java.util.stream.Stream<Run> openItemsWalked(Run parent) {
        return cloud.jengu.dbo.core.api.Answered.pagedBy(store::page,
                        Criteria.of(WorkModel.TYPE)
                                .eq("parent", EnvelopeValue.of(parent.key()))
                                .anyOf("status", Awaits.open().stream()
                                        .map(status -> EnvelopeValue.of(status.wire()))
                                        .toList()))
                .map(Run::of)
                .filter(Run::open);
    }

    /**
     * A pass over a sweep, closing by re-evaluation
     * (REQ-DBO-PROC-CLOSE-BY-RE-EVALUATION).
     *
     * <p>What this pass finds wrong stays open; what it does not find again is
     * closed by the pass itself. So a person fixes the world and the next round
     * closes their card — nobody clicks resolved on a fault that is still live.
     *
     * <p><b>One item per reference, and a bounded number of closes.</b> The
     * sweep's open items are walked, not held: the first for each reference is
     * kept and a second one closed as it is met, so memory grows with what is
     * wrong and never with how often it was raised. Once the pass has closed
     * {@link #CLOSES_PER_PASS} the walk stops, and a pass whose walk stopped
     * cannot tell a reference it has not met from one nobody raised: it raises
     * nothing new and closes nothing for not being found, and leaves both to
     * the first pass whose walk is whole.
     */
    public final class Pass {

        private final Run sweep;
        private final Map<String, Run> before = new LinkedHashMap<>();
        private final Set<String> seen = new java.util.HashSet<>();
        private final Map<String, Long> counts = new LinkedHashMap<>();
        private int closes = CLOSES_PER_PASS;
        private boolean whole = true;

        private Pass(Run sweep) {
            this.sweep = sweep;
            try (java.util.stream.Stream<Run> open = openItemsWalked(sweep)) {
                java.util.Iterator<Run> walk = open.iterator();
                while (walk.hasNext()) {
                    Run item = walk.next();
                    if (item.item() == null
                            || before.putIfAbsent(item.item().reference(), item) == null) {
                        continue;
                    }
                    if (closes == 0) {
                        whole = false;
                        break;
                    }
                    completed(item);
                    closes--;
                }
            }
        }

        /**
         * This item is still wrong, or wrong for the first time.
         *
         * <p>Only what somebody must see: a pass over ten thousand things
         * counts ten thousand and names the handful that need acting on.
         */
        public Pass item(String reference, Failure failure, String message) {
            seen.add(reference);
            Run existing = before.get(reference);
            if (existing == null) {
                // Perhaps open already, further on than the walk went.
                if (whole) {
                    Runs.this.item(sweep, reference, failure, message);
                }
            } else {
                Standing now = Standing.forItem(failure);
                if (existing.status() != now.status()
                        || existing.automation() != now.automation()) {
                    update(existing, snapshot -> snapshot.withStanding(snapshot.standing()
                            .as(now.status()).openTo(now.automation())));
                }
            }
            return this;
        }

        /** A count worth keeping: read, applied, skipped, swept. */
        public Pass counted(String name, long count) {
            counts.put(name, count);
            return this;
        }

        /**
         * Ends the pass: anything not seen again is closed, and the sweep waits
         * for a person while any of its items does.
         */
        public Run done() {
            if (whole) {
                for (Map.Entry<String, Run> held : before.entrySet()) {
                    if (closes == 0) {
                        break;
                    }
                    if (!seen.contains(held.getKey())) {
                        completed(held.getValue());
                        closes--;
                    }
                }
            }
            Run current = byKey(sweep.key()).orElse(sweep);
            if (!counts.isEmpty()) {
                current = tally(current, counts);
            }
            // Asked, not walked: one is enough to say so.
            boolean anybodyWaiting = !store.select(Awaits.PERSON.narrowing(
                    Criteria.of(WorkModel.TYPE)
                            .eq("parent", EnvelopeValue.of(current.key()))).limit(1)).isEmpty();
            // Converged when nothing is left for a person. A sweep is never
            // "finished" — it is either agreeing with the world or not.
            return anybodyWaiting
                    ? forPeople(current, "an outcome of this pass needs somebody")
                    : completed(current);
        }
    }

    /**
     * This run and its items, as the record a face renders.
     *
     * <p>Assembled here because a face never reaches for the store: rendering
     * takes the record as data, so whatever belongs to the run has to arrive
     * with it. Items are children; a subprocess or a continuation elsewhere is
     * a reference in the payload and is not gathered.
     */
    public cloud.jengu.dbo.core.face.RecordProjection.Record asRecord(Run run) {
        // Its items, and only those: a run started under another — every run
        // the tenant starts itself is one, under its system run — is its own
        // record, read by asking for the children of that run.
        return new cloud.jengu.dbo.core.face.RecordProjection.Record(WorkModel.TYPE, run.id(),
                run.versionId(), rendered(run),
                items(run).stream().filter(item -> item.item() != null).map(item ->
                        new cloud.jengu.dbo.core.face.RecordProjection.Record(WorkModel.TYPE,
                                item.id(), item.versionId(), rendered(item), item.domains()))
                        .toList(),
                run.domains());
    }

    /**
     * The run as it is held, with what a reader of it needs and the record
     * cannot say of itself: the id of the run it is part of, so the reference
     * resolves; and, for a run written before runs said when they were
     * authored, the moment its first version was written.
     */
    private byte[] rendered(Run run) {
        byte[] held = store.get(WorkModel.TYPE, run.id())
                .orElseThrow(() -> new IllegalStateException("run " + run.key() + " has gone"))
                .payload();
        StringBuilder facts = new StringBuilder();
        if (run.parent() != null) {
            byKey(run.parent()).ifPresent(parent -> facts.append(",\"parentId\":")
                    .append(Json.quoted(parent.id())));
        }
        if (run.authored() == null) {
            List<cloud.jengu.dbo.core.api.StoredObject> versions =
                    store.history(WorkModel.TYPE, run.id());
            if (!versions.isEmpty() && versions.get(0).lastUpdated() != null) {
                facts.append(",\"authored\":")
                        .append(Json.quoted(versions.get(0).lastUpdated().toString()));
            }
        }
        if (facts.isEmpty()) {
            return held;
        }
        String json = new String(held, StandardCharsets.UTF_8);
        return (json.substring(0, json.lastIndexOf('}')) + facts + "}")
                .getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------- writing

    /**
     * Who holds the run as it stands, carried through an advance that is not
     * a change of hands. Progress and resolution move the deadline and the
     * account; only a claim, a release and a reopening change hands.
     */
    private static String claimantOf(State snapshot) {
        return snapshot.assignment() == null ? null : snapshot.assignment().claimant();
    }

    /** The role a person holds the run as, carried through the same advances. */
    private static String roleOf(State snapshot) {
        return snapshot.assignment() == null ? null : snapshot.assignment().role();
    }

    /** Which claim the run stands under, carried through the same advances. */
    private static String holdOf(State snapshot) {
        return snapshot.assignment() == null ? null : snapshot.assignment().hold();
    }

    private State state(Run run) {
        return new State(run.key(), run.process(), run.step(), run.kind(), Standing.of(run),
                run.parent(), run.correlation(), run.trace(), run.tally(), run.item(),
                run.domains(),
                run.assignment(), run.produced(), run.stepVersion(), run.inputs(),
                run.milestone(), run.requester(), run.refused(), run.window(), run.crossing(),
                run.owner());
    }

    /**
     * A run this replica is advancing must be this replica's own.
     *
     * <p>A mirror is a read-only account of somebody else's
     * work. Across two stores with a lagging lane, "the deadline passed" and
     * "the checkpoint is in flight" can both be true, and a peer acting on the
     * first would have the work done twice — so the side that authored a run
     * is the only side that advances it, and a deadline is judged only where
     * the run lives.
     *
     * <p>The consequence is accepted rather than hidden: a replica that
     * dies holding work it authored keeps that work until it returns. Moving
     * it is an operator's deliberate act, not something a clock infers from a
     * lane that is merely behind.
     */
    private static void refuseIfAuthoredElsewhere(Run run, String what) {
        if (WorkModel.authoredElsewhere(run.key())) {
            throw new NotOurs(run.key(), what);
        }
    }

    /** A run belonging to another replica, and the act that was refused. */
    public static final class NotOurs extends IllegalStateException {
        public NotOurs(String key, String what) {
            super("run '" + key + "' was authored by another replica — it may be read "
                    + "here and not " + what + "; the side that authored it is the side "
                    + "that advances it");
        }
    }

    /**
     * Tells whoever is waiting, when this run is now there to be taken.
     *
     * <p>Here rather than at each verb that might produce one, because the two
     * places a run lands — the write and the advance — are the two places it
     * can become claimable, and a list of verbs to remember is a list somebody
     * eventually adds to without remembering.
     *
     * <p>Claimable means nobody is holding it: a run under an unexpired claim
     * has a taker already, and waking somebody for it would be inviting a race
     * that the claim exists to have settled.
     */
    private Run announced(Run run) {
        if (claimable == Claimable.NOBODY) {
            return run;
        }
        if (!run.forAutomation(java.time.Instant.now())) {
            return run;
        }
        try {
            claimable.appeared(run);
        } catch (RuntimeException listenerFailed) {
            // The work happened whether or not anybody was told, and the
            // taker's own poll is underneath this — so a listener cannot fail
            // a write that already landed.
            //
            // Not logged HERE, and that is not an oversight: this module
            // carries the core and nothing else, and a logging dependency
            // bought for one line would be paid by every bundle that embeds
            // it. Saying so is the listener's job, where a logger already
            // exists — see the contract on Claimable.
            ignored(listenerFailed);
        }
        return run;
    }

    /** Named, so that swallowing this reads as a decision rather than a gap. */
    private static void ignored(RuntimeException listenersOwnProblem) {
        // deliberately nothing; see announced()
    }

    /**
     * The moment a run was authored, written into every version of it: once,
     * as it is first written, and carried by each write after.
     *
     * <p>In the payload and not taken from the store's first version, so a
     * run a place performed carries its own beginning home rather than the
     * moment its copy arrived; and so a screen ordering by it reads one field
     * rather than a history per run. A run written before this was kept has
     * none, and keeps having none.
     */
    private static byte[] authored(byte[] payload, java.time.Instant authored) {
        if (authored == null) {
            return payload;
        }
        String json = new String(payload, StandardCharsets.UTF_8);
        return (json.substring(0, json.lastIndexOf('}')) + ",\"authored\":"
                + Json.quoted(authored.toString()) + "}").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * A first version, authored at the moment it says it was written: one
     * instant for both, so a run never reads as having moved before it began.
     */
    private static byte[] authoredAsWritten(byte[] payload) {
        java.util.regex.Matcher at = java.util.regex.Pattern.compile("\"at\":\"([^\"]+)\"")
                .matcher(new String(payload, StandardCharsets.UTF_8));
        String written = null;
        while (at.find()) {
            written = at.group(1);
        }
        return authored(payload, written == null ? null : java.time.Instant.parse(written));
    }

    private Run write(State state) {
        if (WorkModel.authoredElsewhere(state.key())) {
            // A locally authored key that looked mirrored would be advanceable
            // nowhere and would collide with a real mirror on arrival. Refused
            // where it is cheap, rather than discovered on a lane.
            throw new IllegalArgumentException("'" + WorkModel.AUTHOR_SEPARATOR
                    + "' separates a replica from a run's key and cannot appear in one: "
                    + state.key());
        }
        PutResult result = store.putIfAbsent(IdentityRef.identifier(WorkModel.KEY_SYSTEM,
                state.key()), PutRequest.create(WorkModel.TYPE, authoredAsWritten(state.payload())));
        return announced(byKey(state.key()).orElseThrow(() -> new IllegalStateException(
                "a run was written as " + result.id() + " and cannot be read back")));
    }

    /**
     * How many times an advance re-reads and tries again before it gives up.
     *
     * <p>Small on purpose. A conflict here is two writers meeting, not a queue:
     * the replica that authored a run is the only one that advances it, so
     * the other writer is a sweep of this replica's own or a lane delivering
     * a mirrored version, and either resolves in the next read. A number large
     * enough to outlast real contention would be large enough to hold a
     * request open while something else is wrong.
     */
    private static final int ATTEMPTS = 4;

    /**
     * Advances a run, re-reading and re-applying if somebody wrote first.
     *
     * <p><b>The change is a function of what is there, not a payload computed
     * before the read.</b> That is the whole of why this can retry: a
     * pre-computed payload replayed onto a newer version silently discards
     * whatever the other writer did, so a retry would be a clobber wearing a
     * retry's clothes. Applied to the snapshot each time, the advance lands on
     * top of what happened meanwhile.
     *
     * <p>{@link #claim} does the same conditional write and catches its
     * conflict deliberately — losing a claim IS the answer. This did not catch
     * anything at all, and everything a pass does to its own record comes
     * through here, so a second writer at the wrong moment threw out of the
     * pass, past the loop that turns a refused item into a card, and out of
     * whatever door was asking. The work had happened; only the account of it
     * was lost, which is the worst way round.
     */
    private Run update(Run run, java.util.function.UnaryOperator<State> change) {
        return advanceIf(run, "advanced", current -> true, change).orElseThrow();
    }

    /**
     * An advance a holder makes, landing only while the run still stands
     * under the claim the holder was handed
     * (REQ-DBO-PROC-ONLY-THE-HOLDER-ACTS-ON-A-RUN).
     *
     * <p>The claim is read off the run the caller holds — the one its claim
     * handed it, or one a verb handed back since — and never off the store's
     * copy, which names whoever holds the run now. Judged on the version the
     * write replaces and written conditionally on it, as a claim is: a
     * hand-back or another claim that lands between the read and the write
     * makes this write the one that loses, and the re-read finds the run
     * stands under somebody else's claim. So two writers racing one run
     * cannot both win, whichever of them is first — and a replica of the
     * same executor is somebody else.
     */
    private Run advanceHeld(Run run, Executor holder, String what,
            java.util.function.UnaryOperator<State> change) {
        String hold = run.hold();
        return advanceIf(run, what, current -> current.heldUnder(holder, hold), change)
                .orElseThrow(() -> new NotHeld(run.key(), holder, what));
    }

    /**
     * An advance the client holding a run at the step door makes — the
     * starter that asked for it, or a person who claimed it there — landing
     * only while the run is still that client's
     * (REQ-DBO-PROC-ONLY-THE-HOLDER-ACTS-ON-A-RUN).
     *
     * <p>The same discipline as {@link #advanceHeld}: asked of the version
     * the write replaces, from this store's clock, and written conditionally
     * on it, so a lease that lapsed and was handed back, or a lane that took
     * the run, between the door's look and this write is the write that
     * landed first.
     */
    private Run advanceHeldByClient(Run run, String claimant, String what,
            java.util.function.UnaryOperator<State> change) {
        return advanceIf(run, what, current -> current.heldBy(claimant, clock.instant()), change)
                .orElseThrow(() -> new NotHeld("run '" + run.key() + "' is not held by "
                        + claimant + ", so it is not " + what + " in its name — somebody acted "
                        + "on the run since it was taken"));
    }

    /**
     * Advances a run, re-reading and re-applying if somebody wrote first — and
     * only while what the advance is about is still so.
     *
     * <p><b>The change is a function of what is there, not a payload computed
     * before the read.</b> That is the whole of why this can retry: a
     * pre-computed payload replayed onto a newer version silently discards
     * whatever the other writer did. So the change is applied to the version
     * read here, never to the run the caller was holding: a caller's copy is
     * a view of some earlier version, and applied to it the advance would
     * restore that version over whatever happened since — a hand-back undone
     * by a release from somebody who no longer held the run.
     *
     * <p><b>What the advance is about is asked of the same version.</b> A
     * write that is right only while the run stands some way — held by this
     * executor, still lapsed, still held back — asks it of the version it is
     * about to replace, so a write landing in between is noticed by the
     * conflict rather than written over.
     *
     * @return the run as advanced, or empty when it no longer stands as the
     *         advance needs, in which case nothing was written
     */
    private Optional<Run> advanceIf(Run run, String what,
            java.util.function.Predicate<Run> stillSo,
            java.util.function.UnaryOperator<State> change) {
        refuseIfAuthoredElsewhere(run, what);
        for (int attempt = 1; ; attempt++) {
            Run current = byKey(run.key()).orElseThrow(
                    () -> new IllegalStateException("run " + run.key() + " has gone"));
            if (!stillSo.test(current)) {
                return Optional.empty();
            }
            State before = state(current);
            State state = change.apply(before);
            // Compared as state, never as bytes: the payload is stamped with
            // the moment it is written, and a tally's counts come out in no
            // fixed order.
            if (state.equals(before)) {
                // Nothing to say. Every write is an event each participant of
                // the tenant reads through, and a sweep is advanced once a
                // round whether or not its round found anything: written all
                // the same, an idle stream put a second's bookkeeping in front
                // of every run a participant had yet to reach.
                return Optional.of(current);
            }
            try {
                store.put(new PutRequest(WorkModel.TYPE, current.id(), current.versionId(),
                        authored(state.payload(), current.authored())));
                return Optional.of(announced(byKey(state.key()).orElseThrow()));
            } catch (cloud.jengu.dbo.core.api.VersionConflictException lost) {
                if (attempt == ATTEMPTS) {
                    throw new Contended(run.key(), lost);
                }
                // Read what they wrote, and ask again on top of it.
            }
        }
    }

    /**
     * An advance that kept losing the race for its own record.
     *
     * <p>Its own type rather than the engine's conflict, because the two mean
     * different things to whoever catches it: a conflict says a write did not
     * land, and this says the WORK is fine and the account of it is not. A
     * caller holding a result somebody is waiting for should answer with the
     * result — a tally the store admits it could not keep is worth more than a
     * failure about an application that largely happened.
     */
    public static final class Contended extends IllegalStateException {
        public Contended(String key, Throwable cause) {
            super("run '" + key + "' was written by somebody else on every attempt to advance "
                    + "it; what it records is behind, and what it recorded about is not",
                    cause);
        }
    }


    /**
     * Where a run stands and who may take it next, kept apart: three facts,
     * and one word for all of them could not say any of them alone.
     *
     * @param status       where it is in its life
     * @param automation   whether automation may take it as well as a person.
     *                     A person may always take an open run, so this is the
     *                     whole of eligibility
     * @param notBefore    when it may next be taken, or null for now
     * @param statusReason why it stands so, in words, or null
     * @param attempts     how many times automation has failed it in a way the
     *                     step declared would pass
     * @param addressee    who alone may take it, or null for whoever holds its step
     */
    record Standing(Status status, boolean automation, java.time.Instant notBefore,
            String statusReason, int attempts,
            cloud.jengu.dbo.core.process.RetryPolicy retry, Run.Addressee addressee) {

        /** Open, unclaimed, and anybody's to take. */
        static final Standing OPEN = new Standing(Status.READY, true, null, null, 0, null, null);

        static Standing of(Run run) {
            return new Standing(run.status() == null ? Status.READY : run.status(),
                    run.automation(), run.notBefore(), run.statusReason(), run.attempts(),
                    run.retry(), run.addressee());
        }

        Standing as(Status status) {
            return new Standing(status, automation, notBefore, statusReason, attempts, retry,
                    addressee);
        }

        Standing because(String reason) {
            return new Standing(status, automation, notBefore, reason, attempts, retry,
                    addressee);
        }

        Standing openTo(boolean automation) {
            return new Standing(status, automation, notBefore, statusReason, attempts, retry,
                    addressee);
        }

        Standing notBefore(java.time.Instant when) {
            return new Standing(status, automation, when, statusReason, attempts, retry,
                    addressee);
        }

        Standing attempted(int attempts) {
            return new Standing(status, automation, notBefore, statusReason, attempts, retry,
                    addressee);
        }

        Standing addressedTo(Run.Addressee addressee) {
            return new Standing(status, automation, notBefore, statusReason, attempts, retry,
                    addressee);
        }

        Standing retrying(cloud.jengu.dbo.core.process.RetryPolicy retry) {
            return new Standing(status, automation, notBefore, statusReason, attempts, retry,
                    addressee);
        }

        /**
         * A sweep's outcome, by what failed: one that may pass is held for the
         * next pass and is nobody's card, and every other waits for a person.
         */
        static Standing forItem(Failure failure) {
            return failure == Failure.UNREACHABLE
                    ? OPEN.as(Status.ON_HOLD)
                    : OPEN.openTo(false);
        }
    }

    /** The payload shape, in one place, so no caller authors a run by hand. */
    private record State(String key, String process, String step, RunKind kind, Standing standing,
            String parent, String correlation, String trace, Map<String, Long> tally, Run.Item item,
            List<String> domains, Run.Assignment assignment, Run.Produced produced,
            String stepVersion, Map<String, RunSlot> inputs, Run.Milestone milestone,
            String requester, String refused, Run.Window window, Run.Crossing crossing,
            String owner) {

        /** A run nobody is named as holding. */
        State(String key, String process, String step, RunKind kind, Standing standing,
                String parent, String correlation, String trace, Map<String, Long> tally,
                Run.Item item, List<String> domains, Run.Assignment assignment,
                Run.Produced produced, String stepVersion, Map<String, RunSlot> inputs,
                Run.Milestone milestone, String requester, String refused, Run.Window window,
                Run.Crossing crossing) {
            this(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester,
                    refused, window, crossing, null);
        }

        /** A run that stays in the tenant it was asked for in. */
        State(String key, String process, String step, RunKind kind, Standing standing,
                String parent, String correlation, String trace, Map<String, Long> tally,
                Run.Item item, List<String> domains, Run.Assignment assignment,
                Run.Produced produced, String stepVersion, Map<String, RunSlot> inputs,
                Run.Milestone milestone, String requester, String refused, Run.Window window) {
            this(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester,
                    refused, window, null);
        }

        /** A run whose asker collects nothing. */
        State(String key, String process, String step, RunKind kind, Standing standing,
                String parent, String correlation, String trace, Map<String, Long> tally,
                Run.Item item, List<String> domains, Run.Assignment assignment,
                Run.Produced produced, String stepVersion, Map<String, RunSlot> inputs,
                Run.Milestone milestone, String requester, String refused) {
            this(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester,
                    refused, null);
        }

        /** A reference is a string; an object is itself. */
        private static String value(RunSlot slot, String raw) {
            return slot.referred() ? Json.quoted(raw) : raw;
        }

        /** The pre-inputs shape — every run that fills no slots. */
        State(String key, String process, String step, RunKind kind, Standing standing,
                String parent, String correlation, String trace, Map<String, Long> tally, Run.Item item,
                List<String> domains, Run.Assignment assignment, Run.Produced produced,
                String stepVersion) {
            this(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, Map.of());
        }

        /** The pre-milestone shape. */
        State(String key, String process, String step, RunKind kind, Standing standing,
                String parent, String correlation, String trace, Map<String, Long> tally, Run.Item item,
                List<String> domains, Run.Assignment assignment, Run.Produced produced,
                String stepVersion, Map<String, RunSlot> inputs) {
            this(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, null, null, null);
        }

        State withStanding(Standing standing) {
            return new State(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester, refused, window, crossing, owner);
        }

        State withTally(Map<String, Long> tally) {
            return new State(key, process, step, kind, standing, parent, correlation, trace,
                    Map.copyOf(tally), item, domains, assignment, produced, stepVersion,
                    inputs, milestone, requester, refused, window, crossing, owner);
        }

        State withAssignment(Run.Assignment assignment) {
            return new State(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester, refused, window, crossing, owner);
        }

        State withProduced(Run.Produced produced) {
            return new State(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester, refused, window, crossing, owner);
        }

        State withTrace(String trace) {
            return new State(key, process, step, kind, standing, parent, correlation, trace,
                    tally, item, domains, assignment, produced, stepVersion, inputs, milestone, requester, refused, window, crossing, owner);
        }

        State withCorrelation(String correlation) {
            return new State(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester, refused, window, crossing, owner);
        }

        State withMilestone(Run.Milestone milestone) {
            return new State(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester, refused, window, crossing, owner);
        }

        State withWindow(Run.Window window) {
            return new State(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester, refused,
                    window, crossing, owner);
        }

        State withCrossing(Run.Crossing crossing) {
            return new State(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester, refused,
                    window, crossing, owner);
        }

        State withRefused(String refused) {
            return new State(key, process, step, kind, standing, parent, correlation, trace, tally, item,
                    domains, assignment, produced, stepVersion, inputs, milestone, requester, refused, window, crossing, owner);
        }

        byte[] payload() {
            StringBuilder json = new StringBuilder(256)
                    .append("{\"key\":").append(Json.quoted(key))
                    .append(",\"process\":").append(Json.quoted(process))
                    .append(",\"step\":").append(Json.quoted(step))
                    .append(",\"kind\":").append(Json.quoted(kind.wire()))
                    .append(",\"status\":").append(Json.quoted(standing.status().wire()))
                    .append(",\"performerType\":").append(standing.automation()
                            ? "[\"automation\",\"person\"]" : "[\"person\"]");
            if (standing.addressee() != null) {
                json.append(",\"for\":{");
                String comma = "";
                if (standing.addressee().place() != null) {
                    json.append("\"place\":").append(Json.quoted(standing.addressee().place()));
                }
                if (standing.addressee().provider() != null) {
                    json.append("\"provider\":")
                            .append(Json.quoted(standing.addressee().provider()));
                    if (!standing.addressee().joined().isEmpty()) {
                        json.append(",\"joined\":[").append(String.join(",",
                                standing.addressee().joined().stream().map(Json::quoted)
                                        .toList())).append(']');
                    }
                }
                if (standing.addressee().client() != null) {
                    json.append("\"client\":").append(Json.quoted(standing.addressee().client()));
                    comma = ",";
                }
                if (standing.addressee().executor() != null) {
                    json.append(comma).append("\"executor\":")
                            .append(Json.quoted(standing.addressee().executor()));
                }
                json.append('}');
            }
            if (standing.notBefore() != null) {
                json.append(",\"notBefore\":")
                        .append(Json.quoted(standing.notBefore().toString()));
            }
            if (standing.statusReason() != null) {
                json.append(",\"statusReason\":").append(Json.quoted(standing.statusReason()));
            }
            if (standing.attempts() > 0) {
                json.append(",\"attempts\":").append(standing.attempts());
            }
            if (standing.retry() != null) {
                json.append(",\"retry\":{\"after\":")
                        .append(Json.quoted(standing.retry().after()))
                        .append(",\"attempts\":").append(standing.retry().attempts())
                        .append(",\"on\":[");
                for (int at = 0; at < standing.retry().on().size(); at++) {
                    json.append(at == 0 ? "" : ",")
                            .append(Json.quoted(standing.retry().on().get(at)));
                }
                json.append("]}");
            }
            if (parent != null) {
                json.append(",\"parent\":").append(Json.quoted(parent));
            }
            if (correlation != null) {
                json.append(",\"correlation\":").append(Json.quoted(correlation));
            }
            if (trace != null) {
                json.append(",\"trace\":").append(Json.quoted(trace));
            }
            if (!tally.isEmpty()) {
                json.append(",\"tally\":{");
                boolean first = true;
                for (Map.Entry<String, Long> count : tally.entrySet()) {
                    if (!first) {
                        json.append(',');
                    }
                    first = false;
                    json.append(Json.quoted(count.getKey())).append(':').append(count.getValue());
                }
                json.append('}');
            }
            if (assignment != null) {
                if (assignment.at() != null) {
                    json.append(",\"scope\":").append(Json.quoted(assignment.at().wire()));
                }
                if (assignment.executor() != null) {
                    Executor executor = assignment.executor();
                    json.append(",\"executor\":{\"name\":").append(Json.quoted(executor.name()))
                            .append(",\"version\":").append(Json.quoted(executor.version()))
                            .append(",\"provider\":").append(Json.quoted(executor.provider()))
                            .append(",\"scope\":").append(Json.quoted(executor.scope().wire()))
                            .append('}');
                }
                if (assignment.note() != null) {
                    json.append(",\"note\":").append(Json.quoted(assignment.note()));
                }
                if (assignment.until() != null) {
                    json.append(",\"until\":")
                            .append(Json.quoted(assignment.until().toString()));
                }
                if (assignment.claimant() != null) {
                    json.append(",\"claimant\":").append(Json.quoted(assignment.claimant()));
                }
                if (assignment.role() != null) {
                    json.append(",\"role\":").append(Json.quoted(assignment.role()));
                }
                if (assignment.hold() != null) {
                    json.append(",\"hold\":").append(Json.quoted(assignment.hold()));
                }
            }
            if (stepVersion != null) {
                json.append(",\"stepVersion\":").append(Json.quoted(stepVersion));
            }
            if (requester != null) {
                json.append(",\"requester\":").append(Json.quoted(requester));
            }
            if (owner != null) {
                json.append(",\"owner\":").append(Json.quoted(owner));
            }
            if (crossing != null) {
                json.append(",\"crossing\":{\"id\":").append(Json.quoted(crossing.id()))
                        .append(",\"from\":").append(Json.quoted(crossing.from()))
                        .append(",\"to\":").append(Json.quoted(crossing.to()));
                if (crossing.askerRun() != null) {
                    json.append(",\"askerRun\":").append(Json.quoted(crossing.askerRun()));
                }
                if (crossing.reader() != null) {
                    json.append(",\"reader\":").append(Json.quoted(crossing.reader()));
                }
                if (crossing.arrived() != null) {
                    json.append(",\"arrived\":").append(Json.quoted(crossing.arrived()));
                }
                json.append('}');
            }
            if (refused != null) {
                json.append(",\"refused\":").append(Json.quoted(refused));
            }
            if (window != null) {
                json.append(",\"collect\":").append(Json.quoted(window.collect().toString()));
                if (window.until() != null) {
                    json.append(",\"collectUntil\":")
                            .append(Json.quoted(window.until().toString()));
                }
            }
            if (!inputs.isEmpty()) {
                json.append(",\"inputs\":{");
                boolean first = true;
                for (Map.Entry<String, RunSlot> slot : inputs.entrySet()) {
                    json.append(first ? "" : ",").append(Json.quoted(slot.getKey())).append(':');
                    RunSlot filled = slot.getValue();
                    // A given object is written as the object it is, not as a
                    // string holding one: the run's record and the request that
                    // authored it are then the same shape, and a reader needs
                    // no marker to tell a reference from an object.
                    if (filled.many()) {
                        json.append('[');
                        for (int at = 0; at < filled.values().size(); at++) {
                            json.append(at == 0 ? "" : ",")
                                    .append(value(filled, filled.values().get(at)));
                        }
                        json.append(']');
                    } else {
                        json.append(value(filled, filled.one()));
                    }
                    first = false;
                }
                json.append('}');
            }
            if (milestone != null) {
                json.append(",\"milestone\":{\"name\":").append(Json.quoted(milestone.name()))
                        .append(",\"position\":").append(milestone.position())
                        .append(",\"total\":").append(milestone.total()).append('}');
            }
            if (produced != null && produced.counted() > 0) {
                json.append(",\"produced\":{\"counted\":").append(produced.counted());
                if (!produced.versions().isEmpty()) {
                    json.append(",\"versions\":[");
                    for (int i = 0; i < produced.versions().size(); i++) {
                        json.append(i == 0 ? "" : ",")
                                .append(Json.quoted(produced.versions().get(i)));
                    }
                    json.append(']');
                }
                if (!produced.watermark().isEmpty()) {
                    json.append(",\"watermark\":{");
                    boolean first = true;
                    for (Map.Entry<String, Long> mark : produced.watermark().entrySet()) {
                        json.append(first ? "" : ",").append(Json.quoted(mark.getKey()))
                                .append(':').append(mark.getValue());
                        first = false;
                    }
                    json.append('}');
                }
                json.append('}');
            }
            if (!domains.isEmpty()) {
                json.append(",\"domains\":[");
                for (int i = 0; i < domains.size(); i++) {
                    json.append(i == 0 ? "" : ",").append(Json.quoted(domains.get(i)));
                }
                json.append(']');
            }
            if (item != null) {
                json.append(",\"item\":{\"reference\":").append(Json.quoted(item.reference()))
                        .append(",\"failure\":").append(Json.quoted(item.failure().wire()))
                        .append(",\"message\":").append(Json.quoted(item.message()))
                        .append('}');
            }
            return json.append(",\"at\":").append(Json.quoted(java.time.Instant.now().toString()))
                    .append('}').toString().getBytes(StandardCharsets.UTF_8);
        }
    }
}
