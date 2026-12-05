package com.edgeguard.web;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.rmi.DashboardSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Zero-dependency JSON serializer for EdgeGuard REST responses.
 */
public final class JsonSerializer {

    private JsonSerializer() {
    }

    public static String healthOk() {
        return "{\"status\":\"ok\"}";
    }

    public static String error(String message) {
        return "{\"error\":" + quote(message != null ? message : "Unknown error") + "}";
    }

    public static String toJson(VibrationReading reading) {
        Objects.requireNonNull(reading, "reading must not be null");
        return new StringBuilder(128)
                .append('{')
                .append("\"timeMs\":").append(reading.timeMs())
                .append(",\"accStd\":").append(reading.accStd())
                .append(",\"gyroStd\":").append(reading.gyroStd())
                .append(",\"receivedAt\":").append(quote(reading.receivedAt().toString()))
                .append('}')
                .toString();
    }

    public static String toJson(ClassificationEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        StringBuilder sb = new StringBuilder(192);
        sb.append('{')
                .append("\"timeMs\":").append(event.timeMs())
                .append(",\"vibrationClass\":").append(quote(event.vibrationClass().name()))
                .append(",\"classId\":").append(event.vibrationClass().id())
                .append(",\"label\":").append(quote(event.vibrationClass().label()))
                .append(",\"severityScore\":").append(event.severityScore() != null ? event.severityScore() : "null")
                .append(",\"receivedAt\":").append(quote(event.receivedAt().toString()))
                .append('}');
        return sb.toString();
    }

    public static String toJson(Map<VibrationClass, Long> counts) {
        Objects.requireNonNull(counts, "counts must not be null");
        StringBuilder sb = new StringBuilder(96);
        sb.append('{');
        VibrationClass[] values = VibrationClass.values();
        for (int i = 0; i < values.length; i++) {
            VibrationClass vc = values[i];
            if (i > 0) {
                sb.append(',');
            }
            sb.append(quote(vc.name())).append(':').append(counts.getOrDefault(vc, 0L));
        }
        sb.append('}');
        return sb.toString();
    }

    public static String toJson(MotorProtectionStatus status) {
        Objects.requireNonNull(status, "status must not be null");
        return new StringBuilder(128)
                .append('{')
                .append("\"motorStatus\":").append(quote(status.motorStatus().name()))
                .append(",\"protectionState\":").append(quote(status.protectionState().name()))
                .append(",\"pwm\":").append(status.pwm())
                .append(",\"latched\":").append(status.latched())
                .append('}')
                .toString();
    }

    public static String toJson(CommandAck ack) {
        Objects.requireNonNull(ack, "ack must not be null");
        StringBuilder sb = new StringBuilder(256);
        sb.append('{')
                .append("\"seq\":").append(ack.seq())
                .append(",\"accepted\":").append(ack.accepted())
                .append(",\"reason\":").append(ack.reason() != null ? quote(ack.reason()) : "null")
                .append(",\"requestedPwm\":").append(ack.requestedPwm())
                .append(",\"motorStatus\":")
                .append(ack.motorStatus() != null ? toJson(ack.motorStatus()) : "null")
                .append('}');
        return sb.toString();
    }

    public static String toJson(DashboardSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        sb.append("\"latestEvent\":")
                .append(snapshot.latestEvent() != null ? toJson(snapshot.latestEvent()) : "null");
        sb.append(",\"latestMotorStatus\":")
                .append(snapshot.latestMotorStatus() != null ? toJson(snapshot.latestMotorStatus()) : "null");
        sb.append(",\"latestMotorStatusUpdatedAt\":")
                .append(snapshot.latestMotorStatusUpdatedAt() != null
                        ? quote(snapshot.latestMotorStatusUpdatedAt().toString())
                        : "null");
        sb.append(",\"recentReadings\":");
        appendReadingList(sb, snapshot.recentReadings());
        sb.append(",\"topSeverityEvents\":");
        appendEventList(sb, snapshot.topSeverityEvents());
        sb.append(",\"classificationCounts\":").append(toJson(snapshot.classificationCounts()));
        sb.append('}');
        return sb.toString();
    }

    public static String toReadingsJson(List<VibrationReading> readings) {
        Objects.requireNonNull(readings, "readings must not be null");
        StringBuilder sb = new StringBuilder(Math.max(32, readings.size() * 96));
        appendReadingList(sb, readings);
        return sb.toString();
    }

    public static String toEventsJson(List<ClassificationEvent> events) {
        Objects.requireNonNull(events, "events must not be null");
        StringBuilder sb = new StringBuilder(Math.max(32, events.size() * 128));
        appendEventList(sb, events);
        return sb.toString();
    }

    private static void appendReadingList(StringBuilder sb, List<VibrationReading> readings) {
        sb.append('[');
        for (int i = 0; i < readings.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(toJson(readings.get(i)));
        }
        sb.append(']');
    }

    private static void appendEventList(StringBuilder sb, List<ClassificationEvent> events) {
        sb.append('[');
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(toJson(events.get(i)));
        }
        sb.append(']');
    }

    static String quote(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}

