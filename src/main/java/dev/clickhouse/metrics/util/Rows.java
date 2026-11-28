package dev.clickhouse.metrics.util;

import java.util.List;

/**
 * Small helpers shared by every service that turns TabSeparated rows into domain values.
 */
public final class Rows {

    private Rows() {
    }

    public static String cell(List<String> row, int index) {
        return row != null && index < row.size() ? row.get(index) : "";
    }

    public static long parseLong(String value) {
        if (value == null || value.isBlank() || "\\N".equals(value)) {
            return 0;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            try {
                return (long) Double.parseDouble(value.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
    }

    public static double parseDouble(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    public static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public static String rootMessage(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        if (message == null || message.isBlank()) {
            message = root.getClass().getSimpleName();
        }
        message = message.replace('\n', ' ').strip();
        return message.length() > 220 ? message.substring(0, 220) + "..." : message;
    }
}
