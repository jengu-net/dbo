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

    /**
     * Who signs the origin's people in, for the place to check a call's asker itself: the origin's issuer and the
     * keys it signs with now.
     *
     * @throws cloud.jengu.dbo.core.api.StoreUnreachableException when the origin cannot be reached
     */
    Vouching vouching();

    /**
     * The origin's authority as a place checks a call's asker against it: for calls only, never a sign-in on the
     * place's own pages.
     *
     * @param issuer the issuer its tokens name
     * @param jwks   the keys it signs with, as a JSON Web Key Set
     */
    record Vouching(String issuer, String jwks) {}

    /**
     * The person a call was asked by, as the place checked them against its origin's keys.
     *
     * @param subject  who the token was issued to
     * @param person   the practitioner they are at the origin, by reference there
     * @param scopes   what the origin granted them
     * @param roles    the roles they hold there
     */
    record Asker(String subject, String person, java.util.List<String> scopes, java.util.List<String> roles) {

        public Asker {
            scopes = scopes == null ? java.util.List.of() : java.util.List.copyOf(scopes);
            roles = roles == null ? java.util.List.of() : java.util.List.copyOf(roles);
        }
    }

    /** Checks a call's asker: the person its token names, or nobody the place answers. */
    @FunctionalInterface
    interface Askers {
        Optional<Asker> verified(String token);
    }

    /**
     * What a place answered, and what its trail says of it.
     *
     * @param fields  the answer's fields
     * @param subject who the answer was about, by the answering system's own reference only — never an identifying
     *                code or name — or null when it names nobody
     * @param matched how many the question matched, or null when it does not say
     */
    record Answer(java.util.Map<String, Object> fields, String subject, Integer matched) {

        public Answer {
            fields = fields == null ? java.util.Map.of() : java.util.Map.copyOf(fields);
        }
    }

    /** A call the place will not answer, and why: refused, not failed. */
    final class Refused extends RuntimeException {

        public Refused(String why) {
            super(why);
        }
    }

    /** How a call to a place ended. */
    enum Ended {
        /** Answered. */
        ANSWERED,
        /** Refused before anything answered it: the asker could not be checked, or the place's checks said no. */
        REFUSED,
        /** Taken, and not answered: whatever answers it could not. */
        FAILED
    }

    /**
     * The place's trail, told how every call ended (decision 014): who asked, what, how it ended and why, and what the
     * answer said of whom — never the question's fields or the answer's.
     */
    @FunctionalInterface
    interface Trail {

        /** Told nothing. */
        Trail NONE = (call, asker, ended, why, answer) -> {};

        /**
         * @param asker  the person who asked as the place checked them, empty when it could not
         * @param why    why it was refused or failed, or null when answered
         * @param answer what was answered, or null when it was not
         */
        void ended(Call call, Optional<Asker> asker, Ended ended, String why, Answer answer);
    }

    /** Answers the calls of one kind a place takes. */
    interface Answerer {

        /** The kind answered: a step the tenant declares answered live, by its code. */
        String kind();

        /**
         * The answer's fields, for a person the place has checked.
         *
         * @throws RuntimeException when the place cannot answer, which the asker is told
         */
        java.util.Map<String, Object> answer(Asker asker, java.util.Map<String, Object> slots);

        /**
         * The answer with what the place's trail says of it: whom it was about, by the answering system's own
         * reference, and how many it matched. An answerer that can say either says it here.
         */
        default Answer answered(Asker asker, java.util.Map<String, Object> slots) {
            return new Answer(answer(asker, slots), null, null);
        }
    }
}
