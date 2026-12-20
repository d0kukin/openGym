package ch.duartesantos.opengym.ble;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

/** No Android runtime or wall-clock waits. Scheduled operations share the same simulated queue. */
public class HrmGattTest {
    private static final byte[] NO_CONTACT = {4, 75};
    private static final byte[] LEVEL = {87};

    private static final class Fake implements HrmGatt.Driver, HrmGatt.Listener {
        final HrmGatt client = new HrmGatt(this, this);
        final Map<Runnable, Long> tasks = new LinkedHashMap<>();
        final List<String> calls = new ArrayList<>();
        final List<Long> arrivals = new ArrayList<>();
        HrmGatt.Battery battery = HrmGatt.Battery.NONE;
        RuntimeException batteryError;
        boolean open, denied, off;
        boolean supported = true, acceptWrite = true;
        long now;
        int generation, measurements, levels, releases, failures;
        String failure, stopAt;
        Integer failureStatus;

        @Override public boolean enabled() {
            if (denied) throw new SecurityException();
            return !off;
        }

        @Override public boolean connect(HrmGatt owner, int epoch) {
            assertFalse(open);
            open = true;
            generation = epoch;
            calls.add("connect");
            return true;
        }

        @Override public boolean discover() { calls.add("discover"); return true; }
        @Override public boolean supportsHeartRate() { return supported; }
        @Override public boolean subscribe() { calls.add("write"); return acceptWrite; }

        @Override public HrmGatt.Battery requestBattery() {
            calls.add("battery");
            if (batteryError != null) throw batteryError;
            return battery;
        }

        @Override public void release() {
            if (open) releases++;
            open = false;
        }

        @Override public void later(Runnable task, long delayMs) { tasks.put(task, now + delayMs); }
        @Override public void cancel(Runnable task) { tasks.remove(task); }
        @Override public long elapsedMs() { return now; }

        void advance(long duration) {
            long end = now + duration;
            while (!tasks.isEmpty()) {
                Map.Entry<Runnable, Long> next = tasks.entrySet().stream().min(Map.Entry.comparingByValue()).get();
                if (next.getValue() > end) break;
                now = tasks.remove(next.getKey());
                next.getKey().run();
            }
            now = end;
        }

        @Override public void onState(String event, int epoch, Integer status) {
            calls.add(event);
            if (event.equals(stopAt)) client.close();
        }

        @Override public void onMeasurement(byte[] data, int epoch, long elapsedNs, long utcMs) {
            assertEquals(generation, epoch);
            assertArrayEquals(NO_CONTACT, data);
            assertEquals(elapsedNs + 43, utcMs);
            arrivals.add(elapsedNs);
            measurements++;
            if ("measurement".equals(stopAt)) client.close();
        }

        @Override public void onBattery(byte[] data, int epoch, long elapsedNs, long utcMs) {
            assertEquals(generation, epoch);
            assertArrayEquals(LEVEL, data);
            levels++;
        }

        @Override public void onFailure(String message, int epoch, Integer status) {
            assertFalse(open);
            assertTrue(tasks.isEmpty());
            failure = message;
            failureStatus = status;
            failures++;
        }

        void requestSubscription() {
            client.connected(generation);
            client.discovered(generation, 0);
        }

        void subscribeHeart() {
            requestSubscription();
            client.descriptorWritten(generation, true, 0);
        }
    }

    private final Fake sensor = new Fake();
    private final HrmGatt client = sensor.client;

    @Test public void onlySuccessfulHeartDescriptorStartsDeliveryAndBattery() {
        client.start();
        client.start();
        client.connected(1);
        client.connected(1);
        client.descriptorWritten(1, true, 0);
        client.measurement(1, NO_CONTACT, 25, 68); // No subscription request yet.
        client.discovered(1, 0);
        client.discovered(1, 0);
        client.descriptorWritten(1, false, 0);
        assertEquals(0, sensor.measurements);
        assertEquals(Arrays.asList("connecting", "connect", "discover", "subscribing", "write"), sensor.calls);
        client.descriptorWritten(1, true, 0);
        client.descriptorWritten(1, true, 0);
        assertEquals(Arrays.asList("subscribed", "battery"), sensor.calls.subList(5, sensor.calls.size()));
        client.measurement(1, NO_CONTACT, 25, 68);
        client.measurement(1, NO_CONTACT, 25, 68);
        sensor.advance(10_000); // A short gap must not tear down the link.
        assertEquals(2, sensor.measurements);
        assertEquals(0, sensor.releases);
    }

    @Test public void immediateNotificationsWaitForHeartAckAndKeepOrderAndBothClocks() {
        client.start();
        sensor.requestSubscription();
        HrmGatt.PacketQueue queue = client.new PacketQueue(1);
        byte[] mutable = NO_CONTACT.clone();
        queue.post(mutable, b -> client.measurement(1, b, 20, 63));
        queue.post(mutable, b -> client.measurement(1, b, 21, 64));
        mutable[1] = 0;
        sensor.advance(1);
        client.descriptorWritten(1, false, 0);
        assertEquals(0, sensor.measurements);
        assertFalse(sensor.calls.contains("battery"));
        client.descriptorWritten(1, true, 0);
        client.descriptorWritten(1, true, 0);
        client.measurement(1, NO_CONTACT, 25, 68);
        assertEquals(Arrays.asList(20L, 21L, 25L), sensor.arrivals);
    }

    @Test public void failedOrTimedOutSubscriptionDiscardsEarlyNotificationsAcrossGenerations() {
        for (boolean timeout : new boolean[]{false, true}) {
            Fake f = new Fake();
            f.client.start();
            f.requestSubscription();
            f.client.measurement(1, NO_CONTACT, 20, 63);
            if (timeout) f.advance(10_000);
            else f.client.descriptorWritten(1, true, 3);
            f.advance(1100);
            f.requestSubscription();
            f.client.measurement(1, NO_CONTACT, 21, 64);
            f.client.descriptorWritten(1, true, 0);
            f.client.measurement(2, NO_CONTACT, 25, 68);
            f.client.descriptorWritten(2, true, 0);
            assertEquals(Arrays.asList(25L), f.arrivals);
        }
    }

    @Test public void stopWhileDrainingEarlyNotificationsCancelsRemainingWork() {
        sensor.stopAt = "measurement";
        client.start();
        sensor.requestSubscription();
        client.measurement(1, NO_CONTACT, 20, 63);
        client.measurement(1, NO_CONTACT, 25, 68);
        client.descriptorWritten(1, true, 0);
        assertEquals(Arrays.asList(20L), sensor.arrivals);
        assertFalse(sensor.calls.contains("battery"));
        assertTrue(sensor.tasks.isEmpty());
    }

    @Test public void subscriptionBufferIsBoundedAndOverflowIsVisible() {
        client.start();
        sensor.requestSubscription();
        for (int i = 0; i < HrmGatt.MAX_PENDING; i++) client.measurement(1, NO_CONTACT, 25, 68);
        assertTrue(sensor.open);
        client.measurement(1, NO_CONTACT, 25, 68);
        client.descriptorWritten(1, true, 0);
        assertEquals(1, sensor.failures);
        assertTrue(sensor.failure.contains("переполнена"));
        assertEquals(0, sensor.measurements);
    }

    @Test public void stopDuringDiscoveryAndBackoffWinsOverQueuedWork() {
        for (boolean backoff : new boolean[]{false, true}) {
            Fake f = new Fake();
            f.client.start();
            f.client.connected(1);
            if (backoff) f.client.lost(1, 133);
            List<Runnable> stale = new ArrayList<>(f.tasks.keySet());
            f.client.close();
            f.client.close();
            f.client.start();
            f.subscribeHeart();
            for (Runnable task : stale) task.run();
            assertTrue(f.tasks.isEmpty());
            assertEquals(1, f.releases);
            assertEquals(1, f.generation);
            assertFalse(f.calls.contains("write"));
            assertEquals(0, f.failures);
        }
    }

    @Test public void stoppingFromStateListenerDoesNotStartAnotherOperation() {
        for (String state : Arrays.asList("connecting", "subscribing", "subscribed", "disconnect", "reconnecting")) {
            Fake f = new Fake();
            f.stopAt = state;
            f.client.start();
            f.subscribeHeart();
            f.client.lost(1, 133);
            assertEquals(state, f.calls.get(f.calls.size() - 1));
            assertFalse(f.open);
            assertTrue(f.tasks.isEmpty());
        }
    }

    @Test public void previousGenerationCannotAdvanceOrInterruptNextConnection() {
        client.start();
        List<Runnable> oldTimers = new ArrayList<>(sensor.tasks.keySet());
        sensor.subscribeHeart();
        client.lost(1, 133);
        client.lost(1, 0);
        sensor.advance(1100);
        assertEquals(2, sensor.generation);
        client.connected(1);
        client.discovered(1, 0);
        client.descriptorWritten(1, true, 0);
        client.measurement(2, NO_CONTACT, 25, 68);
        sensor.subscribeHeart();
        for (Runnable old : oldTimers) old.run();
        client.lost(1, 133);
        client.measurement(1, NO_CONTACT, 25, 68);
        client.measurement(2, NO_CONTACT, 25, 68);
        assertEquals(1, sensor.measurements);
        assertEquals(1, sensor.releases);
        assertTrue(sensor.open);
    }

    @Test public void eachSetupOperationHasItsOwnTimeout() {
        client.start();
        sensor.advance(20_000);
        assertEquals(1, sensor.releases);
        sensor.advance(1100);
        client.connected(2);
        sensor.advance(10_000);
        assertEquals(2, sensor.releases);
        sensor.advance(2100);
        client.connected(3);
        client.discovered(3, 0);
        sensor.advance(10_000);
        client.descriptorWritten(3, true, 0);
        assertEquals(3, sensor.releases);
        assertFalse(sensor.calls.contains("subscribed"));
        assertEquals(0, sensor.failures);
    }

    @Test public void rejectedCccdAndFailedWritesConsumeFiniteRetryBudget() {
        sensor.acceptWrite = false;
        client.start();
        sensor.subscribeHeart();
        sensor.acceptWrite = true;
        int epoch = 1;
        for (int seconds : new int[]{1, 2, 4, 8, 16, 30}) {
            sensor.advance(seconds * 1000L - 101);
            assertEquals(epoch, sensor.generation);
            sensor.advance(201);
            assertEquals(++epoch, sensor.generation);
            client.connected(epoch);
            client.discovered(epoch, 0);
            client.descriptorWritten(epoch, true, 3);
        }
        assertEquals(7, sensor.releases);
        assertEquals(1, sensor.failures);
        assertEquals(Integer.valueOf(3), sensor.failureStatus);
        assertFalse(sensor.calls.contains("battery"));
    }

    @Test public void stableSubscriptionResetsBackoff() {
        client.start();
        client.lost(1, 8);
        sensor.advance(1100);
        sensor.subscribeHeart();
        client.measurement(2, NO_CONTACT, 25, 68);
        for (int i = 0; i < 30; i++) {
            sensor.advance(1000);
            client.measurement(2, NO_CONTACT, 25, 68);
        }
        client.lost(2, 8);
        sensor.advance(1100);
        assertEquals(3, sensor.generation);
    }

    @Test public void silentConnectionReopensAndStaleHeartbeatsCannotHideSilence() {
        client.start();
        sensor.subscribeHeart();
        client.measurement(1, NO_CONTACT, 25, 68);
        sensor.advance(24_999);
        assertTrue(sensor.open);
        sensor.advance(1);
        assertFalse(sensor.open);
        sensor.advance(1100);
        sensor.subscribeHeart();
        assertEquals(2, sensor.generation);
        client.measurement(1, NO_CONTACT, 25, 68);
        client.measurement(2, NO_CONTACT, 25, 68);
        assertEquals(2, sensor.measurements);
        assertEquals(0, sensor.failures);
    }

    @Test public void singlePacketPerConnectionDoesNotResetTheRetryLimit() {
        client.start();
        for (int i = 1; i <= 7; i++) {
            sensor.subscribeHeart();
            client.measurement(i, NO_CONTACT, 25, 68);
            while (sensor.generation == i && sensor.failures == 0 && sensor.now < 400_000) sensor.advance(100);
        }
        assertEquals(7, sensor.generation);
        assertEquals(7, sensor.releases);
        assertEquals(1, sensor.failures);
    }

    @Test public void incompatibleSensorFailsWithoutRetries() {
        sensor.supported = false;
        client.start();
        sensor.subscribeHeart();
        assertEquals(1, sensor.failures);
        assertFalse(sensor.calls.contains("write"));
        assertFalse(sensor.calls.contains("reconnecting"));
    }

    @Test public void radioDisabledAndPermissionRevokedStopEvenWithoutDisconnect() {
        client.start();
        sensor.subscribeHeart();
        sensor.off = true;
        sensor.advance(5000);
        assertEquals(1, sensor.failures);
        assertTrue(sensor.failure.contains("Bluetooth"));
        Fake f = new Fake();
        f.client.start();
        f.client.lost(1, 133);
        f.denied = true;
        f.advance(1100);
        assertEquals(1, f.failures);
        assertTrue(f.failure.contains("доступ"));
        assertEquals(1, f.generation);
    }

    @Test public void optionalBatteryReadIsOneShotAndNeverDelaysPulse() {
        sensor.battery = HrmGatt.Battery.READING;
        client.start();
        sensor.subscribeHeart();
        client.measurement(1, NO_CONTACT, 25, 68);
        client.battery(1, false, 0, LEVEL, 25, 68);
        assertEquals(1, sensor.measurements);
        assertEquals(0, sensor.levels);
        client.battery(1, true, 0, LEVEL, 25, 68);
        client.battery(1, true, 0, LEVEL, 25, 68);
        assertEquals(1, sensor.levels);
    }

    @Test public void notificationOnlyBatteryRequiresItsOwnCccd() {
        sensor.battery = HrmGatt.Battery.SUBSCRIBING;
        client.start();
        sensor.subscribeHeart();
        client.battery(1, false, 0, LEVEL, 25, 68);
        assertEquals(0, sensor.levels);
        client.descriptorWritten(1, false, 0);
        client.measurement(1, NO_CONTACT, 25, 68);
        sensor.advance(20_000);
        client.battery(1, false, 0, LEVEL, 25, 68);
        client.battery(1, false, 0, LEVEL, 25, 68);
        assertEquals(2, sensor.levels);
    }

    private static void checkBatteryFailure(HrmGatt.Battery mode, RuntimeException error, boolean rejectCccd) {
        Fake f = new Fake();
        f.battery = mode;
        f.batteryError = error;
        f.client.start();
        f.subscribeHeart();
        if (rejectCccd) f.client.descriptorWritten(1, false, 3);
        f.advance(10_000);
        f.client.descriptorWritten(1, false, 0);
        f.client.battery(1, true, 0, LEVEL, 25, 68);
        f.client.battery(1, false, 0, LEVEL, 25, 68);
        f.client.measurement(1, NO_CONTACT, 25, 68);
        assertEquals(0, f.levels);
        assertEquals(1, f.measurements);
        assertEquals(0, f.releases);
    }

    @Test public void lateOrFailedBatteryOperationsDoNotEndHeartStream() {
        checkBatteryFailure(HrmGatt.Battery.READING, null, false);
        checkBatteryFailure(HrmGatt.Battery.SUBSCRIBING, null, false);
        checkBatteryFailure(HrmGatt.Battery.SUBSCRIBING, null, true);
        checkBatteryFailure(HrmGatt.Battery.SUBSCRIBING, new IllegalStateException(), false);
        checkBatteryFailure(HrmGatt.Battery.READING, new SecurityException(), false);
    }

    @Test public void aBatteryValueCannotHideAnAbsentFirstMeasurementAfterReconnect() {
        sensor.battery = HrmGatt.Battery.READING;
        client.start();
        sensor.subscribeHeart();
        client.measurement(1, NO_CONTACT, 25, 68);
        client.lost(1, 0);
        sensor.advance(1100);
        sensor.subscribeHeart();
        client.battery(2, true, 0, LEVEL, 25, 68);
        sensor.advance(19_999);
        assertTrue(sensor.open);
        sensor.advance(5000);
        assertEquals(1, sensor.failures);
        assertTrue(sensor.failure.contains("измерения"));
    }

    @Test public void boundedInputCopiesValuesAndDrainsThenStopsOnlyOnce() {
        client.start();
        sensor.subscribeHeart();
        HrmGatt.PacketQueue queue = client.new PacketQueue(1);
        byte[] mutable = NO_CONTACT.clone();
        for (int i = 0; i < HrmGatt.MAX_PENDING * 3; i++)
            queue.post(mutable, bytes -> client.measurement(1, bytes, 25, 68));
        mutable[1] = 0;
        assertEquals(HrmGatt.MAX_PENDING + 2, sensor.tasks.size()); // Packets, overflow, radio check.
        sensor.advance(0);
        assertEquals(HrmGatt.MAX_PENDING, sensor.measurements);
        assertEquals(1, sensor.failures);
        assertTrue(sensor.failure.contains("переполнена"));
    }

    @Test public void queueCapacityIsReusedAndOldOverflowDoesNotStopANewGeneration() {
        client.start();
        sensor.subscribeHeart();
        HrmGatt.PacketQueue queue = client.new PacketQueue(1);
        for (int i = 0; i < HrmGatt.MAX_PENDING * 2; i++) {
            queue.post(NO_CONTACT, bytes -> client.measurement(1, bytes, 25, 68));
            sensor.advance(0);
        }
        assertEquals(HrmGatt.MAX_PENDING * 2, sensor.measurements);
        client.lost(1, 0);
        sensor.advance(1100);
        sensor.subscribeHeart();
        for (int i = 0; i <= HrmGatt.MAX_PENDING; i++)
            queue.post(NO_CONTACT, bytes -> client.measurement(1, bytes, 25, 68));
        sensor.advance(0);
        assertTrue(sensor.open);
        assertEquals(0, sensor.failures);
        assertEquals(HrmGatt.MAX_PENDING * 2, sensor.measurements);
    }
}
