package com.edgeguard.analytics;

import com.edgeguard.model.VibrationClass;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DefaultSeverityCalculatorTest {

    private final DefaultSeverityCalculator calculator = new DefaultSeverityCalculator();

    @Test
    void ordersClassesAbnormalGreaterThanNormalGreaterThanBaseline() {
        double baseline = calculator.calculateSeverity(VibrationClass.BASELINE, 0.05, 0.5);
        double normal = calculator.calculateSeverity(VibrationClass.NORMAL, 0.05, 0.5);
        double abnormal = calculator.calculateSeverity(VibrationClass.ABNORMAL, 0.05, 0.5);

        assertTrue(baseline >= 0.0);
        assertTrue(normal > baseline);
        assertTrue(abnormal > normal);
    }

    @Test
    void increasesSeverityWithHigherVibrationFeatures() {
        double low = calculator.calculateSeverity(VibrationClass.NORMAL, 0.01, 0.2);
        double high = calculator.calculateSeverity(VibrationClass.NORMAL, 0.50, 12.0);

        assertTrue(high > low);
    }

    @Test
    void computesExpectedTransparentFormula() {
        DefaultSeverityCalculator custom = new DefaultSeverityCalculator(10.0, 2.0);
        double score = custom.calculateSeverity(VibrationClass.ABNORMAL, 0.5, 3.0);

        // 50.0 + (10.0 * 0.5) + (2.0 * 3.0) = 61.0
        assertEquals(61.0, score, 1e-9);
    }

    @Test
    void rejectsInvalidInputs() {
        assertThrows(NullPointerException.class,
                () -> calculator.calculateSeverity(null, 0.1, 0.1));
        assertThrows(IllegalArgumentException.class,
                () -> calculator.calculateSeverity(VibrationClass.NORMAL, -0.01, 0.1));
        assertThrows(IllegalArgumentException.class,
                () -> calculator.calculateSeverity(VibrationClass.NORMAL, 0.1, -0.01));
        assertThrows(IllegalArgumentException.class,
                () -> calculator.calculateSeverity(VibrationClass.NORMAL, Double.NaN, 0.1));
        assertThrows(IllegalArgumentException.class,
                () -> calculator.calculateSeverity(VibrationClass.NORMAL, 0.1, Double.POSITIVE_INFINITY));

        assertThrows(IllegalArgumentException.class, () -> new DefaultSeverityCalculator(-1.0, 1.0));
        assertThrows(IllegalArgumentException.class, () -> new DefaultSeverityCalculator(1.0, Double.NaN));
    }
}

