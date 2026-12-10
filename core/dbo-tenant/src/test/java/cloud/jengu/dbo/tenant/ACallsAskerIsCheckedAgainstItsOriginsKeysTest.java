package cloud.jengu.dbo.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.jengu.dbo.auth.Jwk;
import cloud.jengu.dbo.auth.Jws;
import cloud.jengu.dbo.auth.OriginCallers;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A place checks a call's asker itself, against the keys its origin signs its people in with (decision 014), and
 * takes nobody else's word for who asked.
 */
class ACallsAskerIsCheckedAgainstItsOriginsKeysTest {

    private static final String ORIGIN = "https://clinic.example/t/clinic/oidc";

    private final KeyPair origin = keys();
    private final AtomicReference<String> jwks = new AtomicReference<>(jwks("k1", origin));
    private final AtomicInteger fetched = new AtomicInteger();
    private final OriginCallers callers = new OriginCallers(() -> {
        fetched.incrementAndGet();
        return new OriginCallers.Keys(ORIGIN, jwks.get());
    });

    @Test
    @DisplayName("a person the origin signed in is the asker, with the roles and scopes it gave them")
    @Proving(DboPromises.SYNC_A_PLACE_ANSWERS_ONLY_A_PERSON_ITS_ORIGIN_SIGNED_IN)
    void aPersonTheOriginSignedInIsTheAsker() {
        String token = signed("k1", origin, ORIGIN, "Practitioner/mari", later(), null);

        OriginCallers.Caller asker = callers.verified(token).orElseThrow();

        assertEquals("mari", asker.subject());
        assertEquals("Practitioner/mari", asker.person());
        assertEquals(List.of("work/clinic.patient.find"), asker.scopes());
        assertEquals(List.of("internal-medicine.doctor"), asker.roles());
    }

    @Test
    @DisplayName("anybody else's token, a lapsed one, a refresh token, a system's and a tampered one name nobody")
    @Proving(DboPromises.SYNC_A_PLACE_ANSWERS_ONLY_A_PERSON_ITS_ORIGIN_SIGNED_IN)
    void anyOtherTokenNamesNobody() {
        KeyPair elsewhere = keys();
        assertTrue(callers.verified(signed("k1", elsewhere, ORIGIN, "Practitioner/mari", later(), null)).isEmpty(),
                "signed with a key the origin does not hold, under the origin's own key id");
        assertTrue(callers.verified(signed("k1", origin, "https://other.example/oidc", "Practitioner/mari", later(),
                null)).isEmpty(), "another issuer");
        assertTrue(callers.verified(signed("k1", origin, ORIGIN, "Practitioner/mari",
                System.currentTimeMillis() / 1000 - 60, null)).isEmpty(), "lapsed");
        assertTrue(callers.verified(signed("k1", origin, ORIGIN, "Practitioner/mari", later(), "refresh")).isEmpty(),
                "a refresh token");
        assertTrue(callers.verified(signed("k1", origin, ORIGIN, null, later(), null)).isEmpty(),
                "a system, not a person");
        String token = signed("k1", origin, ORIGIN, "Practitioner/mari", later(), null);
        String[] parts = token.split("\\.");
        String tampered = parts[0] + "." + parts[1].substring(0, parts[1].length() - 2) + "AA." + parts[2];
        assertTrue(callers.verified(tampered).isEmpty(), "tampered");
        assertTrue(callers.verified("not a token").isEmpty());
    }

    @Test
    @DisplayName("a key the origin turns to is fetched once, and a key nobody holds asks the origin no more often "
            + "than every half minute")
    @Proving(DboPromises.SYNC_A_PLACE_ANSWERS_ONLY_A_PERSON_ITS_ORIGIN_SIGNED_IN)
    void aNewKeyIsFetchedAndAnUnknownOneIsNotAskedForAgainAndAgain() {
        callers.verified(signed("k1", origin, ORIGIN, "Practitioner/mari", later(), null)).orElseThrow();
        assertEquals(1, fetched.get());

        KeyPair rotated = keys();
        jwks.set(jwks("k2", rotated));
        assertTrue(callers.verified(signed("k2", rotated, ORIGIN, "Practitioner/mari", later(), null)).isEmpty(),
                "within the half minute the new key is not fetched yet");
        assertTrue(callers.verified(signed("k3", keys(), ORIGIN, "Practitioner/mari", later(), null)).isEmpty());
        assertEquals(1, fetched.get(), "unknown keys asked the origin again and again");

        OriginCallers fresh = new OriginCallers(() -> new OriginCallers.Keys(ORIGIN, jwks.get()));
        assertTrue(fresh.verified(signed("k2", rotated, ORIGIN, "Practitioner/mari", later(), null)).isPresent(),
                "a key the origin turned to");
    }

    private static long later() {
        return System.currentTimeMillis() / 1000 + 300;
    }

    private static String signed(String kid, KeyPair keys, String issuer, String person, long exp, String typ) {
        String claims = "{\"iss\":\"" + issuer + "\",\"sub\":\"mari\",\"exp\":" + exp
                + ",\"scope\":\"work/clinic.patient.find\",\"roles\":[\"internal-medicine.doctor\"]"
                + (person == null ? ",\"client_id\":\"mari\"" : ",\"fhirUser\":\"" + person + "\"")
                + (typ == null ? "" : ",\"typ\":\"" + typ + "\"") + "}";
        return Jws.sign(kid, claims, keys.getPrivate());
    }

    private static String jwks(String kid, KeyPair keys) {
        return "{\"keys\":[" + Jwk.render(kid, (RSAPublicKey) keys.getPublic()) + "]}";
    }

    private static KeyPair keys() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
