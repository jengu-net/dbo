package cloud.jengu.dbo.core.wire;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON — the same reader every module here keeps its own copy of.
 *
 * <p>Package-private and deliberately not shared: a store that ships one JSON
 * library to its consumers has made a dependency decision on their behalf,
 * and this one parses and renders trees of {@code Map}, {@code List},
 * {@code String}, {@code Long}, {@code BigDecimal}, {@code Boolean} and null,
 * which is the whole of what {@link RecordWire} needs.
 */
final class Json {

    private Json() {}

    static Object parse(String json) {
        return new Parser(json, null).whole();
    }

    /**
     * The same, except that a member named {@code rawField} is kept as the
     * text it arrived as rather than parsed into a tree.
     *
     * <p>For a value this reader's caller does not read and only passes on.
     * Parsing one into maps and strings and rendering it back establishes that
     * it was JSON and nothing else — while costing a tree, a StringBuilder and
     * a second copy of every byte, all of which were already in the argument.
     */
    static Object parse(String json, String rawField) {
        return new Parser(json, rawField).whole();
    }

    static String str(Object node, String field) {
        Object value = ((Map<?, ?>) node).get(field);
        if (value == null) {
            throw new IllegalArgumentException("missing field: " + field);
        }
        return String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    static List<Object> array(Object node, String field) {
        Object value = ((Map<?, ?>) node).get(field);
        return value instanceof List<?> list ? (List<Object>) list : List.of();
    }

    static List<String> strings(Object node, String field) {
        return array(node, field).stream().map(String::valueOf).toList();
    }

    static long num(Object node, String field) {
        Object value = ((Map<?, ?>) node).get(field);
        if (!(value instanceof Number n)) {
            throw new IllegalArgumentException("not a number: " + field);
        }
        return n.longValue();
    }

    /** Re-serializes a parsed subtree (objects, arrays, strings, numbers, booleans). */
    static String render(Object node) {
        StringBuilder sb = new StringBuilder();
        render(node, sb);
        return sb.toString();
    }

    private static void render(Object node, StringBuilder sb) {
        switch (node) {
            case null -> sb.append("null");
            case Map<?, ?> map -> {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    sb.append('"').append(e.getKey()).append("\":");
                    render(e.getValue(), sb);
                }
                sb.append('}');
            }
            case List<?> list -> {
                sb.append('[');
                for (int i = 0; i < list.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    render(list.get(i), sb);
                }
                sb.append(']');
            }
            case RecordWire.Raw raw -> sb.append(raw.text());
            case String str -> {
                sb.append('"');
                for (char c : str.toCharArray()) {
                    switch (c) {
                        case '"' -> sb.append("\\\"");
                        case '\\' -> sb.append("\\\\");
                        default -> {
                            if (c < 0x20) {
                                sb.append(String.format("\\u%04x", (int) c));
                            } else {
                                sb.append(c);
                            }
                        }
                    }
                }
                sb.append('"');
            }
            // Plain where it was read plain: BigDecimal's own toString turns
            // 0.0000001 into 1E-7, and a decimal read from a literal with no
            // exponent has a scale of zero or more.
            case java.math.BigDecimal decimal -> sb.append(
                    decimal.scale() >= 0 ? decimal.toPlainString() : decimal.toString());
            default -> sb.append(node);
        }
    }

    private static final class Parser {
        private final String s;
        private final String rawField;
        private int i;

        Parser(String s, String rawField) {
            this.s = s;
            this.rawField = rawField;
        }

        /**
         * The text as one value and nothing else. Text that only begins like JSON — a proxy's
         * {@code 404 page not found}, read as far as the number — is refused, never read as
         * part of a value.
         */
        Object whole() {
            Object value = parseValue();
            skipWs();
            if (i < s.length()) {
                throw notJson("text after the value");
            }
            return value;
        }

        /** Refused as what it is: text that is not JSON, quoted so the reader of the refusal can tell what came. */
        private IllegalArgumentException notJson(String why) {
            String quoted = s.length() > 80 ? s.substring(0, 80) + "…" : s;
            return new IllegalArgumentException("not JSON (" + why + " at " + i + "): " + quoted.strip());
        }

        Object parseValue() {
            skipWs();
            if (i >= s.length()) {
                throw notJson("no value");
            }
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                default -> parseLiteral();
            };
        }

        private Map<String, Object> parseObject() {
            Map<String, Object> out = new LinkedHashMap<>();
            i++;
            skipWs();
            if (s.charAt(i) == '}') {
                i++;
                return out;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                i++; // :
                if (key.equals(rawField)) {
                    skipWs();
                    int from = i;
                    skipValue();
                    out.put(key, new RecordWire.Raw(s.substring(from, i)));
                } else {
                    out.put(key, parseValue());
                }
                skipWs();
                char c = s.charAt(i++);
                if (c == '}') {
                    return out;
                }
            }
        }

        private List<Object> parseArray() {
            List<Object> out = new ArrayList<>();
            i++;
            skipWs();
            if (s.charAt(i) == ']') {
                i++;
                return out;
            }
            while (true) {
                out.add(parseValue());
                skipWs();
                char c = s.charAt(i++);
                if (c == ']') {
                    return out;
                }
            }
        }

        private String parseString() {
            StringBuilder sb = new StringBuilder();
            i++;
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    char esc = s.charAt(i++);
                    switch (esc) {
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            sb.append((char) Integer.parseInt(s, i, i + 4, 16));
                            i += 4;
                        }
                        default -> sb.append(esc);
                    }
                } else {
                    sb.append(c);
                }
            }
        }

        /** Past a value without building it: the span is all the caller wants. */
        private void skipValue() {
            skipWs();
            char c = s.charAt(i);
            switch (c) {
                case '{', '[' -> skipNested();
                case '"' -> skipString();
                default -> skipLiteral();
            }
        }

        private void skipNested() {
            int depth = 0;
            while (true) {
                char c = s.charAt(i);
                // A brace inside a string is text, not structure, so strings
                // are stepped over whole rather than scanned for delimiters.
                if (c == '"') {
                    skipString();
                    continue;
                }
                i++;
                if (c == '{' || c == '[') {
                    depth++;
                } else if ((c == '}' || c == ']') && --depth == 0) {
                    return;
                }
            }
        }

        private void skipString() {
            i++;
            while (true) {
                char c = s.charAt(i++);
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    return;
                }
            }
        }

        private void skipLiteral() {
            while (i < s.length() && "-+.0123456789eEtruefalsnl".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
        }

        private Object parseLiteral() {
            int start = i;
            while (i < s.length() && "-+.0123456789eEtruefalsnl".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            String literal = s.substring(start, i);
            return switch (literal) {
                case "true" -> Boolean.TRUE;
                case "false" -> Boolean.FALSE;
                case "null" -> null;
                default -> {
                    try {
                        yield number(literal);
                    } catch (NumberFormatException notANumber) {
                        // A word that is no literal — "no available server" begins with one — is
                        // text that is not JSON, not a number written wrong.
                        i = start;
                        throw notJson("not a value");
                    }
                }
            };
        }

        /**
         * A number as written. A whole one is a {@code Long}; anything else is
         * a {@code BigDecimal} built from the literal, because that is how the
         * store carries a decimal everywhere else and the only form that keeps
         * its precision — a FHIR {@code 37.40} read as a double is written
         * back as {@code 37.4}, which is a different value to FHIR.
         */
        private static Number number(String literal) {
            if (literal.indexOf('.') < 0 && literal.indexOf('e') < 0
                    && literal.indexOf('E') < 0) {
                try {
                    return Long.parseLong(literal);
                } catch (NumberFormatException tooLong) {
                    // Past a long, and still exact as a decimal.
                }
            }
            return new java.math.BigDecimal(literal);
        }

        private void skipWs() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }
    }

    /**
     * A JSON string literal, escaped — the only writing this parser's module
     * does, and it belongs beside the reading so the two agree about what a
     * string is.
     */
    static String quoted(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
