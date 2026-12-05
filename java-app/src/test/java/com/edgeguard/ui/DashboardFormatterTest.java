package com.edgeguard.ui;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.rmi.DashboardSnapshot;
import com.edgeguard.ui.DashboardFormatter.DashboardData;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DashboardFormatterTest {

    private static final Instant NOW = Instant.parse("2026-12-04T15:00:00Z");

    @Test
    void formatsStatusLabelColorAndSeverityScore() {
        assertEquals("WAITING FOR DATA", DashboardFormatter.formatStatusLabel(null));
        assertEquals(DashboardFormatter.COLOR_WAITING, DashboardFormatter.statusColor(null));
        assertEquals("—", DashboardFormatter.formatSeverityScore(null));

        ClassificationEvent baseline = new ClassificationEvent(100L, VibrationClass.BASELINE, NOW, 0.25);
        ClassificationEvent normal = new ClassificationEvent(200L, VibrationClass.NORMAL, NOW, 12.50);
        ClassificationEvent abnormal = new ClassificationEvent(300L, VibrationClass.ABNORMAL, NOW, 74.125);
        ClassificationEvent unscored = new ClassificationEvent(400L, VibrationClass.NORMAL, NOW);

        assertEquals("BASELINE", DashboardFormatter.formatStatusLabel(baseline));
        assertEquals(DashboardFormatter.COLOR_BASELINE, DashboardFormatter.statusColor(baseline));

        assertEquals("NORMAL", DashboardFormatter.formatStatusLabel(normal));
        assertEquals(DashboardFormatter.COLOR_NORMAL, DashboardFormatter.statusColor(normal));

        assertEquals("ABNORMAL", DashboardFormatter.formatStatusLabel(abnormal));
        assertEquals(DashboardFormatter.COLOR_ABNORMAL, DashboardFormatter.statusColor(abnormal));
        assertNotEquals(DashboardFormatter.statusColor(normal), DashboardFormatter.statusColor(abnormal));

        assertEquals("74.13", DashboardFormatter.formatSeverityScore(abnormal));
        assertEquals("—", DashboardFormatter.formatSeverityScore(unscored));
    }

    @Test
    void formatsCountsAndTableRows() {
        String counts = DashboardFormatter.formatCountsSummary(Map.of(
                VibrationClass.BASELINE, 2L,
                VibrationClass.ABNORMAL, 5L
        ));
        assertEquals("BASELINE: 2   |   NORMAL: 0   |   ABNORMAL: 5", counts);

        Object[] readingRow = DashboardFormatter.toReadingRow(new VibrationReading(1234L, 0.14567, 10.5, NOW));
        assertEquals(4, readingRow.length);
        assertEquals(1234L, readingRow[0]);
        assertEquals("0.1457", readingRow[1]);
        assertEquals("10.50", readingRow[2]);
        assertNotNull(readingRow[3]);

        Object[] eventRow = DashboardFormatter.toEventRow(
                new ClassificationEvent(1234L, VibrationClass.ABNORMAL, NOW, 63.3));
        assertEquals(4, eventRow.length);
        assertEquals(1234L, eventRow[0]);
        assertEquals("ABNORMAL", eventRow[1]);
        assertEquals("63.30", eventRow[2]);
        assertNotNull(eventRow[3]);
    }

    @Test
    void parsesRefreshIntervalWithDefaultsEnvAndCliPrecedence() {
        assertEquals(DashboardFormatter.DEFAULT_REFRESH_MS,
                DashboardFormatter.parseRefreshIntervalMs(new String[0], Map.of()));

        assertEquals(2500, DashboardFormatter.parseRefreshIntervalMs(
                new String[0],
                Map.of(DashboardFormatter.ENV_REFRESH_MS, "2500")));

        assertEquals(500, DashboardFormatter.parseRefreshIntervalMs(
                new String[]{"--rmi-port=1099", "--refresh-ms=500"},
                Map.of(DashboardFormatter.ENV_REFRESH_MS, "2500")));

        assertEquals(1500, DashboardFormatter.parseRefreshIntervalMs(
                new String[]{"--refresh-ms", "1500"},
                Map.of()));
    }

    @Test
    void rejectsInvalidRefreshIntervals() {
        assertThrows(IllegalArgumentException.class,
                () -> DashboardFormatter.parseRefreshIntervalMs(new String[]{"--refresh-ms=100"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> DashboardFormatter.parseRefreshIntervalMs(new String[]{"--refresh-ms=abc"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> DashboardFormatter.parseRefreshIntervalMs(new String[]{"--refresh-ms"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> DashboardFormatter.parseRefreshIntervalMs(
                        new String[0], Map.of(DashboardFormatter.ENV_REFRESH_MS, "50")));
    }

    @Test
    void dashboardDataValidatesAndCopiesCollections() {
        DashboardSnapshot snapshot = new DashboardSnapshot(List.of(), List.of(), Map.of(), null);
        ClassificationEvent event = new ClassificationEvent(100L, VibrationClass.NORMAL, NOW, 12.0);
        DashboardData data = new DashboardData(
                snapshot,
                List.of(event),
                Map.of(VibrationClass.NORMAL, 1L));

        assertEquals(1, data.historicalTopEvents().size());
        assertEquals(1L, data.persistedCounts().get(VibrationClass.NORMAL));
        assertThrows(UnsupportedOperationException.class, () -> data.historicalTopEvents().add(event));
    }
}

