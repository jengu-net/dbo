package cloud.jengu.dbo.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A trail entry keeps what it is told as it was said: a reason quoting a setting's name, a path with a backslash, a
 * line break — each read back unchanged, and none breaks the entry.
 */
class ATrailEntryKeepsWhatItIsToldAsItWasSaidTest {

    @Test
    @DisplayName("a reason quoting a setting's name, a backslash and a line break are read back as they were said")
    @Proving(DboPromises.POL_AN_ENTRY_KEEPS_WHAT_IT_IS_TOLD_AS_IT_WAS_SAID)
    void whatAnEntryIsToldIsReadBackAsItWasSaid() {
        String reason = "this lab system does not allow database queries now: its setting "
                + "\"Database queries allowed until\" says when they are";
        Map<String, String> detail = new LinkedHashMap<>();
        detail.put("kind", "edge.database.query");
        detail.put("reason", reason);
        detail.put("path", "C:\\data\\ester");
        detail.put("lines", "one\ntwo\ttabbed");

        byte[] entry = AuditModel.entry("Practitioner/\"quoted\"", "custom", "none", null, "ok", null, "call",
                detail, null, null);

        Object read = Json.parse(new String(entry, StandardCharsets.UTF_8));
        assertEquals("Practitioner/\"quoted\"", Json.str(read, "actor"));
        Object said = ((Map<?, ?>) read).get("detail");
        assertEquals(reason, Json.str(said, "reason"), "the reason was not kept as it was said");
        assertEquals("C:\\data\\ester", Json.str(said, "path"));
        assertEquals("one\ntwo\ttabbed", Json.str(said, "lines"));
    }
}
