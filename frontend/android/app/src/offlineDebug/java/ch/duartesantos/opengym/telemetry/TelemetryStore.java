package ch.duartesantos.opengym.telemetry;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** One writer in the foreground service. All calls, including export, belong off the UI thread. */
public final class TelemetryStore extends SQLiteOpenHelper {
    private static final List<String> MARKS = Arrays.asList("pause", "resume", "set", "rest_start",
            "rest_end", "note", "undo_set", "disconnect", "subscribed", "connecting", "error");
    private static final List<String> REASONS = Arrays.asList("finish", "cancel", "manual", "notification",
            "error", "interrupted", "timeout", "disconnected");
    private static final List<String> SIDES = Arrays.asList("L", "R", "left", "right");

    private static TelemetryStore instance;
    // Only deletion competes with reading a closed session. Never block a recording on SAF I/O.
    private final Object archive = new Object();

    public static synchronized TelemetryStore get(Context context) {
        if (instance == null) instance = new TelemetryStore(context.getApplicationContext(), "lab-hr.db");
        return instance;
    }

    TelemetryStore(Context context, String filename) {
        super(context, new File(context.getNoBackupFilesDir(), filename).getAbsolutePath(), null, 1);
        setWriteAheadLoggingEnabled(true);
    }

    @Override public void onConfigure(SQLiteDatabase db) {
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE sessions (id TEXT PRIMARY KEY NOT NULL, profile TEXT NOT NULL, wid TEXT,"
                + " start_ns INTEGER NOT NULL, start_utc INTEGER NOT NULL, last_ns INTEGER NOT NULL,"
                + " packets INTEGER NOT NULL DEFAULT 0, rr_count INTEGER NOT NULL DEFAULT 0,"
                + " next_seq INTEGER NOT NULL DEFAULT 0, reason TEXT)");
        db.execSQL("CREATE INDEX sessions_profile ON sessions(profile)");
        // The original characteristic is the authoritative ordered array of ALL intervals.
        // Recompute quality on read, including the five following neighbours of a possible outlier.
        db.execSQL("CREATE TABLE events (session TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,"
                + " seq INTEGER NOT NULL, ns INTEGER NOT NULL, utc INTEGER NOT NULL, kind TEXT NOT NULL,"
                + " generation INTEGER NOT NULL, raw BLOB, event_id TEXT, sid TEXT, side TEXT, status INTEGER,"
                + " PRIMARY KEY(session, seq), UNIQUE(session, event_id))");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unsupported telemetry schema");
    }

    public void recover() {
        // A process death has no stop callback. Keep the last committed monotonic timestamp.
        getWritableDatabase().execSQL("UPDATE sessions SET reason='interrupted' WHERE reason IS NULL");
    }

    private static boolean empty(String text) { return text == null || text.isEmpty(); }

    public void start(String id, String profileId, String wid) {
        if (empty(id) || empty(profileId)) throw new IllegalArgumentException("Missing session or profile");
        if (empty(wid)) wid = null;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            try (Cursor c = db.rawQuery("SELECT id,profile,wid FROM sessions WHERE reason IS NULL", null)) {
                if (c.moveToFirst()) {
                    if (id.equals(c.getString(0)) && profileId.equals(c.getString(1))
                            && Objects.equals(wid, c.getString(2))) return;
                    throw new IllegalStateException("Recording already active");
                }
            }
            long ns = SystemClock.elapsedRealtimeNanos();
            long utc = System.currentTimeMillis();
            db.execSQL("INSERT INTO sessions(id,profile,wid,start_ns,last_ns,start_utc,next_seq)"
                    + " VALUES(?,?,?,?,?,?,1)", new Object[] {id, profileId, wid, ns, ns, utc});
            db.execSQL("INSERT INTO events(session,seq,ns,utc,kind,generation) VALUES(?,0,?,?,'start',0)",
                    new Object[] {id, ns, utc});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public Hrm.Packet packet(String id, int generation, long elapsedNs, long utcMs, byte[] raw) {
        Hrm.Packet packet = Hrm.parse(raw);
        append(id, generation, elapsedNs, utcMs, "measurement", raw, packet.rr.length,
                null, null, null, null, null);
        return packet;
    }

    public Integer battery(String id, int generation, long elapsedNs, long utcMs, byte[] raw) {
        append(id, generation, elapsedNs, utcMs, "battery", raw, 0, null, null, null, null, null);
        return Hrm.battery(raw);
    }

    /** A retried marker must not change the recorder's pause state a second time. */
    public boolean mark(String id, String kind, String eventId, String sid, String side,
                        int generation, long elapsedNs, long utcMs) {
        return mark(id, kind, eventId, sid, side, generation, elapsedNs, utcMs, null);
    }

    public boolean mark(String id, String kind, String eventId, String sid, String side,
                        int generation, long elapsedNs, long utcMs, Integer status) {
        if (!MARKS.contains(kind)) throw new IllegalArgumentException("Unknown marker");
        return append(id, generation, elapsedNs, utcMs, kind, null, 0, empty(eventId) ? null : eventId,
                sid, SIDES.contains(side) ? side : null, status, null);
    }

    public void stop(String id, String reason) {
        append(id, 0, SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis(), "stop",
                null, 0, null, null, null, null, REASONS.contains(reason) ? reason : "other");
    }

    private boolean append(String id, int generation, long ns, long utc, String kind, byte[] raw, int rr,
                           String eventId, String sid, String side, Integer status, String reason) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long seq;
            try (Cursor c = db.rawQuery("SELECT next_seq FROM sessions WHERE id=? AND reason IS NULL",
                    new String[] {id})) {
                if (!c.moveToFirst()) {
                    if (reason != null) return false;
                    throw new IllegalStateException("Session is not active");
                }
                seq = c.getLong(0);
            }
            if (eventId != null) {
                try (Cursor c = db.rawQuery("SELECT 1 FROM events WHERE session=? AND event_id=?",
                        new String[] {id, eventId})) {
                    if (c.moveToFirst()) return false;
                }
            }
            ContentValues row = new ContentValues();
            row.put("session", id);
            row.put("seq", seq);
            row.put("ns", ns);
            row.put("utc", utc);
            row.put("generation", generation);
            row.put("kind", kind);
            row.put("raw", raw);
            row.put("event_id", eventId);
            row.put("sid", sid);
            row.put("side", side);
            row.put("status", status);
            db.insertOrThrow("events", null, row);
            db.execSQL("UPDATE sessions SET last_ns=max(last_ns,?), next_seq=next_seq+1,"
                    + " packets=packets+?, rr_count=rr_count+?, reason=? WHERE id=?",
                    new Object[] {ns, "measurement".equals(kind) ? 1 : 0, rr, reason, id});
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    public void delete(String id) {
        synchronized (archive) {
            getWritableDatabase().delete("sessions", "id=? AND reason IS NOT NULL", new String[] {id});
        }
    }

    public void deleteProfile(String profileId) {
        synchronized (archive) {
            getWritableDatabase().delete("sessions", "profile=? AND reason IS NOT NULL", new String[] {profileId});
        }
    }

    public boolean owns(String id, String profileId) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM sessions WHERE id=? AND profile=? AND reason IS NOT NULL", new String[] {id, profileId})) {
            return c.moveToFirst();
        }
    }

    private static final String CLOSED = "SELECT id,wid,start_utc,start_ns,last_ns,packets,rr_count,reason,next_seq"
            + " FROM sessions WHERE reason IS NOT NULL AND ";

    private static JSONObject metadata(Cursor c) throws JSONException {
        return new JSONObject().put("mode", c.isNull(1) ? "test" : "workout")
                .put("durationMs", (c.getLong(4) - c.getLong(3)) / 1_000_000)
                .put("packets", c.getLong(5)).put("rrCount", c.getLong(6)).put("reason", c.getString(7));
    }

    public JSONArray list(String profileId) {
        JSONArray result = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(CLOSED + "profile=? ORDER BY rowid DESC",
                new String[] {profileId})) {
            while (c.moveToNext()) {
                result.put(metadata(c).put("id", c.getString(0)).put("startedMs", c.getLong(2)));
            }
        } catch (JSONException invalid) {
            throw new IllegalStateException("Invalid session metadata");
        }
        return result;
    }

    private static Object nullable(Object value) { return value == null ? JSONObject.NULL : value; }

    private static final String EVENTS =
            "SELECT seq,ns,utc,kind,generation,raw,sid,side,status FROM events WHERE session=? ORDER BY seq";

    private static JSONObject metrics(JSONObject summary, Signals s) throws JSONException {
        Hrv h = s.longest;
        JSONObject hrv = new JSONObject().put("window", "longest_continuous")
                .put("intervals", h.intervals).put("pairs", h.pairs()).put("durationMs", h.durationMs)
                .put("rmssdMs", nullable(h.rmssdMs())).put("sdnnMs", nullable(h.sdnnMs()))
                .put("pnn50Percent", nullable(h.pnn50Percent())).put("reason", nullable(h.reason()))
                .put("minIntervals", Hrv.MIN_INTERVALS).put("minDurationMs", Hrv.MIN_DURATION_MS)
                .put("maxCv", Hrv.MAX_CV);
        if (h.intervals > 0) {
            hrv.put("firstSeq", h.firstSeq).put("firstIndex", h.firstIndex)
                    .put("lastSeq", h.lastSeq).put("lastIndex", h.lastIndex);
        }
        JSONArray hrr = new JSONArray();
        for (Hrr.Rest rest : s.hrr.rests) {
            JSONObject row = new JSONObject().put("seq", rest.seq).put("atMs", rest.atNs / 1e6)
                    .put("side", nullable(rest.side)).put("baselineBpm", nullable(rest.baseline));
            for (Hrr.Target target : rest.targets) {
                row.put("hrr" + target.seconds, nullable(target.drop))
                        .put("reason" + target.seconds, nullable(target.reason));
            }
            hrr.put(row);
        }
        return summary.put("source", "ble_hrs").put("filterVersion", Signals.FILTER)
                .put("validRr", s.validRr).put("excludedPercent", nullable(s.excludedPercent()))
                .put("segments", s.segments).put("adjacentPairs", s.adjacentPairs)
                .put("malformed", s.malformed).put("contactLostPackets", s.contactLostPackets)
                .put("delayedPairs", s.delayedPairs).put("uncertainGaps", s.gaps)
                .put("missingPacketCount", JSONObject.NULL)
                .put("averageBpm", nullable(s.averageBpm())).put("maxBpm", nullable(s.maxBpm))
                .put("hrv", hrv).put("hrr", hrr);
    }

    private static String hex(byte[] raw) {
        if (raw == null) return "";
        String digits = "0123456789ABCDEF";
        StringBuilder result = new StringBuilder(2 * raw.length);
        for (byte b : raw) result.append(digits.charAt((b & 255) >>> 4)).append(digits.charAt(b & 15));
        return result.toString();
    }

    private void events(String id, long origin, Rows rows, boolean includeUtc) throws IOException, JSONException {
        // Link set, undo and rest events inside this file without sharing the diary's row ids.
        HashMap<String, Integer> setRefs = new HashMap<>();
        try (Cursor c = getReadableDatabase().rawQuery(EVENTS, new String[] {id})) {
            while (c.moveToNext()) {
                String kind = c.getString(3);
                JSONObject row = new JSONObject().put("seq", c.getLong(0)).put("timeMs", (c.getLong(1) - origin) / 1e6)
                        .put("kind", kind).put("generation", c.getInt(4));
                if (includeUtc) row.put("utcMs", c.getLong(2));
                if (!c.isNull(8)) row.put("status", c.getInt(8));
                if (!c.isNull(6)) row.put("setRef", setRefs.computeIfAbsent(c.getString(6), k -> setRefs.size() + 1));
                if (SIDES.contains(c.getString(7))) row.put("side", c.getString(7));
                if ("measurement".equals(kind)) {
                    byte[] raw = c.getBlob(5);
                    Hrm.Packet packet = Hrm.parse(raw);
                    row.put("hex", hex(raw)).put("flags", nullable(packet.flags)).put("bpm", nullable(packet.bpm))
                            .put("contact", nullable(packet.contact)).put("energyKj", nullable(packet.energyKj))
                            .put("rrCount", packet.rr.length).put("rr", new JSONArray(packet.rr))
                            .put("error", nullable(packet.error)).put("quality", packet.quality());
                } else if ("battery".equals(kind)) {
                    byte[] raw = c.getBlob(5);
                    row.put("hex", hex(raw)).put("batteryPercent", nullable(Hrm.battery(raw)))
                            .put("error", nullable(Hrm.batteryError(raw)));
                }
                rows.add(row);
            }
        }
    }

    private JSONObject analyze(String id, Cursor session, Rows intervals) throws IOException, JSONException {
        long origin = session.getLong(3);
        Signals s = new Signals(item -> {
            if (intervals == null) return;
            try {
                intervals.add(new JSONObject().put("seq", item.seq).put("index", item.index)
                        .put("ticks", item.ticks).put("rrMs", Hrm.ms(item.ticks))
                        .put("estimatedEndMs", nullable(item.endMs)).put("segment", nullable(item.segment))
                        .put("excluded", nullable(item.excluded)).put("boundary", nullable(item.boundary)));
            } catch (JSONException e) {
                throw new IOException("Invalid interval");
            }
        });
        long count = 0;
        try (Cursor c = getReadableDatabase().rawQuery(EVENTS, new String[] {id})) {
            while (c.moveToNext()) {
                long seq = c.getLong(0);
                if (seq != count++) throw new IOException("Incomplete sequence");
                long ns = c.getLong(1) - origin;
                String kind = c.getString(3);
                if ("measurement".equals(kind)) {
                    s.measurement(seq, ns, c.getInt(4), Hrm.parse(c.getBlob(5)));
                } else if (!"battery".equals(kind)) {
                    s.mark(seq, ns, kind, c.getString(6), c.getString(7));
                }
            }
        }
        if (session.getLong(8) != count || session.getLong(5) != s.packets || session.getLong(6) != s.rawRr) {
            throw new IOException("Incomplete session");
        }
        s.finish(session.getLong(4) - origin);
        return metrics(metadata(session), s);
    }

    public JSONObject summary(String id) {
        synchronized (archive) {
            try (Cursor c = getReadableDatabase().rawQuery(CLOSED + "id=?", new String[] {id})) {
                if (!c.moveToFirst()) throw new IllegalStateException("No closed session");
                return analyze(id, c, null);
            } catch (IOException | JSONException e) {
                throw new IllegalStateException("Cannot read telemetry");
            }
        }
    }

    private static final String EVENT_COLUMNS = "seq,timeMs,kind,generation,status,setRef,side,hex,flags,bpm,contact,"
            + "energyKj,rrCount,batteryPercent,error,quality";
    private static final String RR_COLUMNS = "seq,index,ticks,rrMs,estimatedEndMs,segment,excluded,boundary";

    /** Stream rows, with the same fields in both formats. The CSV join key is seq. */
    private static final class Rows {
        private final Writer out;
        private final String[] columns;
        private boolean first = true;

        Rows(Writer out, String csvHeader) throws IOException {
            this.out = out;
            columns = csvHeader == null ? null : csvHeader.split(",");
            if (columns != null) out.write(csvHeader + "\r\n");
        }

        void add(JSONObject row) throws IOException {
            if (columns == null) {
                if (!first) out.write(",");
                out.write(row.toString());
                first = false;
                return;
            }
            for (int i = 0; i < columns.length; i++) {
                if (i > 0) out.write(',');
                Object value = row.opt(columns[i]);
                if (value == null || value == JSONObject.NULL) continue;
                if (value instanceof String) {
                    // All text comes from fixed enums or hex. Fail closed if a future column adds free text.
                    String text = (String) value;
                    for (int j = 0; j < text.length(); j++) {
                        char ch = text.charAt(j);
                        if (!(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z'
                                || ch >= '0' && ch <= '9' || ch == '_')) {
                            throw new IOException("Unsafe CSV text");
                        }
                    }
                    if ("hex".equals(columns[i])) out.write("0x");
                }
                out.write(value.toString());
            }
            out.write("\r\n");
        }
    }

    private static void entry(ZipOutputStream zip, String name) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(315619200000L); // Fixed ZIP timestamp, 1980-01-02 UTC.
        zip.putNextEntry(entry);
    }

    /** The caller owns the SAF stream. No private IDs, paths or arbitrary marker text leave this store. */
    public void export(String id, OutputStream out, String format, boolean includeUtc) throws IOException {
        boolean csv = "zip".equals(format) || "csv".equals(format);
        if (!csv && !"json".equals(format)) throw new IllegalArgumentException("Unknown export format");
        synchronized (archive) {
            try (Cursor c = getReadableDatabase().rawQuery(CLOSED + "id=?", new String[] {id});
                 ZipOutputStream zip = csv ? new ZipOutputStream(new FilterOutputStream(out) {
                     @Override public void close() throws IOException { flush(); }
                 }) : null) {
                if (!c.moveToFirst()) throw new IOException("No closed session");
                Writer writer = new BufferedWriter(new OutputStreamWriter(csv ? zip : out, StandardCharsets.UTF_8));
                if (csv) entry(zip, "events.csv");
                else writer.write("{\"events\":[");
                String columns = EVENT_COLUMNS + (includeUtc ? ",utcMs" : "");
                events(id, c.getLong(3), new Rows(writer, csv ? columns : null), includeUtc);
                if (csv) {
                    writer.flush();
                    zip.closeEntry();
                    entry(zip, "intervals.csv");
                } else writer.write("],\"intervals\":[");
                JSONObject result = analyze(id, c, new Rows(writer, csv ? RR_COLUMNS : null));
                result.put("schema", 1).put("exportId", UUID.randomUUID().toString())
                        .put("units", new JSONObject().put("rr", "1/1024 s").put("time", "ms from start")
                                .put("bpm", "beats/min").put("energy", "kJ").put("hrr", "beats/min"));
                if (includeUtc) result.put("startedMs", c.getLong(2));
                if (csv) {
                    writer.flush();
                    zip.closeEntry();
                    entry(zip, "summary.json");
                } else writer.write("],\"summary\":");
                writer.write(result.toString());
                if (!csv) writer.write("}");
                writer.flush();
            } catch (JSONException e) {
                throw new IOException("Invalid telemetry");
            }
        }
    }
}
