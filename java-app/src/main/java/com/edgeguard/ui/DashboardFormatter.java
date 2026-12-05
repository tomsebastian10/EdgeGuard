package com.edgeguard.ui;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.rmi.DashboardSnapshot;

import java.awt.Color;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Headless-safe formatting, status styling, and configuration helpers for {@link EdgeGuardDashboard}.
 */
public final class DashboardFormatter {

    public static final int DEFAULT_REFRESH_MS = 1000;
    public static final int MIN_REFRESH_MS = 200;
    public static final String ENV_REFRESH_MS = "EDGEGUARD_REFRESH_MS";

    public static final Color COLOR_BASELINE = new Color(71, 85, 105);
    public static final Color COLOR_NORMAL = new Color(22, 163, 74);
    public static final Color COLOR_ABNORMAL = new Color(220, 38, 38);
    public static final Color COLOR_WAITING = new Color(100, 116, 139);
    public static final Color COLOR_DISCONNECTED = new Color(217, 119, 6);

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private DashboardFormatter() {
    }

    /**
     * Immutable payload fetched by the dashboard background worker.
     */
    public record DashboardData(
            DashboardSnapshot liveSnapshot,
            List<ClassificationEvent> historicalTopEvents,
            Map<VibrationClass, Long> persistedCounts
    ) {
        public DashboardData {
            Objects.requireNonNull(liveSnapshot, "liveSnapshot must not be null");
            Objects.requireNonNull(historicalTopEvents, "historicalTopEvents must not be null");
            Objects.requireNonNull(persistedCounts, "persistedCounts must not be null");
            historicalTopEvents = List.copyOf(historicalTopEvents);
            persistedCounts = Map.copyOf(persistedCounts);
        }
    }

    public static int parseRefreshIntervalMs(String[] args, Map<String, String> env) {
        Objects.requireNonNull(args, "args must not be null");
        Objects.requireNonNull(env, "env must not be null");

        int refreshMs = DEFAULT_REFRESH_MS;
        String envVal = env.get(ENV_REFRESH_MS);
        if (envVal != null && !envVal.isBlank()) {
            refreshMs = parseValidRefreshMs(envVal, ENV_REFRESH_MS);
        }

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null || arg.isBlank()) {
                continue;
            }
            if (arg.startsWith("--refresh-ms=")) {
                refreshMs = parseValidRefreshMs(arg.substring("--refresh-ms=".length()), "--refresh-ms");
            } else if ("--refresh-ms".equals(arg)) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("Missing value for --refresh-ms");
                }
                refreshMs = parseValidRefreshMs(args[++i], "--refresh-ms");
            }
        }
        return refreshMs;
    }

    private static int parseValidRefreshMs(String raw, String source) {
        final int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid refresh interval for " + source + ": '" + raw + "'", e);
        }
        if (value < MIN_REFRESH_MS) {
            throw new IllegalArgumentException(
                    source + " must be at least " + MIN_REFRESH_MS + " ms: " + value);
        }
        return value;
    }

    public static String formatStatusLabel(ClassificationEvent latestEvent) {
        if (latestEvent == null) {
            return "WAITING FOR DATA";
        }
        return latestEvent.vibrationClass().name();
    }

    public static Color statusColor(ClassificationEvent latestEvent) {
        if (latestEvent == null) {
            return COLOR_WAITING;
        }
        return switch (latestEvent.vibrationClass()) {
            case BASELINE -> COLOR_BASELINE;
            case NORMAL -> COLOR_NORMAL;
            case ABNORMAL -> COLOR_ABNORMAL;
        };
    }

    public static String formatSeverityScore(ClassificationEvent event) {
        if (event == null || event.severityScore() == null) {
            return "—";
        }
        return String.format(Locale.ROOT, "%.2f", event.severityScore());
    }

    public static String formatCountsSummary(Map<VibrationClass, Long> counts) {
        Objects.requireNonNull(counts, "counts must not be null");
        long baseline = counts.getOrDefault(VibrationClass.BASELINE, 0L);
        long normal = counts.getOrDefault(VibrationClass.NORMAL, 0L);
        long abnormal = counts.getOrDefault(VibrationClass.ABNORMAL, 0L);
        return String.format(Locale.ROOT,
                "BASELINE: %d   |   NORMAL: %d   |   ABNORMAL: %d",
                baseline, normal, abnormal);
    }

    public static Object[] toReadingRow(VibrationReading reading) {
        Objects.requireNonNull(reading, "reading must not be null");
        return new Object[]{
                reading.timeMs(),
                String.format(Locale.ROOT, "%.4f", reading.accStd()),
                String.format(Locale.ROOT, "%.2f", reading.gyroStd()),
                TIME_FORMATTER.format(reading.receivedAt())
        };
    }

    public static Object[] toEventRow(ClassificationEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        return new Object[]{
                event.timeMs(),
                event.vibrationClass().name(),
                formatSeverityScore(event),
                TIME_FORMATTER.format(event.receivedAt())
        };
    }
}

