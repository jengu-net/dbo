package cloud.jengu.dbo.work;

import cloud.jengu.dbo.core.process.StepDeclaration;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import cloud.jengu.dbo.core.api.IdentityRef;
import cloud.jengu.dbo.core.api.PutRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A participant at a busy place, whose work feed is mostly the store's own.
 *
 * <p>A poll read fifty events of the work feed and kept the runs for its
 * steps. At a place where the feed carried millions of the sync stream's runs,
 * the participant's cursor was eight million events behind, and a run started
 * there now would have been reached in about eight days.
 */
class AParticipantBehindItsFeedStillFindsItsWorkTest {

    private static final String STEP_ID = "fleet.appliance.report";
    private static final String STEP = "report";

    private final WorkInMemory held = new WorkInMemory();
    private final Runs runs = new Runs(held.store());
    private final Executor ward = new Executor("ward-1", "1", "hogwarts", Scope.BASELINE);

    @Test
    @DisplayName("a run started behind thousands of the store's own runs is offered on the next "
            + "poll, and what is started after it is read from the feed")
    @Proving(DboPromises.PROC_A_PARTICIPANT_BEHIND_ITS_FEED_STILL_FINDS_ITS_WORK)
    void aRunBehindTheStoresOwnWorkIsFound() {
        Participation participation = new Participation(runs, held.feed(), ward.name(),
                Set.of(STEP), ward, ward.name());
        for (int round = 0; round < 3_000; round++) {
            runs.pipeline("dbo.sync.stream", "apply");
        }
        Run started = started();

        assertEquals(List.of(started.key()), keys(participation.poll(50)),
                "a run behind the store's own work was not offered on the next poll");
        assertEquals(0L, participation.lag(), "having found its work, the participant is still "
                + "behind the events that would have told it");

        Run next = started();
        assertEquals(List.of(next.key()), keys(participation.poll(50)),
                "the feed did not carry what was started after the participant caught up");
    }

    @Test
    @DisplayName("another replica's runs kept here as copies, ready and older than any run "
            + "started here, fill no poll: the run started behind them is offered, by the feed "
            + "and when behind it")
    @Proving(DboPromises.PROC_A_PARTICIPANT_BEHIND_ITS_FEED_STILL_FINDS_ITS_WORK)
    void anotherReplicasCopiesDoNotHideTheWorkStartedHere() {
        Participation participation = new Participation(runs, held.feed(), ward.name(),
                Set.of(STEP), ward, ward.name());
        copiesFrom("site-b", 3);
        Run first = started();
        assertEquals(List.of(first.key()), keys(participation.poll(50)),
                "the feed offered another replica's copies, which nobody here may take");
        participation.claim(first, java.time.Duration.ofMinutes(5)).orElseThrow();

        copiesFrom("site-b", 120);
        for (int round = 0; round < 3_000; round++) {
            runs.pipeline("dbo.sync.stream", "apply");
        }
        Run behind = started();
        assertEquals(List.of(behind.key()), keys(participation.poll(50)),
                "behind its feed, the participant was offered the oldest ready runs — another "
                        + "replica's copies — and not the run started here");
    }

    /** Runs another replica authored at this step, kept here as the sync keeps them. */
    private void copiesFrom(String replica, int count) {
        WorkInMemory there = new WorkInMemory();
        Runs theirs = new Runs(there.store());
        for (int i = 0; i < count; i++) {
            Run run = theirs.filling(StepDeclaration.of(STEP_ID, "1", WorkModel.DOMAIN),
                    RunKind.PIPELINE, cloud.jengu.dbo.core.UuidV7.newId(), Map.of(), null, null,
                    null, null);
            String payload = new String(there.store().get(WorkModel.TYPE, run.id()).orElseThrow()
                    .payload(), StandardCharsets.UTF_8);
            String mirrored = WorkModel.mirroredKey(replica, run.key());
            held.store().putIfAbsent(IdentityRef.identifier(WorkModel.KEY_SYSTEM, mirrored),
                    PutRequest.create(WorkModel.TYPE, payload.replace(
                            "\"key\":\"" + run.key() + "\"", "\"key\":\"" + mirrored + "\"")
                            .getBytes(StandardCharsets.UTF_8)));
        }
    }

    private Run started() {
        return runs.filling(StepDeclaration.of(STEP_ID, "1", WorkModel.DOMAIN), RunKind.PIPELINE,
                cloud.jengu.dbo.core.UuidV7.newId(), Map.of(), null, null, null, null);
    }

    private static List<String> keys(List<Run> offered) {
        return offered.stream().map(Run::key).toList();
    }
}
