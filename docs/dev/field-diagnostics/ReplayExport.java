import ch.duartesantos.opengym.telemetry.Hrm;
import ch.duartesantos.opengym.telemetry.Hrr;
import ch.duartesantos.opengym.telemetry.Hrv;
import ch.duartesantos.opengym.telemetry.Signals;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/** Replay one Lab JSON export through the exact classes used by Android. No Android SDK required. */
public final class ReplayExport {
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final Set<String> MARKS = Set.of("pause", "resume", "set", "rest_start", "rest_end",
            "note", "undo_set", "disconnect", "subscribed", "connecting", "error");

    // Report field positions only. Do not print untrusted text, payloads or parser exceptions.
    private static final class Mismatch extends RuntimeException {
        Mismatch(String field) { super(field); }
    }

    private static void check(boolean match, String field) {
        if (!match) throw new Mismatch(field);
    }

    private record Row(JSONObject obj, String path) {
        void expect(String key, Object expected) {
            Object actual = obj.opt(key);
            // Missing fields are not equivalent to an explicitly unavailable measurement.
            if (expected instanceof Number a && actual instanceof Number b) {
                check(a.doubleValue() == b.doubleValue(), path + "." + key);
            } else {
                check(expected == null ? actual == JSONObject.NULL : expected.equals(actual), path + "." + key);
            }
        }

        long timeNs() {
            long ns = Math.round(obj.getDouble("timeMs") * 1e6);
            check(ns >= 0 && ns < Long.MAX_VALUE, path + ".timeMs");
            expect("timeMs", ns / 1e6);
            return ns;
        }
    }

    private final JSONArray intervals;
    private int nextInterval;

    // Check recorder behaviour independently of the derived HRV/HRR summary.
    // A measurement may predate its subscription ACK, but never the last resume.
    private static final class Recording {
        private boolean paused;
        private long resumedAt;
        private int pauses, subscriptions, disconnects, notes, errors;

        void event(Row row, String kind, long ns) {
            switch (kind) {
                case "pause" -> {
                    check(!paused, row.path + ".duplicatePause");
                    paused = true;
                    pauses++;
                }
                case "resume" -> {
                    check(paused, row.path + ".unexpectedResume");
                    paused = false;
                    resumedAt = ns;
                }
                case "battery", "measurement" -> {
                    check(!paused, row.path + ".whilePaused");
                    check(ns >= resumedAt, row.path + ".beforeResume");
                }
                case "subscribed" -> subscriptions++;
                case "disconnect" -> disconnects++;
                case "note" -> notes++;
                case "error" -> errors++;
            }
        }

        void report(Signals s) {
            System.out.printf("Recorder: subscriptions=%d disconnects=%d errors=%d pauses=%d notes=%d "
                            + "delayedPairs=%d uncertainGaps=%d contactLost=%d malformed=%d%n",
                    subscriptions, disconnects, errors, pauses, notes, s.delayedPairs, s.gaps,
                    s.contactLostPackets, s.malformed);
        }
    }

    private ReplayExport(JSONArray intervals) {
        this.intervals = intervals;
    }

    private void interval(Signals.Interval item) {
        check(nextInterval < intervals.length(), "intervals.length");
        var row = new Row(intervals.getJSONObject(nextInterval), "intervals[" + nextInterval + "]");
        row.expect("seq", item.seq);
        row.expect("index", item.index);
        row.expect("ticks", item.ticks);
        row.expect("rrMs", Hrm.ms(item.ticks));
        row.expect("estimatedEndMs", item.endMs);
        row.expect("segment", item.segment);
        row.expect("excluded", item.excluded);
        row.expect("boundary", item.boundary);
        nextInterval++;
    }

    private static Hrm.Packet parse(Row row) {
        var p = Hrm.parse(HexFormat.of().parseHex(row.obj.getString("hex")));
        row.expect("flags", p.flags);
        row.expect("bpm", p.bpm);
        row.expect("contact", p.contact);
        row.expect("energyKj", p.energyKj);
        row.expect("quality", p.quality());
        row.expect("error", p.error);
        row.expect("rrCount", p.rr.length);
        JSONArray rr = row.obj.getJSONArray("rr");
        check(rr.length() == p.rr.length, row.path + ".rr.length");
        for (int i = 0; i < p.rr.length; i++) {
            check(rr.get(i).equals(p.rr[i]), row.path + ".rr[" + i + "]");
        }
        return p;
    }

    private static void summary(Row row, Signals s) {
        row.expect("packets", s.packets);
        row.expect("rrCount", s.rawRr);
        row.expect("validRr", s.validRr);
        row.expect("excludedPercent", s.excludedPercent());
        row.expect("segments", s.segments);
        row.expect("adjacentPairs", s.adjacentPairs);
        row.expect("malformed", s.malformed);
        row.expect("contactLostPackets", s.contactLostPackets);
        row.expect("delayedPairs", s.delayedPairs);
        row.expect("uncertainGaps", s.gaps);
        row.expect("missingPacketCount", null);
        row.expect("averageBpm", s.averageBpm());
        row.expect("maxBpm", s.maxBpm);

        checkHrv(new Row(row.obj.getJSONObject("hrv"), "summary.hrv"), s.longest);
        checkHrr(row.obj.getJSONArray("hrr"), s.hrr);
    }

    private static void checkHrv(Row hrv, Hrv h) {
        hrv.expect("window", "longest_continuous");
        hrv.expect("intervals", h.intervals);
        hrv.expect("pairs", h.pairs());
        hrv.expect("durationMs", h.durationMs);
        hrv.expect("rmssdMs", h.rmssdMs());
        hrv.expect("sdnnMs", h.sdnnMs());
        hrv.expect("pnn50Percent", h.pnn50Percent());
        hrv.expect("reason", h.reason());
        hrv.expect("minIntervals", Hrv.MIN_INTERVALS);
        hrv.expect("minDurationMs", Hrv.MIN_DURATION_MS);
        hrv.expect("maxCv", Hrv.MAX_CV);
        if (h.intervals > 0) {
            hrv.expect("firstSeq", h.firstSeq);
            hrv.expect("firstIndex", h.firstIndex);
            hrv.expect("lastSeq", h.lastSeq);
            hrv.expect("lastIndex", h.lastIndex);
        }
    }

    private static void checkHrr(JSONArray hrr, Hrr analysis) {
        check(hrr.length() == analysis.rests.size(), "summary.hrr.length");
        for (int i = 0; i < hrr.length(); i++) {
            Hrr.Rest rest = analysis.rests.get(i);
            var r = new Row(hrr.getJSONObject(i), "summary.hrr[" + i + "]");
            r.expect("seq", rest.seq);
            r.expect("atMs", rest.atNs / 1e6);
            r.expect("side", rest.side);
            r.expect("baselineBpm", rest.baseline);
            for (Hrr.Target t : rest.targets) {
                r.expect("hrr" + t.seconds, t.drop);
                r.expect("reason" + t.seconds, t.reason);
            }
        }
    }

    private void replay(JSONArray events, Row meta) throws IOException {
        meta.expect("schema", 1);
        meta.expect("source", "ble_hrs");
        String filter = meta.obj.getString("filterVersion");
        check(Signals.FILTER.equals(filter) || Signals.LEGACY_FILTER.equals(filter), "summary.filterVersion");
        check(!meta.obj.getString("reason").isBlank(), "summary.reason");
        check(!events.isEmpty(), "events.length");
        Signals s = new Signals(this::interval, filter);
        Recording recording = new Recording();
        var start = new Row(events.getJSONObject(0), "events[0]");
        start.expect("kind", "start");
        start.expect("seq", 0);
        start.expect("timeMs", 0);
        s.mark(0, 0, "start", null, null);
        long endNs = 0;
        boolean stopped = false;
        for (int seq = 1; seq < events.length(); seq++) {
            JSONObject event = events.getJSONObject(seq);
            var row = new Row(event, "events[" + seq + "]");
            row.expect("seq", seq);
            String kind = event.getString("kind");
            long ns = row.timeNs();
            recording.event(row, kind, ns);
            // Buffered notifications can arrive before the subscription acknowledgement.
            // Storage processes them in seq order and retains the greatest timestamp.
            endNs = Math.max(endNs, ns);
            switch (kind) {
                case "measurement" -> {
                    int generation = event.getInt("generation");
                    row.expect("generation", generation);
                    s.measurement(seq, ns, generation, parse(row));
                }
                case "battery" -> {
                    byte[] raw = HexFormat.of().parseHex(event.getString("hex"));
                    row.expect("batteryPercent", Hrm.battery(raw));
                    row.expect("error", Hrm.batteryError(raw));
                }
                case "stop" -> {
                    check(seq == events.length() - 1, row.path + ".stop");
                    stopped = true;
                    s.mark(seq, ns, kind, null, null);
                }
                default -> {
                    check(MARKS.contains(kind), row.path + ".kind");
                    s.mark(seq, ns, kind, event.optString("setRef", null), event.optString("side", null));
                }
            }
        }
        // onDestroy may write an interrupted stop. Recovery after process death cannot.
        if (!stopped) meta.expect("reason", "interrupted");
        s.finish(endNs);
        check(nextInterval == intervals.length(), "intervals.length");
        meta.expect("durationMs", endNs / 1_000_000);
        summary(meta, s);
        System.out.printf("OK: %d events, %d measurements, %d RR, %d accepted, %d segments, %d recoveries%n",
                events.length(), s.packets, s.rawRr, s.validRr, s.segments, s.hrr.rests.size());
        recording.report(s);
    }

    public static void main(String[] args) {
        try {
            byte[] bytes = System.in.readNBytes(MAX_BYTES + 1);
            check(bytes.length <= MAX_BYTES, "input exceeds 16 MiB");
            var input = new JSONTokener(new String(bytes, StandardCharsets.UTF_8));
            var data = new JSONObject(input);
            check(input.nextClean() == 0, "trailing data");
            var replay = new ReplayExport(data.getJSONArray("intervals"));
            replay.replay(data.getJSONArray("events"), new Row(data.getJSONObject("summary"), "summary"));
        } catch (Mismatch mismatch) {
            System.err.println("Mismatch: " + mismatch.getMessage());
            System.exit(1);
        } catch (IOException | RuntimeException invalid) {
            System.err.println("Cannot read this export. Expected one Lab JSON document on stdin.");
            System.exit(1);
        }
    }
}
