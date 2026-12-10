package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.core.api.Caller;
import cloud.jengu.dbo.rest.AuditProjection;
import cloud.jengu.dbo.runner.transport.Call;
import cloud.jengu.dbo.runner.transport.Calls;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Every call to a place on the place's trail (decision 014), answered or refused: an entry recorded as the person who
 * asked, saying which kind they asked, in which roles, how it ended and why, how many it matched and whom it was
 * about by the answering system's own reference. The question's fields and the answer's are never on it. Recorded at
 * the place and carried home with the rest of its trail.
 */
final class CallTrail implements Calls.Trail {

    /** The code a call's entry is recorded under. */
    static final String CODE = "call";

    /** Who an entry names when the place could not check who asked. */
    static final String UNCHECKED = "unchecked-caller";

    private final Supplier<AuditProjection.Recorder> recorder;

    /** @param recorder the place's own recorder, or null while it keeps no trail */
    CallTrail(Supplier<AuditProjection.Recorder> recorder) {
        this.recorder = recorder;
    }

    @Override
    public void ended(Call call, Optional<Calls.Asker> asker, Calls.Ended ended, String why, Calls.Answer answer) {
        AuditProjection.Recorder recording = recorder.get();
        if (recording == null) {
            throw new IllegalStateException("this place keeps no trail to record a call on");
        }
        Map<String, String> detail = new LinkedHashMap<>();
        detail.put("kind", call.kind());
        detail.put("outcome", ended.name().toLowerCase(Locale.ROOT));
        asker.filter(person -> !person.roles().isEmpty())
                .ifPresent(person -> detail.put("roles", String.join(" ", person.roles())));
        if (why != null) {
            detail.put("reason", why);
        }
        if (answer != null && answer.matched() != null) {
            detail.put("matched", String.valueOf(answer.matched()));
        }
        if (answer != null && answer.subject() != null) {
            detail.put("subject", answer.subject());
        }
        // The machinery stamps who and when: who is the person the place checked, never the place's own line.
        Caller.set(asker.map(Calls.Asker::person).orElse(UNCHECKED));
        try {
            recording.recordCustom(CODE, null, null, detail);
        } finally {
            Caller.clear();
        }
    }
}
