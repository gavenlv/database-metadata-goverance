package dev.clickhouse.metrics.clickhouse;

import java.util.ArrayList;
import java.util.List;

/**
 * Parses the TabSeparated format used by ClickHouse HTTP responses, including its escape rules.
 */
public final class TabSeparatedParser {

    private TabSeparatedParser() {
    }

    public static List<List<String>> parse(String body) {
        List<List<String>> rows = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return rows;
        }
        int start = 0;
        for (int i = 0; i < body.length(); i++) {
            if (body.charAt(i) == '\n') {
                if (i > start) {
                    rows.add(parseRow(body.substring(start, i)));
                }
                start = i + 1;
            }
        }
        if (start < body.length()) {
            rows.add(parseRow(body.substring(start)));
        }
        return rows;
    }

    private static List<String> parseRow(String line) {
        String[] parts = line.split("\t", -1);
        List<String> values = new ArrayList<>(parts.length);
        for (String part : parts) {
            values.add(unescape(part));
        }
        return values;
    }

    private static String unescape(String value) {
        if (value.indexOf('\\') < 0) {
            return value;
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) {
                out.append(c);
                continue;
            }
            char next = value.charAt(++i);
            switch (next) {
                case 't' -> out.append('\t');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case '0' -> out.append('\0');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case '\\' -> out.append('\\');
                case '\'' -> out.append('\'');
                default -> out.append('\\').append(next);
            }
        }
        return out.toString();
    }
}
