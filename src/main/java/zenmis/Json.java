package zenmis;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A tiny JSON writer and reader, enough for mis_summary.json and the dashboard.
 *
 * Writing: Map -> object, List -> array, String, Integer/Long, Boolean, null,
 * and {@link Money} for rupee amounts (written like 49632299.0 or 40326028.86).
 *
 * Reading: objects become LinkedHashMap, arrays ArrayList, numbers BigDecimal.
 */
public final class Json {
    private Json() { }

    /** A rupee amount kept in paise; written as rupees with up to 2 decimals. */
    public record Money(long paise) {
        @Override
        public String toString() {
            String sign = paise < 0 ? "-" : "";
            long p = Math.abs(paise);
            long rupees = p / 100;
            long cents = p % 100;
            if (cents == 0) return sign + rupees + ".0";          // 590.0
            if (cents % 10 == 0) return sign + rupees + "." + (cents / 10);   // 12.5
            return sign + rupees + "." + (cents < 10 ? "0" : "") + cents;     // 12.05, 12.34
        }
    }

    // ------------------------------------------------------------------ writing

    /** One line: {"a": 1, "b": [1, 2]} */
    public static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        writeValue(sb, value, -1, 0);
        return sb.toString();
    }

    /** Pretty, with the given indent (2 gives the layout of mis_summary.json). */
    public static String writePretty(Object value, int indent) {
        StringBuilder sb = new StringBuilder();
        writeValue(sb, value, indent, 0);
        return sb.toString();
    }

    private static void newline(StringBuilder sb, int indent, int depth) {
        sb.append('\n');
        sb.append(" ".repeat(indent * depth));
    }

    private static void writeValue(StringBuilder sb, Object v, int indent, int depth) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String s) {
            writeString(sb, s);
        } else if (v instanceof Boolean || v instanceof Integer || v instanceof Long || v instanceof Money) {
            sb.append(v);
        } else if (v instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(indent >= 0 ? "," : ", ");
                first = false;
                if (indent >= 0) newline(sb, indent, depth + 1);
                writeString(sb, String.valueOf(e.getKey()));
                sb.append(": ");
                writeValue(sb, e.getValue(), indent, depth + 1);
            }
            if (indent >= 0) newline(sb, indent, depth);
            sb.append('}');
        } else if (v instanceof List<?> list) {
            if (list.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) sb.append(indent >= 0 ? "," : ", ");
                first = false;
                if (indent >= 0) newline(sb, indent, depth + 1);
                writeValue(sb, item, indent, depth + 1);
            }
            if (indent >= 0) newline(sb, indent, depth);
            sb.append(']');
        } else {
            throw new IllegalArgumentException("Cannot write " + v.getClass() + " as JSON");
        }
    }

    /** Quote a string; anything outside plain ASCII is written as backslash-u escapes. */
    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20 || c > 0x7e) {
                        sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ------------------------------------------------------------------ reading

    /** Parse JSON text. */
    public static Object read(String text) {
        Reader r = new Reader(text);
        r.skipSpaces();
        Object value = r.value();
        r.skipSpaces();
        if (r.pos != text.length()) throw r.error("extra text after JSON");
        return value;
    }

    private static final class Reader {
        final String s;
        int pos;

        Reader(String s) {
            this.s = s.startsWith("﻿") ? s.substring(1) : s;
        }

        IllegalArgumentException error(String what) {
            return new IllegalArgumentException("Bad JSON at position " + pos + ": " + what);
        }

        void skipSpaces() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        void expect(char c) {
            skipSpaces();
            if (pos >= s.length() || s.charAt(pos) != c) throw error("expected '" + c + "'");
            pos++;
        }

        Object value() {
            skipSpaces();
            if (pos >= s.length()) throw error("unexpected end");
            char c = s.charAt(pos);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (s.startsWith("null", pos)) { pos += 4; return null; }
            return number();
        }

        Map<String, Object> object() {
            Map<String, Object> map = new LinkedHashMap<>();
            expect('{');
            skipSpaces();
            if (s.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                skipSpaces();
                String key = string();
                expect(':');
                map.put(key, value());
                skipSpaces();
                if (s.charAt(pos) == ',') { pos++; continue; }
                expect('}');
                return map;
            }
        }

        List<Object> array() {
            List<Object> list = new ArrayList<>();
            expect('[');
            skipSpaces();
            if (s.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                list.add(value());
                skipSpaces();
                if (s.charAt(pos) == ',') { pos++; continue; }
                expect(']');
                return list;
            }
        }

        String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                char e = s.charAt(pos++);
                switch (e) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> { sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16)); pos += 4; }
                    default -> sb.append(e);     // \" \\ \/
                }
            }
            throw error("unterminated string");
        }

        BigDecimal number() {
            int start = pos;
            while (pos < s.length() && "+-0123456789.eE".indexOf(s.charAt(pos)) >= 0) pos++;
            if (start == pos) throw error("unexpected character");
            return new BigDecimal(s.substring(start, pos));
        }
    }
}
