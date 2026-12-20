package ch.duartesantos.opengym.telemetry;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.os.SystemClock;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Uses a fresh synthetic database even when the application already has a real recording. */
@RunWith(AndroidJUnit4.class)
public class TelemetryStoreTest {
    private static final byte[] PAIR = {0x16, 120, 0, 2, 0, 2};
    private static final String OWNER = "private-owner";
    private static final String ID = "private-id";
    private static final long UTC = 1234567890123L;
    private Context context;
    private File file;
    private TelemetryStore db;

    @Before public void openIsolatedDatabase() {
        context = ApplicationProvider.getApplicationContext();
        file = new File(context.getNoBackupFilesDir(), "test-" + UUID.randomUUID() + ".db");
        db = new TelemetryStore(context, file.getName());
        assertEquals(file.getAbsolutePath(), db.getWritableDatabase().getPath());
    }

    @After public void removeIsolatedDatabase() {
        db.close();
        SQLiteDatabase.deleteDatabase(file);
    }

    private byte[] export(String id, String format, boolean utc) throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        db.export(id, stream, format, utc);
        return stream.toByteArray();
    }

    private JSONObject json(String id, boolean utc) throws Exception {
        return new JSONObject(new String(export(id, "json", utc), StandardCharsets.UTF_8));
    }

    private static Map<String, String> unpack(byte[] archive) throws IOException {
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            ZipEntry entry;
            byte[] buf = new byte[4096];
            while ((entry = zip.getNextEntry()) != null) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                int n;
                while ((n = zip.read(buf)) != -1) bytes.write(buf, 0, n);
                entries.put(entry.getName(), new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    @Test public void duplicateCommandsAndRepeatedPacketsHaveDifferentSemantics() throws Exception {
        db.start(ID, OWNER, "private-workout");
        db.start(ID, OWNER, "private-workout");
        long t = SystemClock.elapsedRealtimeNanos();
        assertEquals(0, db.list(OWNER).length());
        assertFalse(db.owns(ID, OWNER));
        db.mark(ID, "connecting", null, null, null, 1, t, UTC, 133);
        db.packet(ID, 1, t, UTC, PAIR);
        db.packet(ID, 1, t, UTC, PAIR);
        assertTrue(db.mark(ID, "set", "private-event", "private-set", "L", 1, t, UTC));
        assertFalse(db.mark(ID, "set", "private-event", "private-set", "L", 1, t, UTC));
        db.battery(ID, 1, t, UTC, new byte[] {42});
        db.packet(ID, 1, t, UTC, new byte[] {8, 10, 20});
        db.packet(ID, 1, t, UTC, new byte[] {4, 100});
        db.mark(ID, "note", null, null, "=private-formula", 1, t, UTC);
        db.stop(ID, "finish");
        db.stop(ID, "cancel");

        assertTrue(db.owns(ID, OWNER));
        assertFalse(db.owns(ID, "another-profile"));
        assertEquals(0, db.list("another-profile").length());
        JSONObject info = db.list(OWNER).getJSONObject(0);
        assertEquals("workout", info.getString("mode"));
        assertEquals("finish", info.getString("reason"));
        assertEquals(4, info.getInt("packets"));
        assertEquals(4, info.getInt("rrCount"));

        JSONObject archive = json(ID, false);
        assertFalse(archive.toString().contains("private-"));
        assertFalse(archive.toString().contains("utcMs"));
        assertFalse(archive.toString().contains("startedMs"));
        assertFalse(archive.toString().contains(Long.toString(UTC)));
        JSONObject summary = archive.getJSONObject("summary");
        assertEquals(1, summary.getInt("malformed"));
        assertEquals(1, summary.getInt("contactLostPackets"));
        assertEquals(3, summary.getInt("adjacentPairs"));
        assertEquals(1, summary.getJSONArray("hrr").length());
        assertEquals("L", summary.getJSONArray("hrr").getJSONObject(0).getString("side"));
        assertTrue(summary.getJSONObject("hrv").isNull("rmssdMs"));
        assertEquals(4, archive.getJSONArray("intervals").length());
        JSONArray events = archive.getJSONArray("events");
        assertEquals(10, events.length());
        for (int i = 0; i < events.length(); i++) assertEquals(i, events.getJSONObject(i).getLong("seq"));
        assertEquals(133, events.getJSONObject(1).getInt("status"));
        assertEquals("[512,512]", events.getJSONObject(2).getJSONArray("rr").toString());
        assertEquals(42, events.getJSONObject(5).getInt("batteryPercent"));
        assertEquals("short_energy", events.getJSONObject(6).getString("error"));
        assertTrue(events.getJSONObject(6).isNull("bpm"));
        assertEquals("no_contact", events.getJSONObject(7).getString("quality"));

        JSONObject explicit = json(ID, true);
        assertEquals(UTC, explicit.getJSONArray("events").getJSONObject(2).getLong("utcMs"));
        assertEquals(info.getLong("startedMs"), explicit.getJSONObject("summary").getLong("startedMs"));
        assertNotEquals(summary.getString("exportId"), explicit.getJSONObject("summary").getString("exportId"));

        Map<String, String> csv = unpack(export(ID, "zip", false));
        assertEquals(3, csv.size());
        assertFalse(csv.toString().contains("private-"));
        assertFalse(csv.toString().contains("utcMs"));
        assertEquals(11, csv.get("events.csv").split("\r\n").length);
        assertEquals(5, csv.get("intervals.csv").split("\r\n").length);
        assertTrue(csv.get("intervals.csv").contains("2,1,512,500"));
        assertEquals(4, new JSONObject(csv.get("summary.json")).getInt("rrCount"));
    }

    @Test public void exportJoinsRestToItsSetWithoutSendingIds() throws Exception {
        db.start(ID, OWNER, "private-workout");
        long t = SystemClock.elapsedRealtimeNanos();
        db.mark(ID, "set", null, "private-A", "L", 1, t, UTC);
        db.mark(ID, "rest_start", null, "private-A", "L", 1, t, UTC);
        db.mark(ID, "set", null, "private-B", null, 1, t, UTC);
        db.mark(ID, "rest_end", null, "private-A", "L", 1, t, UTC);
        db.mark(ID, "undo_set", null, "private-B", null, 1, t, UTC);
        db.stop(ID, "finish");
        JSONArray events = json(ID, false).getJSONArray("events");
        assertFalse(events.toString().contains("private-"));
        assertFalse(events.getJSONObject(0).has("setRef"));
        int[] expected = {1, 1, 2, 1, 2};
        for (int i = 0; i < expected.length; i++) assertEquals(expected[i], events.getJSONObject(i + 1).getInt("setRef"));
        String csv = unpack(export(ID, "csv", false)).get("events.csv");
        assertFalse(csv.contains("private-"));
        assertTrue(csv.contains("status,setRef,side"));
        assertTrue(csv.contains("rest_end,1,,1,L,"));
    }

    @Test public void rollbackAndProcessDeathKeepExactlyTheCommittedPackets() throws Exception {
        db.start(ID, OWNER, null);
        long t = SystemClock.elapsedRealtimeNanos();
        db.getWritableDatabase().execSQL("CREATE TRIGGER synthetic_failure BEFORE UPDATE OF packets ON sessions"
                + " BEGIN SELECT RAISE(ABORT, 'synthetic'); END");
        try {
            db.packet(ID, 1, t, UTC, PAIR);
            fail("The transaction should have failed");
        } catch (SQLiteException expected) {
            // The event insert precedes the failed counter update. Both must roll back.
        }
        db.getWritableDatabase().execSQL("DROP TRIGGER synthetic_failure");
        db.packet(ID, 1, t, UTC, PAIR);
        db.close();
        db = new TelemetryStore(context, file.getName());
        db.recover();
        db.recover();
        JSONObject info = db.list(OWNER).getJSONObject(0);
        assertEquals("test", info.getString("mode"));
        assertEquals("interrupted", info.getString("reason"));
        assertEquals(1, info.getInt("packets"));
        assertEquals(2, info.getInt("rrCount"));
        assertEquals(2, json(ID, false).getJSONArray("events").length());

        db.start("second", OWNER, null);
        db.stop(ID, "finish");
        assertFalse(db.owns("second", OWNER));
        db.stop("second", "notification");
        assertEquals("second", db.list(OWNER).getJSONObject(0).getString("id"));
        db.delete(ID);
        assertEquals(1, db.list(OWNER).length());
        db.start("third", "other", null);
        db.stop("third", "finish");
        db.deleteProfile(OWNER);
        assertEquals(0, db.list(OWNER).length());
        assertTrue(db.owns("third", "other"));
        try (Cursor c = db.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM events", null)) {
            assertTrue(c.moveToFirst());
            assertEquals(2, c.getInt(0));
        }
    }

    @Test public void failedDocumentWriteDoesNotMutateData() throws Exception {
        db.start(ID, OWNER, null);
        db.stop(ID, "manual");
        try {
            db.export(ID, new OutputStream() {
                @Override public void write(int b) throws IOException { throw new IOException("synthetic"); }
            }, "json", false);
            fail("The write should have failed");
        } catch (IOException expected) {
            assertEquals("synthetic", expected.getMessage());
        }
        assertEquals(0, db.summary(ID).getInt("rrCount"));
        assertEquals(2, json(ID, false).getJSONArray("events").length());
    }
}
