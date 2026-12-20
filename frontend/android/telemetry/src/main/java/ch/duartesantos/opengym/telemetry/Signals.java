package ch.duartesantos.opengym.telemetry;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Replays events in saved order. Times are relative to session start, in monotonic nanoseconds.
 * Memory grows with marked sets, not with the number of heartbeats.
 */
public final class Signals {
    public static final String FILTER = "lab-2";
    public static final String LEGACY_FILTER = "lab-1";
    private static final long SECOND = 1_000_000_000L;
    private static final int RADIUS = 5;

    public interface Sink {
        void interval(Interval item) throws IOException;
    }

    public static final class Interval {
        public final long seq;
        public final int index, ticks;
        public final Double endMs;
        public Integer segment;
        public String excluded, boundary;

        Interval(long seq, int index, int ticks, Double endMs) {
            this.seq = seq;
            this.index = index;
            this.ticks = ticks;
            this.endMs = endMs;
        }
    }

    private static final class Reading {
        final long seq, ns;
        final Hrm.Packet packet;
        final double durationMs;

        Reading(long seq, long ns, Hrm.Packet packet) {
            this.seq = seq;
            this.ns = ns;
            this.packet = packet;
            long total = 0;
            for (int ticks : packet.rr) total += ticks;
            durationMs = Hrm.ms(total);
        }
    }

    public final Hrr hrr = new Hrr();
    public Hrv longest = new Hrv();
    public long packets, rawRr, validRr, adjacentPairs, malformed, contactLostPackets, delayedPairs, gaps;
    public int segments;
    public Integer maxBpm;
    private long bpmSum, bpmCount;
    private Hrv run;
    private final Sink sink;
    private final boolean legacyBoundaries;
    private final ArrayDeque<Integer> previous = new ArrayDeque<>();
    private final ArrayDeque<Interval> future = new ArrayDeque<>();
    private final ArrayDeque<Runnable> pendingMarks = new ArrayDeque<>();
    private Reading last, pending;
    private double period, beatMs;
    private boolean anchored, reacquiring, waitingForRr;
    private long lastRrNs;
    private String boundary;
    private int generation;

    public Signals(Sink sink) {
        this(sink, FILTER);
    }

    /** The app always uses the current filter. Offline replay can verify an older export. */
    public Signals(Sink sink, String filter) {
        legacyBoundaries = LEGACY_FILTER.equals(filter);
        if (!legacyBoundaries && !FILTER.equals(filter)) throw new IllegalArgumentException("Unsupported filter");
        this.sink = sink;
    }

    public Double averageBpm() { return bpmCount == 0 ? null : (double) bpmSum / bpmCount; }
    public Double excludedPercent() { return rawRr == 0 ? null : 100.0 * (rawRr - validRr) / rawRr; }

    public void measurement(long seq, long ns, int generation, Hrm.Packet packet) throws IOException {
        packets++;
        rawRr += packet.rr.length;
        if (last != null && generation != this.generation) {
            flushPending();
            cut(ns, "reconnect");
        }
        this.generation = generation;
        if (packet.validBpm() == null) {
            flushPending();
            cut(ns, packet.quality());
            if (packet.error != null) malformed++;
            if (Boolean.FALSE.equals(packet.contact)) {
                contactLostPackets++;
                reacquiring = true;
            }
            for (int i = 0; i < packet.rr.length; i++) {
                int ticks = packet.rr[i];
                reject(new Interval(seq, i, ticks, null), ticks == 0 ? "zero_rr" : packet.quality());
            }
            return;
        }
        Reading next = new Reading(seq, ns, packet);
        if (pending != null) {
            // A compressed follow-up and compatible RR duration confirm one delayed notification.
            double span = ns - last.ns;
            if (ns >= pending.ns && ns - pending.ns < period * 0.6
                    && Math.abs(span - 2 * period) <= period * 0.35
                    && pending.durationMs > 0 && next.durationMs > 0
                    && Math.abs((pending.durationMs + next.durationMs) * 1e6 - span) <= period * 0.35) {
                delayedPairs++;
                acceptPending();
                accept(next);
                return;
            }
            flushPending();
        }
        if (last != null) {
            long step = ns - last.ns;
            if (step < 0 || step > 3 * SECOND) {
                cut(ns, "gap");
            } else if (period > 0 && step > period * 1.6) {
                pending = next;
                return;
            } else if (step > 0) {
                period = period == 0 ? step : 0.8 * period + 0.2 * step;
            }
        }
        accept(next);
    }

    public void mark(long seq, long ns, String kind, String sid, String side) throws IOException {
        switch (kind) {
            case "note":
                return;
            case "set": case "rest_start": case "rest_end": case "undo_set":
                // A workout marker is not evidence of a radio gap. Wait for the next
                // reading, then apply these markers between the two BPM samples.
                if (legacyBoundaries) flushPending();
                if (pending == null) hrr.mark(seq, ns, kind, sid, side);
                else pendingMarks.add(() -> hrr.mark(seq, ns, kind, sid, side));
                return;
            default:
                flushPending();
                cut(ns, "stop".equals(kind) ? "rest_too_short" : kind);
        }
    }

    /** Also used for a recovered session without a final callback. */
    public void finish(long ns) throws IOException {
        flushPending();
        cut(ns, "rest_too_short");
    }

    private void flushPending() throws IOException {
        if (pending == null) return;
        cut(pending.ns, "unknown_coverage");
        acceptPending();
    }

    private void acceptPending() throws IOException {
        accept(pending);
        pending = null;
        while (!pendingMarks.isEmpty()) pendingMarks.remove().run();
    }

    private void cut(long ns, String reason) throws IOException {
        if ("unknown_coverage".equals(reason) || "gap".equals(reason)) gaps++;
        flushIntervals();
        boundary = reason;
        anchored = false;
        waitingForRr = false;
        last = null;
        period = 0;
        hrr.cut(ns, reason);
    }

    private void accept(Reading reading) throws IOException {
        last = reading;
        Hrm.Packet packet = reading.packet;
        bpmCount++;
        bpmSum += packet.bpm;
        maxBpm = maxBpm == null ? packet.bpm : Math.max(maxBpm, packet.bpm);
        hrr.sample(reading.ns, packet.bpm);
        if (packet.rr.length == 0) {
            waitingForRr = anchored;
            return;
        }
        if (waitingForRr) {
            // A slow beat can span a BPM-only notification. Split only the RR clock when
            // even an extra full beat cannot explain the time without intervals.
            int longestBeat = 0;
            for (int tick : packet.rr) longestBeat = Math.max(longestBeat, tick);
            double uncoveredMs = (reading.ns - lastRrNs) / 1e6 - reading.durationMs;
            if (uncoveredMs >= Hrm.ms(longestBeat)) {
                flushIntervals();
                boundary = "rr_coverage_unknown";
                anchored = false;
            }
            waitingForRr = false;
        }
        lastRrNs = reading.ns;
        // Anchor once per delivery segment. Reanchoring every packet can make beats run backwards.
        if (!anchored) {
            beatMs = reading.ns / 1e6 - reading.durationMs;
            anchored = true;
        }
        for (int i = 0; i < packet.rr.length; i++) {
            int ticks = packet.rr[i];
            beatMs += Hrm.ms(ticks);
            if (ticks == 0 || reacquiring) {
                flushIntervals();
                reject(new Interval(reading.seq, i, ticks, null), ticks == 0 ? "zero_rr" : "reacquired");
                reacquiring = false;
                if (ticks == 0) anchored = false;
            } else {
                future.add(new Interval(reading.seq, i, ticks, anchored ? beatMs : null));
                if (previous.size() < RADIUS || future.size() > RADIUS) emit();
            }
        }
    }

    private void flushIntervals() throws IOException {
        while (!future.isEmpty()) emit();
        previous.clear();
        run = null;
    }

    private void reject(Interval item, String cause) throws IOException {
        item.excluded = boundary = cause;
        run = null;
        sink.interval(item);
    }

    private boolean outlier(int ticks) {
        if (previous.size() != RADIUS || future.size() != RADIUS) return false;
        int[] neighbours = new int[2 * RADIUS];
        int i = 0;
        for (int before : previous) neighbours[i++] = before;
        for (Interval after : future) neighbours[i++] = after.ticks;
        Arrays.sort(neighbours);
        double median = (neighbours[RADIUS - 1] + neighbours[RADIUS]) / 2.0;
        return Math.abs(ticks - median) > 0.20 * median;
    }

    private void emit() throws IOException {
        Interval item = future.remove();
        if (outlier(item.ticks)) {
            reject(item, "outlier");
        } else {
            if (run == null) {
                run = new Hrv();
                segments++;
                item.boundary = boundary;
                boundary = null;
            } else {
                adjacentPairs++;
            }
            validRr++;
            run.add(item.seq, item.index, Hrm.ms(item.ticks));
            if (run.durationMs > longest.durationMs) longest = run;
            item.segment = segments;
            sink.interval(item);
        }
        previous.add(item.ticks);
        if (previous.size() > RADIUS) previous.remove();
    }
}
