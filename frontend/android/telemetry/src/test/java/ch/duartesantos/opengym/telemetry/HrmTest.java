package ch.duartesantos.opengym.telemetry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

public class HrmTest {
    private final JSONObject data;
    private final Map<String, Hrm.Packet> samples = new HashMap<>();

    public HrmTest() throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/ble-fixtures.json")) {
            assertNotNull(in);
            data = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertTrue(data.getBoolean("synthetic"));
        for (Object item : data.getJSONArray("measurement")) {
            JSONObject fixture = (JSONObject) item;
            samples.put(fixture.getString("id"), Hrm.parse(bytes(fixture)));
        }
    }

    private static byte[] bytes(JSONObject fixture) {
        String hex = fixture.getString("hex").replace(" ", "");
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) Integer.parseInt(hex, 2*i, 2*i + 2, 16);
        return bytes;
    }

    @Test public void allPacketsAndTheirPrefixes() {
        for (Object item : data.getJSONArray("measurement")) {
            JSONObject fixture = (JSONObject) item;
            Hrm.Packet actual = samples.get(fixture.getString("id"));
            assertNull(actual.error);
            assertEquals(fixture.getInt("bpm"), (int) actual.bpm);
            assertEquals(fixture.isNull("contact") ? null : fixture.get("contact"), actual.contact);
            assertEquals(fixture.opt("energyKj"), actual.energyKj);
            assertEquals(fixture.getJSONArray("rr").toList(), new JSONArray(actual.rr).toList());

            byte[] raw = bytes(fixture);
            for (int end = 0; end < raw.length; end++) {
                Hrm.Packet prefix = Hrm.parse(Arrays.copyOf(raw, end));
                // A complete shorter RR list is itself a legal notification.
                int remaining = raw.length - end;
                if (remaining % 2 == 0 && remaining / 2 < actual.rr.length) {
                    assertNull(prefix.error);
                    assertArrayEquals(Arrays.copyOf(actual.rr, actual.rr.length - remaining/2), prefix.rr);
                } else {
                    assertInvalid(prefix);
                }
            }
            raw[0] |= (byte) 0xe0;
            Hrm.Packet reserved = Hrm.parse(raw);
            assertEquals(raw[0] & 255, (int) reserved.flags);
            assertEquals(actual.bpm, reserved.bpm);
            assertArrayEquals(actual.rr, reserved.rr);
        }
        assertNull(samples.get("zero-is-raw").validBpm());
        assertNull(samples.get("lost-with-rr").validBpm());
        assertEquals(Integer.valueOf(72), samples.get("bpm-only").validBpm());
    }

    private static void assertInvalid(Hrm.Packet actual) {
        assertNotNull(actual.error);
        assertNull(actual.bpm);
        assertNull(actual.contact);
        assertNull(actual.energyKj);
        assertNull(actual.validBpm());
        assertEquals(0, actual.rr.length);
    }

    @Test public void malformedAndBattery() {
        for (Object item : data.getJSONArray("malformedMeasurement")) {
            JSONObject fixture = (JSONObject) item;
            Hrm.Packet actual = Hrm.parse(bytes(fixture));
            assertEquals(fixture.getString("error"), actual.error);
            assertInvalid(actual);
        }
        for (Object item : data.getJSONArray("battery")) {
            JSONObject fixture = (JSONObject) item;
            assertEquals(fixture.opt("error"), Hrm.batteryError(bytes(fixture)));
            assertEquals(fixture.opt("percent"), Hrm.battery(bytes(fixture)));
        }
    }

    @Test public void arbitraryBytesCannotYieldPartialReadings() {
        Random rng = new Random(37);
        assertInvalid(Hrm.parse(null));
        assertNull(Hrm.battery(null));
        for (int i = 0; i < 10_000; i++) {
            byte[] raw = new byte[rng.nextInt(514)];
            rng.nextBytes(raw);
            Hrm.Packet packet = Hrm.parse(raw);
            if (packet.error != null) {
                assertInvalid(packet);
            } else {
                assertEquals(raw.length, 2 + (packet.flags & 1) + (packet.energyKj == null ? 0 : 2)
                        + packet.rr.length * 2);
                for (int ticks : packet.rr) assertTrue(ticks >= 0 && ticks <= 65535);
            }
        }
    }

    private final List<Signals.Interval> rows = new ArrayList<>();

    private Signals replay(JSONArray events) throws IOException {
        rows.clear();
        Signals signals = new Signals(rows::add);
        long ns = 0;
        for (int seq = 0; seq < events.length(); seq++) {
            JSONObject event = events.getJSONObject(seq);
            ns = event.getLong("t") * 1_000_000L;
            if (event.has("measurement")) {
                signals.measurement(seq, ns, 0, samples.get(event.getString("measurement")));
            } else if (event.has("subscribed")) {
                signals.mark(seq, ns, event.getBoolean("subscribed") ? "subscribed" : "disconnect", null, null);
            } else if (event.has("stop")) {
                signals.mark(seq, ns, "stop", null, null);
            } else {
                assertTrue(event.has("batteryHex"));
            }
        }
        signals.finish(ns);
        return signals;
    }

    @Test public void contactRestorationExcludesTheFirstSuspectInterval() throws IOException {
        JSONArray events = data.getJSONArray("replay");
        JSONObject expected = data.getJSONObject("replayExpected");
        Signals signals = replay(events);
        assertEquals(expected.getInt("events"), events.length());
        assertEquals(expected.getInt("measurements"), signals.packets);
        assertEquals(expected.getInt("rawRr"), rows.size());
        assertEquals(expected.getInt("contactLostRr"), rows.stream().filter(r -> "no_contact".equals(r.excluded)).count());
        assertEquals("reacquired", rows.get(4).excluded);
        assertEquals(2, signals.segments);
        assertEquals(2, signals.adjacentPairs);
        List<Integer> byContact = new ArrayList<>();
        int count = 0;
        for (Signals.Interval row : rows) {
            if ("no_contact".equals(row.excluded)) {
                if (count > 0) byContact.add(count);
                count = 0;
            } else count++;
        }
        byContact.add(count);
        assertEquals(expected.getJSONArray("contactOnlySegments").toList(), byContact);
    }

    @Test public void delayedDeliveryStopSubscriptionAndOutlier() throws IOException {
        for (Object item : data.getJSONArray("deliveryCases")) {
            JSONObject fixture = (JSONObject) item;
            Signals signals = replay(fixture.getJSONArray("events"));
            JSONObject expected = fixture.getJSONObject("expected");
            assertEquals(expected.getInt("rawRr"), rows.size());
            assertEquals(expected.getInt("adjacentPairs"), signals.adjacentPairs);
            int[] sizes = new int[signals.segments];
            List<Integer> outliers = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                Signals.Interval rr = rows.get(i);
                if (rr.segment != null) sizes[rr.segment - 1]++;
                if ("outlier".equals(rr.excluded)) outliers.add(i);
                if (expected.has("relativeBeatEndsMs")) {
                    assertEquals(expected.getJSONArray("relativeBeatEndsMs").getDouble(i), rr.endMs, 0);
                    assertEquals(1, signals.delayedPairs);
                }
            }
            assertEquals(expected.getJSONArray("segments").toList(), new JSONArray(sizes).toList());
            if (expected.has("candidateIndices")) {
                assertEquals(expected.getJSONArray("candidateIndices").toList(), outliers);
            }
        }
    }

    @Test public void steadyClockDriftDoesNotAlterTicksOrCreateAGap() throws IOException {
        JSONObject clock = data.getJSONObject("clockSimulation");
        JSONObject expected = clock.getJSONObject("expected");
        JSONArray events = new JSONArray();
        long elapsedMs = 0;
        for (int i = 0; i < clock.getInt("packetCount"); i++) {
            elapsedMs = i * clock.getLong("arrivalStepMs");
            events.put(new JSONObject().put("t", elapsedMs).put("measurement", clock.getString("measurement")));
        }
        Signals signals = replay(events);
        double rrAfterFirst = rows.get(rows.size() - 1).endMs;
        assertEquals(expected.getLong("elapsedMs"), elapsedMs);
        assertEquals(expected.getLong("rrAfterFirstMs"), rrAfterFirst, 0);
        assertEquals(expected.getLong("residualMs"), elapsedMs - rrAfterFirst, 0);
        assertEquals(expected.getInt("rawRr"), rows.size());
        assertEquals(expected.getJSONArray("segments").getInt(0), signals.longest.intervals);
        assertEquals(1, signals.segments);
        assertEquals(0, signals.longest.rmssdMs(), 0);
    }

    @Test public void exactMathAndStrict50msBoundary() {
        JSONObject fixture = data.getJSONObject("mathOnly");
        Hrv shortRun = new Hrv();
        for (Object n : fixture.getJSONArray("nnTicks")) shortRun.add(0, 0, Hrm.ms((int) n));
        assertEquals(fixture.getDouble("rmssdMs"), shortRun.rmssd(), 1e-6);
        assertEquals(fixture.getDouble("sampleSdnnMs"), shortRun.sdnn(), 1e-6);
        assertEquals(fixture.getDouble("pnn50Percent"), shortRun.pnn50(), 1e-6);
        assertNull(shortRun.rmssdMs());
        assertEquals("too_short", shortRun.reason());
        Hrv threshold = new Hrv();
        for (Object n : fixture.getJSONArray("strictThresholdMs")) threshold.add(0, 0, (int) n);
        assertEquals(fixture.getDouble("strictPnn50Percent"), threshold.pnn50(), 0);
    }
}
