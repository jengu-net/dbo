package cloud.jengu.dbo.runner.transport;

import java.util.Map;

/**
 * What a place said to a call: the fields it answered with, or why it could not answer.
 *
 * @param key     the call answered
 * @param fields  what the answer carries, empty when it failed
 * @param failure why the place could not answer, or null when it did
 */
public record CallAnswer(String key, Map<String, Object> fields, String failure) {

    public CallAnswer {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("an answer names the call it answers");
        }
        fields = fields == null ? Map.of() : Map.copyOf(fields);
    }

    /** The call answered with these fields. */
    public static CallAnswer of(String key, Map<String, Object> fields) {
        return new CallAnswer(key, fields, null);
    }

    /**
     * Fields as a wire read them: a tree of maps, lists and scalars, taken as it is, keyed by string. What a call
     * carries is the place's and its origin's to read; the wire says nothing of its shape.
     */
    public static Map<String, Object> fieldsOf(Object read) {
        Map<String, Object> fields = new java.util.LinkedHashMap<>();
        if (read instanceof Map<?, ?> map) {
            map.forEach((name, value) -> fields.put(String.valueOf(name), value));
        }
        return fields;
    }

    /** The call not answered, and why. */
    public static CallAnswer failed(String key, String failure) {
        return new CallAnswer(key, Map.of(), failure == null ? "the place could not answer" : failure);
    }
}
