package cloud.jengu.dbo.auth;

import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A tenant's people as one of its places checks them when they call it (decision 014): a token the tenant's own
 * authority signed, verified against that authority's keys, naming a practitioner there.
 *
 * <p><b>For calls only.</b> This is not the place's authority and is never registered with it: a person checked here
 * is the asker of one call, and signs in on none of the place's pages, whose authority verifies its own tokens and
 * trusts nobody else's for them.
 */
public final class OriginCallers {

    /** How often the keys are fetched again for a token signed with a key not held. */
    static final Duration REFETCH = Duration.ofSeconds(30);

    /**
     * Who signs the origin's people in.
     *
     * @param issuer the issuer its tokens name
     * @param jwks   the keys it signs with now, as a JSON Web Key Set
     */
    public record Keys(String issuer, String jwks) {}

    /**
     * A person as a call's asker.
     *
     * @param subject who the token was issued to
     * @param person  the practitioner they are at the origin, by reference there
     * @param scopes  what the origin granted them
     * @param roles   the roles they hold there
     */
    public record Caller(String subject, String person, List<String> scopes, List<String> roles) {

        public Caller {
            scopes = List.copyOf(scopes);
            roles = List.copyOf(roles);
        }
    }

    private final Supplier<Keys> keys;
    private final Clock clock;
    private final Map<String, RSAPublicKey> held = new ConcurrentHashMap<>();
    private volatile String issuer;
    private volatile Instant fetched = Instant.EPOCH;

    /** @param keys who signs the origin's people in, fetched again when a token names a key not held */
    public OriginCallers(Supplier<Keys> keys) {
        this(keys, Clock.systemUTC());
    }

    OriginCallers(Supplier<Keys> keys, Clock clock) {
        this.keys = keys;
        this.clock = clock;
    }

    /** The person a token names, when the origin signed it for them and it stands now; nobody otherwise. */
    public Optional<Caller> verified(String token) {
        try {
            Jws.Parts parts = Jws.parse(token);
            RSAPublicKey key = held.get(parts.kid());
            if (key == null || issuer == null) {
                fetch();
                key = held.get(parts.kid());
            }
            Object claims = Json.parse(parts.claimsJson());
            if (key == null || issuer == null || !issuer.equals(Json.strOpt(claims, "iss"))
                    || !Jws.verify(parts, key)) {
                return Optional.empty();
            }
            if (Json.num(claims, "exp") < clock.instant().getEpochSecond()) {
                return Optional.empty();
            }
            if ("refresh".equals(Json.strOpt(claims, "typ"))) {
                return Optional.empty();
            }
            String person = Json.strOpt(claims, "fhirUser");
            if (person == null || !person.startsWith("Practitioner/")) {
                // A client of the origin's, not a person: a call is a person's question.
                return Optional.empty();
            }
            String scope = Json.strOpt(claims, "scope");
            List<String> roles = new ArrayList<>(Json.strings(claims, "roles"));
            Json.strings(claims, "practitionerRoles").stream().filter(role -> !roles.contains(role))
                    .forEach(roles::add);
            return Optional.of(new Caller(Json.str(claims, "sub"), person,
                    scope == null || scope.isBlank() ? List.of() : List.of(scope.split(" ")), roles));
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    /** The origin's keys again, at most once in {@link #REFETCH}: a token with a key nobody holds asks no more. */
    private synchronized void fetch() {
        Instant now = clock.instant();
        if (issuer != null && fetched.plus(REFETCH).isAfter(now)) {
            return;
        }
        fetched = now;
        Keys fresh = keys.get();
        Object jwks = Json.parse(fresh.jwks());
        for (Object jwk : Json.array(jwks, "keys")) {
            held.put(Json.str(jwk, "kid"), Jwk.parse(Json.render(jwk)));
        }
        issuer = fresh.issuer();
    }
}
