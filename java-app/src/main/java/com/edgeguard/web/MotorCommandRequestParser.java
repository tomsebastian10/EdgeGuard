package com.edgeguard.web;

import com.edgeguard.model.MotorCommand.CommandType;

import java.util.HashMap;
import java.util.Map;

/**
 * Strict, zero-dependency JSON parser for {@code POST /api/motor/command} payloads.
 */
final class MotorCommandRequestParser {

    record ParsedMotorCommand(CommandType type, Integer pwm) {
    }

    static final class InvalidCommandRequestException extends Exception {
        InvalidCommandRequestException(String message) {
            super(message);
        }
    }

    private final String src;
    private int pos;

    private MotorCommandRequestParser(String src) {
        this.src = src;
        this.pos = 0;
    }

    static ParsedMotorCommand parse(String json) throws InvalidCommandRequestException {
        if (json == null || json.isBlank()) {
            throw new InvalidCommandRequestException("Request body must not be empty");
        }
        MotorCommandRequestParser parser = new MotorCommandRequestParser(json);
        Map<String, Object> fields = parser.parseObject();
        parser.skipWhitespace();
        if (parser.pos != parser.src.length()) {
            throw new InvalidCommandRequestException("Unexpected trailing characters in JSON payload");
        }

        Object rawType = fields.get("type");
        if (!(rawType instanceof String typeStr) || typeStr.isBlank()) {
            throw new InvalidCommandRequestException("Missing or invalid 'type' field");
        }

        final CommandType type;
        try {
            type = CommandType.valueOf(typeStr);
        } catch (IllegalArgumentException e) {
            throw new InvalidCommandRequestException("Unsupported command type: '" + typeStr + "'");
        }

        boolean hasPwm = fields.containsKey("pwm");
        Object rawPwm = fields.get("pwm");

        if (type == CommandType.SET_PWM) {
            if (!hasPwm || rawPwm == null) {
                throw new InvalidCommandRequestException("SET_PWM requires an integer 'pwm' field (0-255)");
            }
            if (!(rawPwm instanceof Integer pwmValue)) {
                throw new InvalidCommandRequestException("'pwm' must be an integer");
            }
            if (pwmValue < 0 || pwmValue > 255) {
                throw new InvalidCommandRequestException("'pwm' must be between 0 and 255: " + pwmValue);
            }
            return new ParsedMotorCommand(type, pwmValue);
        }

        if (hasPwm && rawPwm != null) {
            throw new InvalidCommandRequestException(type + " must not specify a 'pwm' value");
        }
        return new ParsedMotorCommand(type, null);
    }

    private Map<String, Object> parseObject() throws InvalidCommandRequestException {
        skipWhitespace();
        expect('{');
        Map<String, Object> map = new HashMap<>();
        skipWhitespace();
        if (peek() == '}') {
            pos++;
            return map;
        }
        while (true) {
            skipWhitespace();
            String key = parseString();
            if (!"type".equals(key) && !"pwm".equals(key)) {
                throw new InvalidCommandRequestException("Unsupported JSON field: '" + key + "'");
            }
            if (map.containsKey(key)) {
                throw new InvalidCommandRequestException("Duplicate JSON field: '" + key + "'");
            }
            skipWhitespace();
            expect(':');
            skipWhitespace();
            Object value = parseValue();
            map.put(key, value);
            skipWhitespace();
            char next = peek();
            if (next == ',') {
                pos++;
            } else if (next == '}') {
                pos++;
                break;
            } else {
                throw new InvalidCommandRequestException("Expected ',' or '}' in JSON object");
            }
        }
        return map;
    }

    private Object parseValue() throws InvalidCommandRequestException {
        char c = peek();
        if (c == '"') {
            return parseString();
        }
        if (c == 'n') {
            expectLiteral("null");
            return null;
        }
        if (c == 't') {
            expectLiteral("true");
            return Boolean.TRUE;
        }
        if (c == 'f') {
            expectLiteral("false");
            return Boolean.FALSE;
        }
        if (c == '-' || (c >= '0' && c <= '9')) {
            return parseInteger();
        }
        throw new InvalidCommandRequestException("Unexpected JSON value at position " + pos);
    }

    private Integer parseInteger() throws InvalidCommandRequestException {
        int start = pos;
        if (src.charAt(pos) == '-') {
            pos++;
        }
        int digitsStart = pos;
        while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
            pos++;
        }
        if (pos == digitsStart) {
            throw new InvalidCommandRequestException("Invalid number in JSON payload");
        }
        if (pos < src.length()) {
            char after = src.charAt(pos);
            if (after == '.' || after == 'e' || after == 'E') {
                throw new InvalidCommandRequestException("Expected integer value, got floating-point number");
            }
        }
        String raw = src.substring(start, pos);
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new InvalidCommandRequestException("Integer out of range: " + raw);
        }
    }

    private String parseString() throws InvalidCommandRequestException {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (pos < src.length()) {
            char c = src.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            }
            if (c < 0x20) {
                throw new InvalidCommandRequestException("Unescaped control character in JSON string");
            }
            if (c == '\\') {
                if (pos >= src.length()) {
                    throw new InvalidCommandRequestException("Unterminated escape in JSON string");
                }
                char esc = src.charAt(pos++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 > src.length()) {
                            throw new InvalidCommandRequestException("Invalid unicode escape in JSON string");
                        }
                        String hex = src.substring(pos, pos + 4);
                        pos += 4;
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException e) {
                            throw new InvalidCommandRequestException("Invalid unicode escape: \\u" + hex);
                        }
                    }
                    default -> throw new InvalidCommandRequestException("Invalid escape sequence: \\" + esc);
                }
            } else {
                sb.append(c);
            }
        }
        throw new InvalidCommandRequestException("Unterminated JSON string");
    }

    private void expect(char expected) throws InvalidCommandRequestException {
        if (pos >= src.length() || src.charAt(pos) != expected) {
            throw new InvalidCommandRequestException("Expected '" + expected + "' at position " + pos);
        }
        pos++;
    }

    private void expectLiteral(String literal) throws InvalidCommandRequestException {
        if (!src.startsWith(literal, pos)) {
            throw new InvalidCommandRequestException("Invalid token at position " + pos);
        }
        pos += literal.length();
    }

    private char peek() throws InvalidCommandRequestException {
        if (pos >= src.length()) {
            throw new InvalidCommandRequestException("Unexpected end of JSON payload");
        }
        return src.charAt(pos);
    }

    private void skipWhitespace() {
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                pos++;
            } else {
                break;
            }
        }
    }
}
