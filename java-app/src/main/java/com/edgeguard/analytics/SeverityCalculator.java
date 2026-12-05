package com.edgeguard.analytics;

import com.edgeguard.model.VibrationClass;

/**
 * Strategy interface for computing a non-negative severity score for a classified vibration window.
 */
public interface SeverityCalculator {

    /**
     * Calculates a finite, non-negative severity score from the TinyML classification
     * and window-level vibration standard deviations.
     *
     * @param vibrationClass predicted vibration class
     * @param accStd         accelerometer magnitude standard deviation (non-negative, finite)
     * @param gyroStd        gyroscope magnitude standard deviation (non-negative, finite)
     * @return finite, non-negative severity score
     */
    double calculateSeverity(VibrationClass vibrationClass, double accStd, double gyroStd);
}

