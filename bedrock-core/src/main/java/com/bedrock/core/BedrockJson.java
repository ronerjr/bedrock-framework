package com.bedrock.core;

import com.bedrock.exception.BedrockException;
import com.bedrock.exception.BedrockValidationException;

import java.lang.reflect.*;
import java.util.*;

/**
 * Educational, zero-dependency JSON serialization and deserialization engine for Bedrock Java.
 * 
 * ALGORITHMIC STRATEGY:
 * 1. Deserialization: Uses a Recursive Descent Parser (Lexer + Parser) to parse JSON text
 *    into generic in-memory AST nodes (Maps, Lists, Primitives), and then leverages Java Reflection
 *    and Java 21 Record Components to materialize strongly-typed objects.
 * 2. Serialization: Uses Reflection to inspect Records, POJOs, Maps, and Iterables to produce
 *    valid JSON strings.
 *
 * KNOWN LIMITATIONS:
 * - Nesting depth is capped at 128 levels on both parsing and serialization (MAX_NESTING_DEPTH,
 *   MAX_SERIALIZATION_DEPTH). Deeper input is rejected with HTTP 400 or an exception.
 * - Integers beyond Long.MAX_VALUE become Double without a warning, so the value loses precision.
 *   Lab 02 (labs/lab-02-json-roundtrip) shows the case.
 * - POJO binding requires @BedrockBindable and a no-arg constructor (checked at runtime).
 * - Unicode escapes are decoded without validating surrogate pairs: a lone \uD83D is accepted.
 */
public final class BedrockJson {

    // Configurable recursion depth limit to prevent DoS via deeply nested JSON
    private static final int MAX_NESTING_DEPTH = 128;

    private BedrockJson() {
        // Utility class
    }

    // ==========================================
    // SERIALIZATION (Java Object → JSON String)
    // ==========================================

    /**
     * Serializes any Java object (Record, POJO, Map, List, Primitive) to a JSON string.
     */
    /** Maximum nesting depth when serializing; deeper graphs are almost always cycles. */
    private static final int MAX_SERIALIZATION_DEPTH = 128;

    /**
     * Serializes a value to JSON text.
     *
     * <p>Fields annotated with {@link BedrockIgnore} are skipped. Non-finite floating point
     * values are written as {@code null}, because JSON has no representation for them.</p>
     *
     * @param obj The value to serialize.
     * @return The JSON text.
     */
    public static String toJson(Object obj) {
        StringBuilder sb = new StringBuilder();
        writeJson(sb, obj, 0);
        return sb.toString();
    }

    private static void writeJson(StringBuilder sb, Object obj, int depth) {
        if (depth > MAX_SERIALIZATION_DEPTH) {
            throw new BedrockException(
                "Cannot serialize an object graph deeper than " + MAX_SERIALIZATION_DEPTH + " levels (cyclic reference?).",
                "Return DTOs or records without circular references."
            );
        }
        if (obj == null) {
            sb.append("null");
            return;
        }
        if (obj instanceof String str) {
            sb.append('"').append(escapeJsonString(str)).append('"');
            return;
        }
        if (obj instanceof Character ch) {
            sb.append('"').append(escapeJsonString(ch.toString())).append('"');
            return;
        }
        if (obj instanceof Double d && (d.isNaN() || d.isInfinite())) {
            sb.append("null");
            return;
        }
        if (obj instanceof Float f && (f.isNaN() || f.isInfinite())) {
            sb.append("null");
            return;
        }
        if (obj instanceof Number || obj instanceof Boolean) {
            sb.append(obj);
            return;
        }
        if (obj instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append('"').append(escapeJsonString(String.valueOf(entry.getKey()))).append("\":");
                writeJson(sb, entry.getValue(), depth + 1);
            }
            sb.append('}');
            return;
        }
        if (obj instanceof Iterable<?> iter) {
            sb.append('[');
            boolean first = true;
            for (Object item : iter) {
                if (!first) sb.append(',');
                first = false;
                writeJson(sb, item, depth + 1);
            }
            sb.append(']');
            return;
        }
        if (obj.getClass().isArray()) {
            sb.append('[');
            int length = Array.getLength(obj);
            for (int i = 0; i < length; i++) {
                if (i > 0) sb.append(',');
                writeJson(sb, Array.get(obj, i), depth + 1);
            }
            sb.append(']');
            return;
        }
        Class<?> clazz = obj.getClass();
        if (clazz.isRecord()) {
            sb.append('{');
            boolean first = true;
            for (RecordComponent component : clazz.getRecordComponents()) {
                if (isIgnored(clazz, component.getName())) {
                    continue;
                }
                if (!first) sb.append(',');
                first = false;
                try {
                    Method accessor = component.getAccessor();
                    accessor.setAccessible(true);
                    Object val = accessor.invoke(obj);
                    sb.append('"').append(component.getName()).append("\":");
                    writeJson(sb, val, depth + 1);
                } catch (BedrockException nested) {
                    throw nested;
                } catch (Exception e) {
                    throw new BedrockException(
                        "Failed to serialize Record '" + clazz.getSimpleName() + "' component '" + component.getName() + "'.",
                        "Ensure the record component accessor is accessible.",
                        e
                    );
                }
            }
            sb.append('}');
            return;
        }
        sb.append('{');
        boolean first = true;
        for (Field field : clazz.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || Modifier.isTransient(field.getModifiers())
                    || field.isAnnotationPresent(BedrockIgnore.class)) {
                continue;
            }
            if (!first) sb.append(',');
            first = false;
            try {
                field.setAccessible(true);
                Object val = field.get(obj);
                sb.append('"').append(field.getName()).append("\":");
                writeJson(sb, val, depth + 1);
            } catch (BedrockException nested) {
                throw nested;
            } catch (Exception e) {
                throw new BedrockException(
                    "Failed to serialize POJO '" + clazz.getSimpleName() + "' field '" + field.getName() + "'.",
                    "Check reflection access permissions.",
                    e
                );
            }
        }
        sb.append('}');
    }

    /** True when the named field (or record component) of {@code clazz} carries {@link BedrockIgnore}. */
    private static boolean isIgnored(Class<?> clazz, String fieldName) {
        try {
            return clazz.getDeclaredField(fieldName).isAnnotationPresent(BedrockIgnore.class);
        } catch (NoSuchFieldException e) {
            return false;
        }
    }

    /** Java default for a type, used for fields that are not bound from JSON. */
    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        return 0d;
    }

    private static String escapeJsonString(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < ' ') {
                        String hex = "000" + Integer.toHexString(c);
                        sb.append("\\u").append(hex.substring(hex.length() - 4));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    // ============================================
    // DESERIALIZATION (JSON String → Java Object)
    // ============================================

    /**
     * Parses a JSON string into a strongly-typed Java object (Record, POJO, or Primitive).
     */
    @SuppressWarnings("unchecked")
    public static <T> T fromJson(String json, Class<T> targetClass) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        Object parsedNode = new JsonReader(json.trim()).parse();
        return (T) mapNodeToObject(parsedNode, targetClass);
    }

    /**
     * Builds the exception for any problem caused by the client's JSON (syntax errors,
     * wrong value types, malformed numbers). It is a {@link BedrockValidationException},
     * so an unhandled one becomes HTTP 400 instead of 500.
     */
    private static BedrockValidationException malformed(String reason, String action) {
        return new BedrockValidationException("body", null, reason, action);
    }

    /** Returns the JSON node as a Number, or fails with a 400-class validation error. */
    private static Number number(Object node, Class<?> targetClass) {
        if (node instanceof Number n) {
            return n;
        }
        throw malformed(
            "Expected a JSON number for '" + targetClass.getSimpleName() + "' but got " + describe(node) + ".",
            "Send a numeric JSON value (e.g. 42) for this field."
        );
    }

    private static String describe(Object node) {
        if (node == null) return "null";
        if (node instanceof String) return "a string";
        if (node instanceof Boolean) return "a boolean";
        if (node instanceof List<?>) return "an array";
        if (node instanceof Map<?, ?>) return "an object";
        return node.getClass().getSimpleName();
    }

    @SuppressWarnings("unchecked")
    private static Object mapNodeToObject(Object node, Class<?> targetClass) {
        return mapNodeToObject(node, targetClass, targetClass);
    }

    @SuppressWarnings("unchecked")
    private static Object mapNodeToObject(Object node, Class<?> targetClass, Type genericType) {
        if (node == null) {
            return null;
        }

        if (targetClass.equals(Object.class)) {
            return node;
        }

        // Direct primitive / wrapper types
        if (targetClass.equals(String.class)) {
            return String.valueOf(node);
        }
        if (targetClass.equals(int.class) || targetClass.equals(Integer.class)) {
            return number(node, targetClass).intValue();
        }
        if (targetClass.equals(long.class) || targetClass.equals(Long.class)) {
            return number(node, targetClass).longValue();
        }
        if (targetClass.equals(double.class) || targetClass.equals(Double.class)) {
            return number(node, targetClass).doubleValue();
        }
        if (targetClass.equals(float.class) || targetClass.equals(Float.class)) {
            return number(node, targetClass).floatValue();
        }
        if (targetClass.equals(boolean.class) || targetClass.equals(Boolean.class)) {
            if (node instanceof Boolean b) return b;
            return Boolean.parseBoolean(String.valueOf(node));
        }

        if (targetClass.equals(Map.class)) {
            return node;
        }

        if (targetClass.equals(List.class) && node instanceof List<?> list) {
            if (genericType instanceof ParameterizedType pt && pt.getActualTypeArguments().length > 0) {
                Type elemType = pt.getActualTypeArguments()[0];
                if (elemType instanceof Class<?> elemClass) {
                    List<Object> mapped = new ArrayList<>(list.size());
                    for (Object item : list) {
                        mapped.add(mapNodeToObject(item, elemClass, elemClass));
                    }
                    return mapped;
                }
            }
            return list;
        }

        // 🚀 Java 21 Record Deserialization via Canonical Constructor
        if (targetClass.isRecord()) {
            if (!(node instanceof Map<?, ?> map)) {
                throw malformed(
                    "Cannot map JSON node of type " + node.getClass().getSimpleName() + " to Record " + targetClass.getSimpleName(),
                    "Ensure JSON payload matches the Record object format (e.g., { ... })."
                );
            }
            RecordComponent[] components = targetClass.getRecordComponents();
            Class<?>[] paramTypes = new Class<?>[components.length];
            Object[] args = new Object[components.length];

            for (int i = 0; i < components.length; i++) {
                RecordComponent comp = components[i];
                paramTypes[i] = comp.getType();
                if (isIgnored(targetClass, comp.getName())) {
                    args[i] = defaultValue(comp.getType());
                    continue;
                }
                Object rawVal = map.get(comp.getName());
                args[i] = mapNodeToObject(rawVal, comp.getType(), comp.getGenericType());
            }

            try {
                Constructor<?> canonicalConstructor = targetClass.getDeclaredConstructor(paramTypes);
                canonicalConstructor.setAccessible(true);
                return canonicalConstructor.newInstance(args);
            } catch (Exception e) {
                throw new BedrockException(
                    "Failed to instantiate Record '" + targetClass.getSimpleName() + "' via reflection.",
                    "Ensure the record canonical constructor is valid and parameter types match JSON fields.",
                    e
                );
            }
        }

        // Classic POJO Deserialization
        if (node instanceof Map<?, ?> map) {
            if (!targetClass.isAnnotationPresent(BedrockBindable.class)) {
                throw new BedrockException(
                    "Refusing to bind request JSON into '" + targetClass.getSimpleName()
                        + "': the class is not marked @BedrockBindable.",
                    "Annotate the class with @BedrockBindable after reviewing its fields (use @BedrockIgnore on sensitive ones), "
                        + "or bind a record instead: records bind only their constructor parameters."
                );
            }
            try {
                Constructor<?> noArgConstructor = targetClass.getDeclaredConstructor();
                noArgConstructor.setAccessible(true);
                Object instance = noArgConstructor.newInstance();

                for (Field field : targetClass.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || Modifier.isTransient(field.getModifiers())
                            || field.isAnnotationPresent(BedrockIgnore.class)) {
                        continue;
                    }
                    if (map.containsKey(field.getName())) {
                        field.setAccessible(true);
                        Object rawVal = map.get(field.getName());
                        Object mappedVal = mapNodeToObject(rawVal, field.getType());
                        field.set(instance, mappedVal);
                    }
                }
                return instance;
            } catch (Exception e) {
                throw new BedrockException(
                    "Failed to deserialize POJO '" + targetClass.getSimpleName() + "'.",
                    "Ensure '" + targetClass.getSimpleName() + "' has a default no-argument constructor.",
                    e
                );
            }
        }

        throw new BedrockException(
            "Unsupported deserialization target class: " + targetClass.getName(),
            "Bedrock JSON parser supports Java Records, POJOs with no-arg constructors, Maps, and standard types."
        );
    }

    // ============================================
    // RECURSIVE DESCENT JSON READER / PARSER
    // ============================================

    private static class JsonReader {
        private final String src;
        private int pos = 0;
        private int depth = 0;

        public JsonReader(String src) {
            this.src = src;
        }

        public Object parse() {
            skipWhitespace();
            Object result = parseValue();
            skipWhitespace();
            if (pos < src.length()) {
                throw malformed(
                    "Malformed JSON: unexpected characters trailing after JSON payload at position " + pos,
                    "Verify your JSON payload syntax."
                );
            }
            return result;
        }

        private Object parseValue() {
            skipWhitespace();
            if (pos >= src.length()) {
                throw malformed("Malformed JSON: unexpected end of input", "Check if JSON payload is complete.");
            }
            char c = src.charAt(pos);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' || c == 'f') return parseBoolean();
            if (c == 'n') return parseNull();
            if (c == '-' || (c >= '0' && c <= '9')) return parseNumber();

            throw malformed(
                "Malformed JSON: unexpected character '" + c + "' at position " + pos,
                "Check JSON syntax."
            );
        }

        private Map<String, Object> parseObject() {
            depth++;
            if (depth > MAX_NESTING_DEPTH) {
                throw malformed(
                    "Malformed JSON: nesting depth exceeds maximum of " + MAX_NESTING_DEPTH,
                    "Reduce JSON nesting or increase MAX_NESTING_DEPTH if necessary."
                );
            }

            Map<String, Object> map = new LinkedHashMap<>();
            consume('{');
            skipWhitespace();

            if (peek() == '}') {
                consume('}');
                depth--;
                return map;
            }

            while (true) {
                skipWhitespace();
                String key = parseString();
                skipWhitespace();
                consume(':');
                Object val = parseValue();
                map.put(key, val);

                skipWhitespace();
                char next = peek();
                if (next == '}') {
                    consume('}');
                    depth--;
                    break;
                } else if (next == ',') {
                    consume(',');
                } else {
                    throw malformed(
                        "Malformed JSON: expected ',' or '}' inside object at position " + pos + " but found '" + next + "'",
                        "Ensure JSON object fields are comma-separated."
                    );
                }
            }
            return map;
        }

        private List<Object> parseArray() {
            depth++;
            if (depth > MAX_NESTING_DEPTH) {
                throw malformed(
                    "Malformed JSON: nesting depth exceeds maximum of " + MAX_NESTING_DEPTH,
                    "Reduce JSON nesting or increase MAX_NESTING_DEPTH if necessary."
                );
            }

            List<Object> list = new ArrayList<>();
            consume('[');
            skipWhitespace();

            if (peek() == ']') {
                consume(']');
                depth--;
                return list;
            }

            while (true) {
                Object val = parseValue();
                list.add(val);
                skipWhitespace();
                char next = peek();
                if (next == ']') {
                    consume(']');
                    depth--;
                    break;
                } else if (next == ',') {
                    consume(',');
                } else {
                    throw malformed(
                        "Malformed JSON: expected ',' or ']' inside array at position " + pos + " but found '" + next + "'",
                        "Ensure array elements are comma-separated."
                    );
                }
            }
            return list;
        }

        private String parseString() {
            consume('"');
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw malformed("Malformed JSON: unfinished escape sequence", "Check escaping in string.");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > src.length()) {
                                throw malformed("Malformed JSON: invalid unicode escape", "Check unicode values.");
                            }
                            String hex = src.substring(pos, pos + 4);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                            } catch (NumberFormatException e) {
                                throw malformed(
                                    "Malformed JSON: invalid hex value in unicode escape: \\u" + hex,
                                    "Ensure unicode escapes use valid hexadecimal (0-9, a-f, A-F)."
                                );
                            }
                            pos += 4;
                        }
                        default -> throw malformed(
                            "Malformed JSON: invalid escape sequence '\\" + esc + "' at position " + (pos - 1) + ".",
                            "Use one of the JSON escapes: \\\" \\\\ \\/ \\b \\f \\n \\r \\t \\uXXXX.");
                    }
                } else {
                    if (c < 0x20) {
                        throw malformed(
                            "Malformed JSON: unescaped control character (code " + (int) c + ") inside a string at position " + (pos - 1) + ".",
                            "Escape control characters, for example \\n for a newline.");
                    }
                    sb.append(c);
                }
            }
            throw malformed("Malformed JSON: unclosed string literal", "Ensure all JSON strings are closed with \".");
        }

        private Number parseNumber() {
            int start = pos;
            if (peek() == '-') pos++;
            int intStart = pos;
            while (pos < src.length() && isAsciiDigit(src.charAt(pos))) {
                pos++;
            }
            // RFC 8259: no leading zeros ("0" alone is fine, "01" is not), and at least one digit
            if (pos == intStart) {
                throw malformed("Malformed JSON number at position " + start + ": digits expected.",
                        "Check the numeric syntax of your JSON payload.");
            }
            if (src.charAt(intStart) == '0' && pos - intStart > 1) {
                throw malformed("Malformed JSON number '" + src.substring(start, pos) + "': leading zeros are not allowed.",
                        "Remove leading zeros from numeric values.");
            }
            boolean isDecimal = false;
            if (pos < src.length() && src.charAt(pos) == '.') {
                isDecimal = true;
                pos++;
                int fracStart = pos;
                while (pos < src.length() && isAsciiDigit(src.charAt(pos))) {
                    pos++;
                }
                if (pos == fracStart) {
                    throw malformed("Malformed JSON number '" + src.substring(start, pos) + "': digits expected after '.'.",
                            "Check the numeric syntax of your JSON payload.");
                }
            }
            if (pos < src.length() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                isDecimal = true;
                pos++;
                if (pos < src.length() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < src.length() && isAsciiDigit(src.charAt(pos))) {
                    pos++;
                }
                if (pos == expStart) {
                    throw malformed("Malformed JSON number '" + src.substring(start, pos) + "': exponent digits expected.",
                            "Check the numeric syntax of your JSON payload.");
                }
            }
            String numStr = src.substring(start, pos);
            try {
                if (isDecimal) {
                    return Double.parseDouble(numStr);
                }
                try {
                    return Long.parseLong(numStr);
                } catch (NumberFormatException e) {
                    // Fallback to Double for numbers beyond Long range (precision loss)
                    return Double.parseDouble(numStr);
                }
            } catch (NumberFormatException e) {
                throw malformed("Malformed JSON number '" + numStr + "' at position " + start + ".",
                        "Check the numeric syntax of your JSON payload.");
            }
        }

        private static boolean isAsciiDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private Boolean parseBoolean() {
            if (src.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (src.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            throw malformed("Malformed JSON: invalid boolean literal at position " + pos, "Use 'true' or 'false'.");
        }

        private Object parseNull() {
            if (src.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw malformed("Malformed JSON: invalid null literal at position " + pos, "Use 'null'.");
        }

        private void skipWhitespace() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }

        private char peek() {
            if (pos >= src.length()) return '\0';
            return src.charAt(pos);
        }

        private void consume(char expected) {
            if (pos >= src.length() || src.charAt(pos) != expected) {
                throw malformed(
                    "Malformed JSON: expected '" + expected + "' at position " + pos + " but found '" + (pos < src.length() ? src.charAt(pos) : "EOF") + "'",
                    "Check JSON structure."
                );
            }
            pos++;
        }
    }
}
