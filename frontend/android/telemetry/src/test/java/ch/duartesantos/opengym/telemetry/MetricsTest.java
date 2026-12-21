package ch.duartesantos.opengym.telemetry;

import org.junit.Test;
import static org.junit.Assert.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public class MetricsTest {
    private static final long SECOND = 1_000_000_000L;
    private static final Hrm.Packet PAIR = Hrm.parse(new byte[] {0x16, 120, 0, 2, 0, 2});

    private static Hrm.Packet bpm(int value) {
        return Hrm.parse(new byte[] {0, (byte) value});
    }

    private static Signals recordingMarkedAt(int tick) throws IOException {
        Signals s = new Signals(row -> {});
        long seq = 0;
        // Same pulse trace and end of rest. Only the check mark moves.
        for (int second = 0; second <= 100; second++) {
            int pulse = 110;
            if (second >= 15 && second < 45) pulse = 120;
            if (second >= 60) pulse = 100;
            s.measurement(seq++, second * SECOND, 1, bpm(pulse));
            if (second == tick) s.mark(seq++, second * SECOND, "set", "a", null);
        }
        s.mark(seq, 100 * SECOND, "rest_end", "a", null);
        s.finish(100 * SECOND);
        return s;
    }

    @Test public void laterCheckMarkMovesBaselineAndTargetsWithoutChangingRecordedPulse() throws IOException {
        Signals early = recordingMarkedAt(10), late = recordingMarkedAt(25);
        assertEquals(101, early.packets);
        assertEquals(early.packets, late.packets);
        assertEquals(early.averageBpm(), late.averageBpm());
        assertEquals(early.maxBpm, late.maxBpm);
        Hrr.Rest first = early.hrr.rests.get(0), second = late.hrr.rests.get(0);
        assertEquals(110, first.baseline, 0);
        assertEquals(120, second.baseline, 0);
        assertEquals(-10, first.targets[0].drop, 0);
        assertEquals(10, second.targets[0].drop, 0);
        assertEquals(10, first.targets[1].drop, 0);
        assertEquals(20, second.targets[1].drop, 0);
    }

    @Test public void restMustReachEachTargetEvenIfTheWindowHasStarted() throws IOException {
        for (int length : new int[] {29, 30, 45, 60, 120}) {
            Signals s = new Signals(row -> fail("BPM alone cannot supply RR"));
            long seq = 0;
            for (int i = -2; i <= length; i++) {
                long ns = (i + 2) * SECOND;
                int value = i <= 0 ? 150 - i * 2 : i <= 31 ? 130 : i <= 61 ? 165 : 124;
                s.measurement(seq++, ns, 1, bpm(value));
                if (i == 0) s.mark(seq++, ns, "set", "setA", "L");
                if (i == 1) s.mark(seq++, ns, "rest_start", "setA", "L");
            }
            s.mark(seq++, (length + 2) * SECOND, "rest_end", "setA", "L");
            s.measurement(seq, (length + 3) * SECOND, 1, bpm(10));
            s.finish((length + 3) * SECOND);
            Hrr.Rest rest = s.hrr.rests.get(0);
            assertEquals(152, rest.baseline, 0);
            assertEquals("L", rest.side);
            double[] expected = {22, -13, 28};
            for (int i = 0; i < rest.targets.length; i++) {
                Hrr.Target target = rest.targets[i];
                if (target.seconds <= length) {
                    assertEquals(expected[i], target.drop, 0);
                    assertNull(target.reason);
                } else {
                    assertNull(target.drop);
                    assertEquals("rest_too_short", target.reason);
                }
            }
        }
    }

    @Test public void ticksWithoutTimersBoundEachOtherAndTheLastOneEndsWithTheWorkout() throws IOException {
        Signals s = new Signals(row -> {});
        long seq = 0;
        // No rest timer between two exercises in a superset, or after its final tick.
        for (int second = 0; second <= 65; second++) {
            long ns = second * SECOND;
            s.measurement(seq++, ns, 1, bpm(second <= 20 ? 120 : 100));
            if (second == 0) s.mark(seq++, ns, "set", "first", null);
            if (second == 20) s.mark(seq++, ns, "set", "last", null);
        }
        s.mark(seq, 65 * SECOND, "stop", null, null);
        s.finish(65 * SECOND);
        assertEquals(2, s.hrr.rests.size());
        Hrr.Rest first = s.hrr.rests.get(0), last = s.hrr.rests.get(1);
        assertNull(first.targets[0].drop);
        assertEquals("rest_too_short", first.targets[0].reason);
        assertEquals(20, last.targets[0].drop, 0);
        assertEquals("rest_too_short", last.targets[1].reason);
        assertEquals("rest_too_short", last.targets[2].reason);
    }

    @Test public void previousTimerCannotEndRecoveryForANewerSetOrTheOtherSide() throws IOException {
        for (boolean sameRow : new boolean[] {false, true}) {
            String firstSide = sameRow ? "L" : null;
            String secondId = sameRow ? "a" : "b";
            String secondSide = sameRow ? "R" : null;
            Signals s = new Signals(row -> {});
            long seq = 0;
            s.measurement(seq++, 0, 1, bpm(150));
            s.mark(seq++, 0, "set", "a", firstSide);
            s.mark(seq++, 0, "rest_start", "a", firstSide);
            s.measurement(seq++, SECOND, 1, bpm(150));
            s.mark(seq++, SECOND, "set", secondId, secondSide);
            s.mark(seq++, SECOND, "rest_end", "a", firstSide);
            s.mark(seq++, SECOND, "rest_start", secondId, secondSide);
            for (int i = 1; i <= 60; i++) {
                long ns = (1 + i) * SECOND;
                s.measurement(seq++, ns, 1, bpm(110));
                if (i == 30) s.mark(seq++, ns, "rest_end", secondId, secondSide);
            }
            s.finish(61 * SECOND);
            assertEquals(2, s.hrr.rests.size());
            assertEquals("rest_too_short", s.hrr.rests.get(0).targets[0].reason);
            Hrr.Rest second = s.hrr.rests.get(1);
            assertEquals(40, second.targets[0].drop, 0);
            assertEquals("rest_too_short", second.targets[1].reason);
        }
    }

    @Test public void coverageBaselineAndUndoAreIndependentPerSide() {
        Hrr hrr = new Hrr();
        hrr.sample(0, 100);
        hrr.mark(1, 0, "set", "a", "L");
        hrr.sample(29 * SECOND, 90);
        hrr.mark(3, 40 * SECOND, "set", "a", "R");
        hrr.sample(70 * SECOND, 80);
        hrr.cut(70 * SECOND, "pause");
        assertEquals("no_coverage", hrr.rests.get(0).targets[0].reason);
        assertEquals("no_baseline", hrr.rests.get(1).targets[0].reason);
        hrr.mark(5, 80 * SECOND, "undo_set", "a", "L");
        assertEquals(1, hrr.rests.size());
        assertEquals("R", hrr.rests.get(0).side);
    }

    @Test public void gapOrPauseStopsRecoveryWithoutJoiningRuns() throws IOException {
        for (String cause : new String[] {"gap", "pause", "disconnect", "no_contact", "malformed"}) {
            Signals s = new Signals(row -> {});
            s.measurement(0, 0, 1, PAIR);
            s.mark(1, 0, "set", "a", null);
            if ("no_contact".equals(cause)) {
                s.measurement(2, SECOND, 1, Hrm.parse(new byte[] {4, 100}));
            } else if ("malformed".equals(cause)) {
                s.measurement(2, SECOND, 1, Hrm.parse(new byte[] {1}));
            } else if (!"gap".equals(cause)) {
                s.mark(2, SECOND, cause, null, null);
            }
            s.measurement(3, 30 * SECOND, 1, PAIR);
            s.finish(30 * SECOND);
            assertEquals(cause, s.hrr.rests.get(0).targets[0].reason);
            assertNull(s.hrr.rests.get(0).targets[0].drop);
            assertEquals("no_contact".equals(cause) ? 1 : 2, s.adjacentPairs);
        }
    }

    @Test public void identicalBytesRetainSequenceAndZeroDoesNotBridgeNeighbours() throws IOException {
        List<Signals.Interval> rows = new ArrayList<>();
        Signals s = new Signals(rows::add);
        s.measurement(0, 0, 1, PAIR);
        s.measurement(1, 0, 1, PAIR);
        s.measurement(2, SECOND, 1, Hrm.parse(new byte[] {0x16, 120, 0, 0}));
        s.measurement(3, SECOND * 2, 1, PAIR);
        s.measurement(4, SECOND * 3, 2, PAIR);
        s.finish(SECOND * 3);
        assertEquals(9, rows.size());
        assertEquals(1, rows.get(2).seq);
        assertEquals("zero_rr", rows.get(4).excluded);
        assertEquals(3, s.segments);
        assertEquals(5, s.adjacentPairs);
    }

    @Test public void fiveSecondsOfSilenceInvalidateRecoveryEvenWithAPerfectTarget() throws IOException {
        for (boolean gapBeforeSet : new boolean[] {true, false}) {
            Signals s = new Signals(row -> {});
            long seq = 0;
            long set = 5 * SECOND + 1;
            s.measurement(seq++, gapBeforeSet ? 0 : set, 1, bpm(150));
            s.mark(seq++, set, "set", "a", null);
            for (int second = 1; second <= 31; second++) {
                if (!gapBeforeSet && second >= 10 && second < 15) continue;
                s.measurement(seq++, set + second * SECOND, 1, bpm(110));
            }
            s.finish(set + 31 * SECOND);
            Hrr.Target target = s.hrr.rests.get(0).targets[0];
            assertNull(target.drop);
            assertEquals(gapBeforeSet ? "no_baseline" : "gap", target.reason);
        }
    }

    @Test public void changeInCadenceSplitsOnceAndAdapts() throws IOException {
        Signals s = new Signals(row -> {});
        int[] times = {0, 1, 3, 5, 7, 9};
        for (int i = 0; i < times.length; i++) s.measurement(i, times[i] * SECOND, 1, PAIR);
        s.finish(9 * SECOND);
        assertEquals(2, s.segments);
        assertEquals(1, s.gaps);
        assertEquals(10, s.adjacentPairs);
    }

    @Test public void bpmOnlyDoesNotImplyLostRadioButMissingIntervalsBreakAdjacency() throws IOException {
        List<Signals.Interval> rows = new ArrayList<>();
        Signals s = new Signals(rows::add);
        s.measurement(0, 0, 1, PAIR);
        s.mark(1, 0, "set", "a", null);
        for (int i = 1; i < 30; i++) s.measurement(i + 1, i * SECOND, 1, bpm(120));
        s.measurement(31, 30 * SECOND, 1, PAIR);
        s.finish(30 * SECOND);
        assertEquals(0, s.gaps);
        assertEquals(0, s.hrr.rests.get(0).targets[0].drop, 0);
        assertEquals(2, s.adjacentPairs);
        assertEquals("rr_coverage_unknown", rows.get(2).boundary);
        assertEquals(30_000, rows.get(3).endMs, 0);
    }

    @Test public void slowBeatCanSpanAnEmptyNotificationAndZeroRemainsRaw() throws IOException {
        List<Signals.Interval> rows = new ArrayList<>();
        Signals s = new Signals(rows::add);
        Hrm.Packet slow = Hrm.parse(new byte[] {0x16, 40, 0, 6});
        s.measurement(0, 0, 1, slow);
        s.measurement(1, SECOND, 1, bpm(40));
        s.measurement(2, 2 * SECOND, 1, slow);
        s.measurement(3, 3 * SECOND, 1, Hrm.parse(new byte[] {0x16, 0, 0, 0}));
        s.finish(3 * SECOND);
        assertEquals(1, s.adjacentPairs);
        assertEquals(1500, rows.get(1).endMs, 0);
        assertEquals(0, rows.get(2).ticks);
        assertEquals("zero_rr", rows.get(2).excluded);
    }

    @Test public void unstableLongSeriesAndBriefStableSeriesHaveNoDisplayMetrics() {
        Hrv run = new Hrv();
        assertEquals("no_valid_rr", run.reason());
        for (int i = 0; i < 59; i++) run.add(i, 0, 1000);
        assertEquals("too_short", run.reason());
        run.add(59, 0, 1000);
        assertNull(run.reason());
        assertEquals(0, run.pnn50Percent(), 0);
        for (int i = 0; i < 50; i++) run.add(i + 60, 0, 400);
        assertEquals("unstable", run.reason());
        assertNull(run.sdnnMs());
    }
}
