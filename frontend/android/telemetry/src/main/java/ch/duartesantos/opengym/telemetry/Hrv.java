package ch.duartesantos.opengym.telemetry;

/** One continuous run. Welford's online variance avoids retaining the series. */
public final class Hrv {
    public static final int MIN_INTERVALS = 30;
    public static final long MIN_DURATION_MS = 60_000;
    public static final double MAX_CV = 0.20;

    public long intervals;
    public double durationMs;
    public long firstSeq, lastSeq;
    public int firstIndex, lastIndex;
    private double mean, m2, last, sumSquares;
    private long over50;

    void add(long seq, int index, double ms) {
        if (intervals == 0) {
            firstSeq = seq;
            firstIndex = index;
        } else {
            double change = ms - last;
            sumSquares += change * change;
            if (Math.abs(change) > 50) over50++;
        }
        lastSeq = seq;
        lastIndex = index;
        last = ms;
        durationMs += ms;
        double delta = ms - mean;
        mean += delta / ++intervals;
        m2 += delta * (ms - mean);
    }

    public long pairs() { return Math.max(0, intervals - 1); }

    // Raw formulae are also used by the small arithmetic fixtures. Gate display via reason().
    double rmssd() { return Math.sqrt(sumSquares / pairs()); }
    double sdnn() { return Math.sqrt(m2 / pairs()); }
    double pnn50() { return 100.0 * over50 / pairs(); }

    public String reason() {
        if (intervals == 0) return "no_valid_rr";
        if (intervals < MIN_INTERVALS || durationMs < MIN_DURATION_MS) return "too_short";
        if (sdnn() > mean * MAX_CV) return "unstable";
        return null;
    }

    public Double rmssdMs() { return reason() == null ? rmssd() : null; }
    public Double sdnnMs() { return reason() == null ? sdnn() : null; }
    public Double pnn50Percent() { return reason() == null ? pnn50() : null; }
}
