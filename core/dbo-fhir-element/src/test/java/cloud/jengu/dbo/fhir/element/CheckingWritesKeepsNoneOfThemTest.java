package cloud.jengu.dbo.fhir.element;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.hl7.fhir.r5.elementmodel.Element;
import org.hl7.fhir.validation.codesystem.CodingsObserver;
import org.hl7.fhir.validation.instance.InstanceValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checking a write keeps none of it once the write is answered, beyond the last few writes each pooled checker has
 * seen (REQ-DBO-VER-CHECKING-WRITES-KEEPS-NONE-OF-THEM).
 *
 * <p>The library's coding observer keeps every coding a validator has seen, each holding its write's whole tree, and
 * nothing it offers empties that list. Read here by reflection, because the leak is in what the library keeps and
 * nowhere else is it visible short of a heap dump.
 */
class CheckingWritesKeepsNoneOfThemTest {

    private static final int WRITES = 4 * ElementPayloads.VALIDATOR_USES + ElementPayloads.VALIDATOR_USES / 2;

    private static byte[] observation(int n) {
        return ("""
                {"resourceType":"Observation","status":"final",
                 "category":[{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/observation-category",
                   "code":"laboratory"}]}],
                 "code":{"coding":[{"system":"http://loinc.org","code":"1988-5"}]},
                 "valueString":"%d"}""".formatted(n)).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a pooled checker holds the codings of a bounded number of writes, however many it has checked")
    @Proving(DboPromises.VER_CHECKING_WRITES_KEEPS_NONE_OF_THEM)
    void aPooledCheckerHoldsABoundedNumberOfWrites() throws Exception {
        ElementPayloads payloads = new ElementPayloads(ElementVersion.of("r5").context());

        for (int n = 0; n < WRITES; n++) {
            Element document = payloads.read("Observation", observation(n));
            payloads.check("Observation", document, null);
        }

        List<InstanceValidator> pooled = payloads.pooled();
        assertFalse(pooled.isEmpty(), "nothing pooled: the bound is then not what is being shown");
        for (InstanceValidator validator : pooled) {
            int seen = seen(validator);
            assertTrue(seen <= 2 * ElementPayloads.VALIDATOR_USES,
                    "a pooled checker still holds " + seen + " codings after " + WRITES + " writes");
        }
    }

    /** How many codings a validator's observer still holds. */
    private static int seen(InstanceValidator validator) throws Exception {
        Field observer = InstanceValidator.class.getDeclaredField("codingObserver");
        observer.setAccessible(true);
        Field list = CodingsObserver.class.getDeclaredField("list");
        list.setAccessible(true);
        return ((List<?>) list.get(observer.get(validator))).size();
    }
}
