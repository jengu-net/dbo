package cloud.jengu.dbo.runner.transport;

import java.util.Optional;
import java.util.Set;

/**
 * A place's line for calls from its origin, as the place holds it (decision 014): one request held open at a time,
 * carrying the answer to the last call and answered with the next. A connection of its own beside the lane's, so a
 * call never waits behind a sweep.
 */
public interface Calls {

    /**
     * Holds a request open at the origin.
     *
     * @param kinds    the kinds of call this place answers
     * @param answered the answer to the call this place was last handed, or null
     * @return the next call for this place, or empty when the origin let the request go quiet
     * @throws cloud.jengu.dbo.core.api.StoreUnreachableException when the origin cannot be reached
     */
    Optional<Call> hold(Set<String> kinds, CallAnswer answered);

    /** Answers the calls of one kind a place takes. */
    interface Answerer {

        /** The kind answered: a step the tenant declares answered live, by its code. */
        String kind();

        /**
         * The answer's fields.
         *
         * @throws RuntimeException when the place cannot answer, which the asker is told
         */
        java.util.Map<String, Object> answer(java.util.Map<String, Object> slots);
    }
}
