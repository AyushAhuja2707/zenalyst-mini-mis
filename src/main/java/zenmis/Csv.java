package zenmis;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small CSV reader and writer (standard "Excel" CSV rules):
 * fields with a comma, quote or line break are wrapped in quotes, and a quote
 * inside is written twice ("").
 */
public final class Csv {
    private Csv() { }

    /** A file read as: header names + one map per row (header -> value). */
    public record Table(List<String> header, List<Map<String, String>> rows) { }

    /** Read all rows as lists of fields. Empty lines are skipped. */
    public static List<List<String>> readRows(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) text = text.substring(1);      // byte-order mark from Excel

        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;      // inside "..."
        boolean atFieldStart = true;   // nothing read yet for the current field
        boolean lineEmpty = true;      // nothing read yet on the current line
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c != '"') {
                    field.append(c);
                } else if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    field.append('"');             // "" inside quotes = one quote character
                    i++;
                } else {
                    inQuotes = false;              // closing quote
                }
            } else if (c == '"' && atFieldStart) {
                inQuotes = true;                   // opening quote
                atFieldStart = false;
                lineEmpty = false;
            } else if (c == ',') {
                row.add(field.toString());         // end of a field
                field.setLength(0);
                atFieldStart = true;
                lineEmpty = false;
            } else if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                if (!lineEmpty) {                  // end of a row
                    row.add(field.toString());
                    rows.add(row);
                }
                row = new ArrayList<>();
                field.setLength(0);
                atFieldStart = true;
                lineEmpty = true;
            } else {
                field.append(c);
                atFieldStart = false;
                lineEmpty = false;
            }
        }
        if (!lineEmpty) {                          // last row without a final line break
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }

    /** Read a file with a header row. Rows where every value is blank are dropped. */
    public static Table read(Path file) throws IOException {
        List<List<String>> all = readRows(file);
        if (all.isEmpty()) return new Table(List.of(), List.of());
        List<String> header = all.get(0);
        List<Map<String, String>> rows = new ArrayList<>();
        for (List<String> values : all.subList(1, all.size())) {
            Map<String, String> row = new LinkedHashMap<>();
            boolean anyValue = false;
            for (int c = 0; c < header.size(); c++) {
                String v = c < values.size() ? values.get(c) : null;     // short row: missing = null
                row.put(header.get(c), v);
                if (v != null && !v.isBlank()) anyValue = true;
            }
            for (int c = header.size(); c < values.size(); c++) {         // extra fields count too
                if (!values.get(c).isBlank()) anyValue = true;
            }
            if (anyValue) rows.add(row);
        }
        return new Table(header, rows);
    }

    /** Write rows; every line ends with \r\n like Excel CSV. */
    public static void write(Path file, List<String> header, List<List<String>> rows) throws IOException {
        try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            writeLine(w, header);
            for (List<String> row : rows) writeLine(w, row);
        }
    }

    private static void writeLine(Writer w, List<String> fields) throws IOException {
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) w.write(',');
            w.write(quote(fields.get(i)));
        }
        w.write("\r\n");
    }

    private static String quote(String s) {
        if (s.contains(",") || s.contains("\"") || s.contains("\r") || s.contains("\n")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }
}
