package ch.duartesantos.opengym.telemetry;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Recovery is scoped to one set and cut off by the first interruption in its rest. */
public final class Hrr {
    private static final long SECOND = 1_000_000_000L;
    private final ArrayDeque<Sample> recent = new ArrayDeque<>();
    public final List<Rest> rests = new ArrayList<>();
    private Rest current;

    private static final class Sample {
        final long ns;
        final int bpm;

        Sample(long ns, int bpm) {
            this.ns = ns;
            this.bpm = bpm;
        }
    }

    private static double median(List<Integer> values) {
        Collections.sort(values);
        int n = values.size();
        return (values.get((n - 1) / 2) + values.get(n / 2)) / 2.0;
    }

    public static final class Target {
        public final int seconds;
        public Double drop;
        public String reason;
        private final long at;
        private final List<Integer> samples = new ArrayList<>();
        private boolean before, after;

        Target(int seconds, long start) {
            this.seconds = seconds;
            at = start + seconds * SECOND;
        }

        void sample(long ns, int bpm) {
            if (Math.abs(ns - at) > SECOND) return;
            samples.add(bpm);
            before |= ns <= at;
            after |= ns >= at;
        }

        void end(long ns, Double baseline, String cause) {
            if (baseline == null) reason = "no_baseline";
            else if (ns < at) reason = cause;
            else if (!before || !after) reason = "rest_too_short".equals(cause) ? "no_coverage" : cause;
            else drop = baseline - median(samples);
            samples.clear();
        }
    }

    public static final class Rest {
        public final long seq, atNs;
        public final String side;
        public final Double baseline;
        public final Target[] targets;
        private final String sid;

        Rest(long seq, long ns, String sid, String side, Double baseline) {
            this.seq = seq;
            this.atNs = ns;
            this.sid = sid;
            this.side = side;
            this.baseline = baseline;
            targets = new Target[] {new Target(30, ns), new Target(60, ns), new Target(120, ns)};
        }

        boolean matches(String setId, String setSide) {
            return Objects.equals(sid, setId) && Objects.equals(side, setSide);
        }
    }

    private void prune(long ns) {
        while (!recent.isEmpty() && recent.peek().ns < ns - 3 * SECOND) recent.remove();
    }

    void sample(long ns, int bpm) {
        prune(ns);
        recent.add(new Sample(ns, bpm));
        if (current != null) {
            for (Target target : current.targets) target.sample(ns, bpm);
        }
    }

    void mark(long seq, long ns, String kind, String sid, String side) {
        if ("set".equals(kind)) {
            end(ns, "rest_too_short");
            prune(ns);
            List<Integer> bpm = new ArrayList<>();
            for (Sample sample : recent) if (sample.ns <= ns) bpm.add(sample.bpm);
            current = new Rest(seq, ns, sid, side, bpm.isEmpty() ? null : median(bpm));
            rests.add(current);
        } else if ("rest_end".equals(kind)) {
            // A new set can be marked before its predecessor's timer reports completion.
            if (current != null && current.matches(sid, side)) end(ns, "rest_too_short");
        } else if ("undo_set".equals(kind) && sid != null) {
            for (int i = rests.size() - 1; i >= 0; i--) {
                Rest rest = rests.get(i);
                if (rest.matches(sid, side)) {
                    if (current == rest) current = null;
                    rests.remove(i);
                    break;
                }
            }
        }
    }

    void cut(long ns, String cause) {
        recent.clear();
        end(ns, cause);
    }

    private void end(long ns, String cause) {
        if (current == null) return;
        for (Target target : current.targets) target.end(ns, current.baseline, cause);
        current = null;
    }
}
