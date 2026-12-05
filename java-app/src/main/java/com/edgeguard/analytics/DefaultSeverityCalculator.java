package com.edgeguard.analytics;

import com.edgeguard.model.VibrationClass;

import java.util.Objects;

/**
 * Default transparent severity scoring strategy.
 *
 * <p>Formula:
 * <pre>
 *   severity = baseScore(vibrationClass) + (accWeight * accStd) + (gyroWeight * gyroStd)
 * </pre>
 * where base scores are {@code BASELINE = 0.0}, {@code NORMAL = 10.0}, and {@code ABNORMAL = 50.0}.
 */
public final class DefaultSeverityCalculator implements SeverityCalculator {

    public static final double DEFAULT_ACC_WEIGHT = 20.0;
    public static final double DEFAULT_GYRO_WEIGHT = 1.0;

    private static final double BASELINE_BASE_SCORE = 0.0;
    private static final double NORMAL_BASE_SCORE = 10.0;
    private static final double ABNORMAL_BASE_SCORE = 50.0;

    private final double accWeight;
    private final double gyroWeight;

    public DefaultSeverityCalculator() {
        this(DEFAULT_ACC_WEIGHT, DEFAULT_GYRO_WEIGHT);
    }

    public DefaultSeverityCalculator(double accWeight, double gyroWeight) {
        if (!Double.isFinite(accWeight) || accWeight < 0.0) {
            throw new IllegalArgumentException("accWeight must be finite and non-negative: " + accWeight);
        }
        if (!Double.isFinite(gyroWeight) || gyroWeight < 0.0) {
            throw new IllegalArgumentException("gyroWeight must be finite and non-negative: " + gyroWeight);
        }
        this.accWeight = accWeight;
        this.gyroWeight = gyroWeight;
    }

    @Override
    public double calculateSeverity(VibrationClass vibrationClass, double accStd, double gyroStd) {
        Objects.requireNonNull(vibrationClass, "vibrationClass must not be null");
        if (!Double.isFinite(accStd) || accStd < 0.0) {
            throw new IllegalArgumentException("accStd must be finite and non-negative: " + accStd);
        }
        if (!Double.isFinite(gyroStd) || gyroStd < 0.0) {
            throw new IllegalArgumentException("gyroStd must be finite and non-negative: " + gyroStd);
        }

        double baseScore = switch (vibrationClass) {
            case BASELINE -> BASELINE_BASE_SCORE;
            case NORMAL -> NORMAL_BASE_SCORE;
            case ABNORMAL -> ABNORMAL_BASE_SCORE;
        };

        return baseScore + (accWeight * accStd) + (gyroWeight * gyroStd);
    }
}

