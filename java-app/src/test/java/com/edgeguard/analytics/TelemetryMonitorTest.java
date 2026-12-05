package com.edgeguard.analytics;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class TelemetryMonitorTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-04T02:00:00Z");

    private static TelemetryPacket packet(long timeMs, VibrationClass vc, double accStd, double gyroStd) {
        Instant received = BASE_TIME.plusMillis(timeMs);
        return new TelemetryPacket(
                new VibrationReading(timeMs, accStd, gyroStd, received),
                new ClassificationEvent(timeMs, vc, received)
        );
    }

    @Test
    void evictsOldestReadingsWhenHistoryCapacityExceeded() {
        TelemetryMonitor monitor = new TelemetryMonitor(new DefaultSeverityCalculator(), 3, 10);

        monitor.process(packet(100, VibrationClass.BASELINE, 0.01, 0.1));
        monitor.process(packet(200, VibrationClass.NORMAL, 0.05, 0.5));
        monitor.process(packet(300, VibrationClass.NORMAL, 0.06, 0.6));
        monitor.process(packet(400, VibrationClass.ABNORMAL, 0.40, 10.0));

        List<VibrationReading> recent = monitor.getRecentReadings();
        assertEquals(3, recent.size());
        assertEquals(200L, recent.get(0).timeMs());
        assertEquals(300L, recent.get(1).timeMs());
        assertEquals(400L, recent.get(2).timeMs());
        assertThrows(UnsupportedOperationException.class, () -> recent.add(recent.get(0)));
    }

    @Test
    void ordersTopSeverityEventsHighestFirstAndReplacesLowerSeverity() {
        TelemetryMonitor monitor = new TelemetryMonitor(new DefaultSeverityCalculator(), 10, 2);

        ClassificationEvent low = monitor.process(packet(10, VibrationClass.BASELINE, 0.01, 0.1));
        ClassificationEvent medium = monitor.process(packet(20, VibrationClass.NORMAL, 0.05, 1.0));
        ClassificationEvent high = monitor.process(packet(30, VibrationClass.ABNORMAL, 0.50, 15.0));

        assertTrue(low.hasSeverityScore());
        assertTrue(high.severityScore() > medium.severityScore());
        assertTrue(medium.severityScore() > low.severityScore());

        assertEquals(high, monitor.peekHighestSeverityEvent().orElseThrow());

        List<ClassificationEvent> top = monitor.getTopSeverityEvents();
        assertEquals(2, top.size());
        assertEquals(high, top.get(0));
        assertEquals(medium, top.get(1));
        assertThrows(UnsupportedOperationException.class, () -> top.add(low));
    }

    @Test
    void tracksClassificationCountsAcrossAllClasses() {
        TelemetryMonitor monitor = new TelemetryMonitor(new DefaultSeverityCalculator());

        Map<VibrationClass, Long> initial = monitor.getClassificationCounts();
        assertEquals(0L, initial.get(VibrationClass.BASELINE));
        assertEquals(0L, initial.get(VibrationClass.NORMAL));
        assertEquals(0L, initial.get(VibrationClass.ABNORMAL));

        monitor.process(packet(1, VibrationClass.BASELINE, 0.01, 0.1));
        monitor.process(packet(2, VibrationClass.NORMAL, 0.05, 0.5));
        monitor.process(packet(3, VibrationClass.NORMAL, 0.06, 0.6));
        monitor.process(packet(4, VibrationClass.ABNORMAL, 0.50, 12.0));

        Map<VibrationClass, Long> counts = monitor.getClassificationCounts();
        assertEquals(1L, counts.get(VibrationClass.BASELINE));
        assertEquals(2L, counts.get(VibrationClass.NORMAL));
        assertEquals(1L, counts.get(VibrationClass.ABNORMAL));
        assertThrows(UnsupportedOperationException.class, () -> counts.put(VibrationClass.NORMAL, 99L));
    }

    @Test
    void validatesConstructorAndProcessArguments() {
        SeverityCalculator calc = new DefaultSeverityCalculator();
        assertThrows(NullPointerException.class, () -> new TelemetryMonitor(null));
        assertThrows(IllegalArgumentException.class, () -> new TelemetryMonitor(calc, 0, 10));
        assertThrows(IllegalArgumentException.class, () -> new TelemetryMonitor(calc, 10, 0));

        TelemetryMonitor monitor = new TelemetryMonitor(calc);
        assertThrows(NullPointerException.class, () -> monitor.process(null));
        assertTrue(monitor.peekHighestSeverityEvent().isEmpty());
    }

    @Test
    void handlesConcurrentProcessingSafely() throws Exception {
        TelemetryMonitor monitor = new TelemetryMonitor(new DefaultSeverityCalculator(), 50, 25);
        int threads = 4;
        int perThread = 100;
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++) {
                final int threadId = t;
                futures.add(pool.submit(() -> {
                    startGate.await();
                    for (int i = 0; i < perThread; i++) {
                        VibrationClass vc = VibrationClass.values()[(threadId + i) % 3];
                        monitor.process(packet((long) threadId * 1000 + i, vc, 0.02 * (i % 5), 0.5 * (i % 7)));
                    }
                    return null;
                }));
            }
            startGate.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        long total = monitor.getClassificationCounts().values().stream().mapToLong(Long::longValue).sum();
        assertEquals((long) threads * perThread, total);
        assertEquals(50, monitor.getRecentReadings().size());
        assertEquals(25, monitor.getTopSeverityEvents().size());

        List<ClassificationEvent> top = monitor.getTopSeverityEvents();
        for (int i = 1; i < top.size(); i++) {
            assertTrue(top.get(i - 1).severityScore() >= top.get(i).severityScore());
        }
    }
}

