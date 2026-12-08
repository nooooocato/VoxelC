package dev.voxelc.texture.rule;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal zero-dependency RFC 8259 JSON parser scoped to {@code voxelc-texture} configuration files.
 */
final class MiniJsonParser {

    private final String input;
    private final int length;
    private int pos;

    private MiniJsonParser(String input) {
        this.input = input;
        this.length = input.length();
    }

    static Object parse(String json) {
        if (json == null) {
            throw new IllegalArgumentException("JSON input must not be null");
        }
        MiniJsonParser parser = new MiniJsonParser(json);
        parser.skipWhitespace();
        Object value = parser.readValue();
        parser.skipWhitespace();
        if (parser.pos != parser.length) {
            throw parser.error("Unexpected trailing content");
        }
        return value;
    }

    private Object readValue() {
        skipWhitespace();
        if (pos >= length) {
            throw error("Unexpected end of JSON input");
        }
        return switch (input.charAt(pos)) {
            case '{' -> readObject();
            case '[' -> readArray();
            case '"' -> readString();
            case 't' -> readLiteral("true", Boolean.TRUE);
            case 'f' -> readLiteral("false", Boolean.FALSE);
            case 'n' -> readLiteral("null", null);
            default -> readNumber();
        };
    }

    private Map<String, Object> readObject() {
        expect('{');
        skipWhitespace();
        Map<String, Object> map = new LinkedHashMap<>();
        if (peek('}')) {
            pos++;
            return map;
        }
        while (true) {
            skipWhitespace();
            String key = readString();
            skipWhitespace();
            expect(':');
            Object value = readValue();
            map.put(key, value);
            skipWhitespace();
            if (peek(',')) {
                pos++;
                continue;
            }
            if (peek('}')) {
                pos++;
                return map;
            }
            throw error("Expected ',' or '}' in JSON object");
        }
    }

    private List<Object> readArray() {
        expect('[');
        skipWhitespace();
        List<Object> list = new ArrayList<>();
        if (peek(']')) {
            pos++;
            return list;
        }
        while (true) {
            list.add(readValue());
            skipWhitespace();
            if (peek(',')) {
                pos++;
                continue;
            }
            if (peek(']')) {
                pos++;
                return list;
            }
            throw error("Expected ',' or ']' in JSON array");
        }
    }

    private String readString() {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (pos < length) {
            char c = input.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\') {
                sb.append(readEscape());
            } else if (c < 0x20) {
                throw error("Unescaped control character in JSON string");
            } else {
                sb.append(c);
            }
        }
        throw error("Unterminated JSON string");
    }

    private char readEscape() {
        if (pos >= length) {
            throw error("Unterminated escape sequence");
        }
        char esc = input.charAt(pos++);
        return switch (esc) {
            case '"', '\\', '/' -> esc;
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> readUnicodeEscape();
            default -> throw error("Invalid escape sequence '\\" + esc + "'");
        };
    }

    private char readUnicodeEscape() {
        if (pos + 4 > length) {
            throw error("Incomplete unicode escape");
        }
        String hex = input.substring(pos, pos + 4);
        pos += 4;
        try {
            return (char) Integer.parseInt(hex, 16);
        } catch (NumberFormatException e) {
            throw error("Invalid unicode escape '\\u" + hex + "'");
        }
    }

    private Object readLiteral(String literal, Object value) {
        if (input.startsWith(literal, pos)) {
            pos += literal.length();
            return value;
        }
        throw error("Expected '" + literal + "'");
    }

    private Number readNumber() {
        int start = pos;
        if (peek('-')) {
            pos++;
        }
        int digitsStart = pos;
        while (pos < length && Character.isDigit(input.charAt(pos))) {
            pos++;
        }
        if (pos == digitsStart) {
            throw error("Invalid JSON number");
        }
        boolean isFloat = false;
        if (peek('.')) {
            isFloat = true;
            pos++;
            int fracStart = pos;
            while (pos < length && Character.isDigit(input.charAt(pos))) {
                pos++;
            }
            if (pos == fracStart) {
                throw error("Invalid fractional JSON number");
            }
        }
        if (pos < length && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
            isFloat = true;
            pos++;
            if (peek('+') || peek('-')) {
                pos++;
            }
            int expStart = pos;
            while (pos < length && Character.isDigit(input.charAt(pos))) {
                pos++;
            }
            if (pos == expStart) {
                throw error("Invalid exponent in JSON number");
            }
        }
        String raw = input.substring(start, pos);
        try {
            if (isFloat) {
                return Double.valueOf(raw);
            }
            return Long.valueOf(raw);
        } catch (NumberFormatException e) {
            throw error("Out-of-range JSON number: " + raw);
        }
    }

    private void skipWhitespace() {
        while (pos < length) {
            char c = input.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                pos++;
            } else {
                break;
            }
        }
    }

    private boolean peek(char expected) {
        return pos < length && input.charAt(pos) == expected;
    }

    private void expect(char expected) {
        if (pos >= length || input.charAt(pos) != expected) {
            throw error("Expected '" + expected + "'");
        }
        pos++;
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException(message + " at index " + pos);
    }
}
