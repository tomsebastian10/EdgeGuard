package com.edgeguard.ingest;

import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.MotorProtectionStatus.MotorStatus;
import com.edgeguard.model.MotorProtectionStatus.ProtectionState;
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
        assertNull(packet.motorStatus());
    }

    @Test
    void parsesValidExtendedNineColumnFramesAndPwmBoundaries() throws TelemetryParseException {
        TelemetryPacket running = parser.parse("1000,1,normal,0.05,1.2,RUNNING,NORMAL,150,0");
        MotorProtectionStatus s1 = running.motorStatus();
        assertNotNull(s1);
        assertEquals(MotorStatus.RUNNING, s1.motorStatus());
        assertEquals(ProtectionState.NORMAL, s1.protectionState());
        assertEquals(150, s1.pwm());
        assertFalse(s1.latched());

        TelemetryPacket warning = parser.parse("2000,2,abnormal,0.14,10.5,running,warning,95,false");
        assertEquals(MotorStatus.RUNNING, warning.motorStatus().motorStatus());
        assertEquals(ProtectionState.WARNING, warning.motorStatus().protectionState());
        assertEquals(95, warning.motorStatus().pwm());
        assertFalse(warning.motorStatus().latched());

        TelemetryPacket abnormal = parser.parse("3000,2,abnormal,0.20,12.0,OFF,ABNORMAL,0,1");
        assertEquals(MotorStatus.OFF, abnormal.motorStatus().motorStatus());
        assertEquals(ProtectionState.ABNORMAL, abnormal.motorStatus().protectionState());
        assertEquals(0, abnormal.motorStatus().pwm());
        assertTrue(abnormal.motorStatus().latched());

        TelemetryPacket faultMaxPwm = parser.parse("4000,0,baseline,0.01,0.1,OFF,SENSOR_FAULT,255,true");
        assertEquals(ProtectionState.SENSOR_FAULT, faultMaxPwm.motorStatus().protectionState());
        assertEquals(255, faultMaxPwm.motorStatus().pwm());
        assertTrue(faultMaxPwm.motorStatus().latched());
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
            "1000,1,normal,0.1,xyz",
            "1000,1,normal,0.1,0.2,RUNNING",
            "1000,1,normal,0.1,0.2,RUNNING,NORMAL,150",
            "1000,1,normal,0.1,0.2,RUNNING,NORMAL,150,0,extra",
            "1000,1,normal,0.1,0.2,INVALID,NORMAL,150,0",
            "1000,1,normal,0.1,0.2,RUNNING,UNKNOWN,150,0",
            "1000,1,normal,0.1,0.2,RUNNING,NORMAL,-1,0",
            "1000,1,normal,0.1,0.2,RUNNING,NORMAL,256,0",
            "1000,1,normal,0.1,0.2,RUNNING,NORMAL,abc,0",
            "1000,1,normal,0.1,0.2,RUNNING,NORMAL,150,2",
            "1000,1,normal,0.1,0.2,RUNNING,NORMAL,150,yes"
    })
    void rejectsInvalidCsvFrames(String invalidLine) {
        assertThrows(TelemetryParseException.class, () -> parser.parse(invalidLine));
    }

    @Test
    void parsesValidStatusFrames() throws TelemetryParseException {
        assertTrue(parser.isStatusFrame("STATUS,15420,OFF,SENSOR_FAULT,0,1"));
        assertFalse(parser.isStatusFrame("1000,1,normal,0.05,1.2"));

        MotorProtectionStatus fault = parser.parseStatusFrame("STATUS,15420,OFF,SENSOR_FAULT,0,1");
        assertEquals(MotorStatus.OFF, fault.motorStatus());
        assertEquals(ProtectionState.SENSOR_FAULT, fault.protectionState());
        assertEquals(0, fault.pwm());
        assertTrue(fault.latched());

        MotorProtectionStatus warning = parser.parseStatusFrame("STATUS, 500, running , warning , 95 , false\r");
        assertEquals(MotorStatus.RUNNING, warning.motorStatus());
        assertEquals(ProtectionState.WARNING, warning.protectionState());
        assertEquals(95, warning.pwm());
        assertFalse(warning.latched());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "BAD,100,OFF,NORMAL,0,0",
            "STATUS,100,OFF,NORMAL,0",
            "STATUS,100,OFF,NORMAL,0,0,extra",
            "STATUS,,OFF,NORMAL,0,0",
            "STATUS,-1,OFF,NORMAL,0,0",
            "STATUS,abc,OFF,NORMAL,0,0",
            "STATUS,100,BROKEN,NORMAL,0,0",
            "STATUS,100,OFF,UNKNOWN,0,0",
            "STATUS,100,OFF,NORMAL,-1,0",
            "STATUS,100,OFF,NORMAL,256,0",
            "STATUS,100,OFF,NORMAL,abc,0",
            "STATUS,100,OFF,NORMAL,0,maybe"
    })
    void rejectsInvalidStatusFrames(String invalidStatus) {
        assertThrows(TelemetryParseException.class, () -> parser.parseStatusFrame(invalidStatus));
    }

    @Test
    void parsesValidAckFrames() throws TelemetryParseException {
        assertTrue(parser.isAckFrame("ACK,1,ACCEPTED,ok,RUNNING,NORMAL,150,150,0"));
        assertFalse(parser.isAckFrame("STATUS,100,OFF,NORMAL,0,0"));

        CommandAck accepted = parser.parseAckFrame("ACK,1,ACCEPTED,ok,RUNNING,NORMAL,150,180,0");
        assertEquals(1L, accepted.seq());
        assertTrue(accepted.accepted());
        assertEquals("ok", accepted.reason());
        assertEquals(MotorStatus.RUNNING, accepted.motorStatus().motorStatus());
        assertEquals(ProtectionState.NORMAL, accepted.motorStatus().protectionState());
        assertEquals(150, accepted.motorStatus().pwm());
        assertEquals(180, accepted.requestedPwm());
        assertFalse(accepted.motorStatus().latched());

        CommandAck rejected = parser.parseAckFrame("ACK,42,REJECTED,protection_latched,OFF,ABNORMAL,0,255,true\r");
        assertEquals(42L, rejected.seq());
        assertFalse(rejected.accepted());
        assertEquals("protection_latched", rejected.reason());
        assertEquals(0, rejected.motorStatus().pwm());
        assertEquals(255, rejected.requestedPwm());
        assertTrue(rejected.motorStatus().latched());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "BAD,1,ACCEPTED,ok,RUNNING,NORMAL,150,150,0",
            "ACK,1,ACCEPTED,ok,RUNNING,NORMAL,150,150",
            "ACK,1,ACCEPTED,ok,RUNNING,NORMAL,150,150,0,extra",
            "ACK,0,ACCEPTED,ok,RUNNING,NORMAL,150,150,0",
            "ACK,-1,ACCEPTED,ok,RUNNING,NORMAL,150,150,0",
            "ACK,abc,ACCEPTED,ok,RUNNING,NORMAL,150,150,0",
            "ACK,1,UNKNOWN,ok,RUNNING,NORMAL,150,150,0",
            "ACK,1,ACCEPTED, ,RUNNING,NORMAL,150,150,0",
            "ACK,1,ACCEPTED,ok,BROKEN,NORMAL,150,150,0",
            "ACK,1,ACCEPTED,ok,RUNNING,UNKNOWN,150,150,0",
            "ACK,1,ACCEPTED,ok,RUNNING,NORMAL,-1,150,0",
            "ACK,1,ACCEPTED,ok,RUNNING,NORMAL,256,150,0",
            "ACK,1,ACCEPTED,ok,RUNNING,NORMAL,150,-1,0",
            "ACK,1,ACCEPTED,ok,RUNNING,NORMAL,150,256,0",
            "ACK,1,ACCEPTED,ok,RUNNING,NORMAL,150,150,maybe"
    })
    void rejectsInvalidAckFrames(String invalidAck) {
        assertThrows(TelemetryParseException.class, () -> parser.parseAckFrame(invalidAck));
    }
}

