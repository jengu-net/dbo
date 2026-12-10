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
    }
}
