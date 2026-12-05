package com.edgeguard.ingest;

import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class CsvTelemetryParserTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-04T02:00:00Z");
    private CsvTelemetryParser parser;

    @BeforeEach
    void setUp() {
        parser = new CsvTelemetryParser(Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC));
    }

    @Test
    void parsesValidBaselineFrame() throws TelemetryParseException {
        TelemetryPacket packet = parser.parse("13522,0,baseline,0.00461,0.15444");

        assertEquals(13522L, packet.reading().timeMs());
        assertEquals(0.00461, packet.reading().accStd(), 1e-9);
        assertEquals(0.15444, packet.reading().gyroStd(), 1e-9);
        assertEquals(FIXED_INSTANT, packet.reading().receivedAt());

        assertEquals(13522L, packet.event().timeMs());
        assertEquals(VibrationClass.BASELINE, packet.event().vibrationClass());
        assertEquals(FIXED_INSTANT, packet.event().receivedAt());
        assertFalse(packet.event().hasSeverityScore());
        assertNull(packet.event().severityScore());
    }

    @Test
    void parsesValidNormalAndAbnormalFramesWithWhitespaceAndCr() throws TelemetryParseException {
        TelemetryPacket normal = parser.parse("0, 1, NORMAL , 0.0, 0.0\r");
        assertEquals(VibrationClass.NORMAL, normal.event().vibrationClass());
        assertEquals(0L, normal.reading().timeMs());
        assertEquals(0.0, normal.reading().accStd());
        assertEquals(0.0, normal.reading().gyroStd());

        TelemetryPacket abnormal = parser.parse("45000,2,Abnormal,0.412,18.75");
        assertEquals(VibrationClass.ABNORMAL, abnormal.event().vibrationClass());
        assertEquals(45000L, abnormal.reading().timeMs());
        assertEquals(0.412, abnormal.reading().accStd(), 1e-9);
        assertEquals(18.75, abnormal.reading().gyroStd(), 1e-9);
    }

    @Test
    void rejectsNullLine() {
        assertThrows(TelemetryParseException.class, () -> parser.parse(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "1000,0,baseline,0.1",
            "1000,0,baseline,0.1,0.2,extra",
            "1000,0,baseline,0.1,",
            ",0,baseline,0.1,0.2",
            "-1,0,baseline,0.1,0.2",
            "abc,0,baseline,0.1,0.2",
            "1000,3,abnormal,0.1,0.2",
            "1000,-1,baseline,0.1,0.2",
            "1000,x,baseline,0.1,0.2",
            "1000,0,unknown,0.1,0.2",
            "1000,2,normal,0.1,0.2",
            "1000,0,abnormal,0.1,0.2",
            "1000,1,normal,-0.01,0.2",
            "1000,1,normal,0.1,-0.01",
            "1000,1,normal,NaN,0.2",
            "1000,1,normal,Infinity,0.2",
            "1000,1,normal,0.1,-Infinity",
            "1000,1,normal,abc,0.2",
            "1000,1,normal,0.1,xyz"
    })
    void rejectsInvalidCsvFrames(String invalidLine) {
        assertThrows(TelemetryParseException.class, () -> parser.parse(invalidLine));
    }
}

