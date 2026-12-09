package cloud.jengu.dbo.runner.transport;

import java.util.Map;

/**
 * A call an origin hands one of its places (decision 014): a short question asked of a step the tenant declares
 * answered live, answered in the same exchange and kept nowhere.
 *
 * @param key   what names this call, so its answer finds its asker; nothing else is kept of it
 * @param kind  the step asked, by its code
 * @param slots the fields it is asked with
 */
public record Call(String key, String kind, Map<String, Object> slots) {

    public Call {
        if (key == null || key.isBlank() || kind == null || kind.isBlank()) {
            throw new IllegalArgumentException("a call is named by its key and asks a kind");
        }
        slots = slots == null ? Map.of() : Map.copyOf(slots);
    }
}
