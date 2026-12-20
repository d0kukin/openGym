package ch.duartesantos.opengym.telemetry;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class TimingTest {
    private static final long MS = 1_000_000L;

    private static Hrm.Packet packet(int bpm, int... ticks) {
        byte[] raw = new byte[2 + ticks.length * 2];
        raw[0] = 0x16;
        raw[1] = (byte) bpm;
        for (int i = 0; i < ticks.length; i++) {
            raw[2 + 2 * i] = (byte) ticks[i];
            raw[3 + 2 * i] = (byte) (ticks[i] >>> 8);
        }
        return Hrm.parse(raw);
    }

    // Synthetic variant of a long step followed by a short one, straddling HRR30.
    private static void untilLatePacket(Signals s) throws IOException {
        s.measurement(0, 0, 1, packet(90, 680));
        s.mark(1, 0, "set", "a", null);
        for (int t = 1; t <= 28; t++) {
            Hrm.Packet p = t % 2 == 0 ? packet(80, 680) : packet(82, 680, 680);
            s.measurement(t + 1, t * 1000 * MS, 1, p);
        }
        s.measurement(30, 29_737 * MS, 1, packet(72, 660, 655));
    }

    private static void followUp(Signals s, int seq) throws IOException {
        s.measurement(seq, 30_227 * MS, 1, packet(68, 674));
        s.finish(31_000 * MS);
    }

    @Test public void oldExportsStillReplayWithTheirOriginalBoundaries() throws IOException {
        Signals s = new Signals(row -> {}, "lab-1");
        untilLatePacket(s);
        s.mark(31, 29_850 * MS, "rest_start", "a", null);
        followUp(s, 32);
        assertEquals(0, s.delayedPairs);
        assertEquals(1, s.gaps);
        assertEquals(2, s.segments);
        assertEquals("unknown_coverage", s.hrr.rests.get(0).targets[0].reason);
    }

    @Test public void markerDuringDelayedPairPreservesCoverage() throws IOException {
        for (String kind : new String[]{"note", "rest_start", "rest_end", "undo_set"}) {
            Signals s = new Signals(row -> {});
            untilLatePacket(s);
            s.mark(31, 29_850 * MS, kind, "other", null);
            followUp(s, 32);
            assertEquals(kind, 1, s.delayedPairs);
            assertEquals(kind, 0, s.gaps);
            assertEquals(kind, 1, s.segments);
            assertEquals(kind, s.rawRr - 1, s.adjacentPairs);
            assertEquals(kind, 20.0, s.hrr.rests.get(0).targets[0].drop, 0);
        }
    }

    @Test public void preserveSetUndoAndRestOrderBetweenMeasurements() throws IOException {
        Signals s = new Signals(row -> {});
        untilLatePacket(s);
        s.mark(31, 29_800 * MS, "set", "b", "L");
        s.mark(32, 29_810 * MS, "undo_set", "b", "L");
        s.mark(33, 29_820 * MS, "set", "b", "R");
        s.mark(34, 29_830 * MS, "rest_start", "b", "R");
        followUp(s, 35);
        assertEquals(1, s.delayedPairs);
        assertEquals(2, s.hrr.rests.size());
        assertEquals("rest_too_short", s.hrr.rests.get(0).targets[0].reason);
        Hrr.Rest second = s.hrr.rests.get(1);
        assertEquals(33, second.seq);
        assertEquals("R", second.side);
        // 82, 80, 72 precede the mark. The 68 following it must not enter the baseline.
        assertEquals(80.0, second.baseline, 0);
    }

    @Test public void realRestEndBetweenNotificationsStillClosesHrr() throws IOException {
        Signals s = new Signals(row -> {});
        untilLatePacket(s);
        s.mark(31, 29_900 * MS, "rest_end", "a", null);
        followUp(s, 32);
        assertEquals(1, s.segments);
        assertEquals("rest_too_short", s.hrr.rests.get(0).targets[0].reason);
    }

    @Test public void unresolvedPairKeepsCutAndQueuedMarkers() throws IOException {
        for (String cause : new String[]{"stop", "pause", "disconnect", "finish", "reconnect", "late"}) {
            Signals s = new Signals(row -> {});
            untilLatePacket(s);
            s.mark(31, 29_800 * MS, "set", "next", null);
            switch (cause) {
                case "finish": break;
                case "reconnect": s.measurement(32, 30_227 * MS, 2, packet(68, 674)); break;
                case "late": s.measurement(32, 30_737 * MS, 1, packet(68, 674)); break;
                default: s.mark(32, 29_900 * MS, cause, null, null);
            }
            s.finish(31_000 * MS);
            assertEquals(cause, 0, s.delayedPairs);
            assertEquals(cause, 1, s.gaps);
            assertEquals("unknown_coverage", s.hrr.rests.get(0).targets[0].reason);
            assertEquals(2, s.hrr.rests.size());
            assertEquals(72.0, s.hrr.rests.get(1).baseline, 0);
        }
    }

    @Test public void fiveBufferedIntervalsCanStartBeforeCapture() throws IOException {
        List<Signals.Interval> rr = new ArrayList<>();
        Signals s = new Signals(rr::add);
        s.measurement(0, 2500 * MS, 1, packet(80, 700, 710, 730, 760, 780));
        s.finish(3000 * MS);
        assertEquals(5, rr.size());
        assertEquals(2500.0 - Hrm.ms(710 + 730 + 760 + 780), rr.get(0).endMs, 0);
        assertTrue(rr.get(0).endMs < 0);
        assertTrue(rr.get(1).endMs > 0);
        assertEquals(2500.0, rr.get(4).endMs, 0);
        assertEquals(4, s.adjacentPairs);
    }
}
