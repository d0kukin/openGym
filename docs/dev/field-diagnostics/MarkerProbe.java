import ch.duartesantos.opengym.telemetry.Hrm;
import ch.duartesantos.opengym.telemetry.Signals;
import java.util.Objects;

/** A hypothetical new marker injected straight into the analyzer, bypassing the store's allowlist. */
public class MarkerProbe {
    private static final long SECOND = 1_000_000_000L;

    private static void run(String extra) throws Exception {
        Signals signals = new Signals(row -> {});
        int seq = 0;
        for (int second = 0; second < 180; second++) {
            long ns = second * SECOND;
            // 60 bpm, skin contact present, one RR of 1024 ticks.
            signals.measurement(seq++, ns, 1, Hrm.parse(new byte[] {0x16, 60, 0, 4}));
            if (second == 5) signals.mark(seq++, ns + 1, "set", "demo", null);
            if (extra != null && second % 15 == 14) signals.mark(seq++, ns + 2, extra, null, null);
        }
        signals.finish(180 * SECOND);
        var targets = signals.hrr.rests.get(0).targets;
        System.out.printf("extra=%s segments=%d longest=%.0fs HRV=%s HRR=%s/%s/%s%n",
                extra, signals.segments, signals.longest.durationMs / 1000,
                signals.longest.reason() == null ? "available" : signals.longest.reason(),
                targets[0].drop, targets[1].drop, targets[2].drop);
        boolean interrupted = "upload_ok".equals(extra);
        if (signals.segments != (interrupted ? 12 : 1)
                || signals.longest.durationMs != (interrupted ? 15_000 : 180_000)
                || !Objects.equals(signals.longest.reason(), interrupted ? "too_short" : null)) {
            throw new AssertionError("Unexpected HRV segmentation");
        }
        for (var target : targets) {
            if (!Objects.equals(target.reason, interrupted ? "upload_ok" : null)
                    || !Objects.equals(target.drop, interrupted ? null : 0.0)) {
                throw new AssertionError("Unexpected HRR result");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        run(null);
        run("note");
        run("upload_ok");
    }
}
