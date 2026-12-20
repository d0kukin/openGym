package ch.duartesantos.opengym.ble;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.Handler;
import java.util.ArrayDeque;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** One selected sensor, one session. All transitions and listener calls run on the service handler. */
final class HrmGatt {
    interface Listener {
        void onState(String state, int generation, Integer status);
        void onMeasurement(byte[] data, int generation, long elapsedNs, long utcMs);
        void onBattery(byte[] data, int generation, long elapsedNs, long utcMs);
        void onFailure(String message, int generation, Integer status);
    }

    enum Battery { NONE, READING, SUBSCRIBING, NOTIFY }
    interface Driver {
        boolean enabled();
        boolean connect(HrmGatt client, int generation);
        boolean discover();
        boolean supportsHeartRate();
        boolean subscribe();
        Battery requestBattery();
        void release();
        void later(Runnable task, long delayMs);
        void cancel(Runnable task);
        long elapsedMs();
    }

    private enum Phase { NEW, CONNECTING, DISCOVERING, SUBSCRIBING, SUBSCRIBED, WAITING, CLOSED }
    private static final int[] RETRY_SECONDS = {1, 2, 4, 8, 16, 30};
    private static final int STABLE_MS = 30_000;
    private static final int OPERATION_MS = 10_000;
    private static final int FIRST_MEASUREMENT_MS = 20_000;
    private static final int SILENT_MS = 25_000;
    private static final int RADIO_CHECK_MS = 5_000;
    static final int MAX_PENDING = 128;
    private static final String OVERFLOW = "Очередь записи переполнена. Часть данных потеряна. Подключите датчик заново.";
    private static final String PERMISSION = "Разрешите доступ к устройствам поблизости и подключите датчик заново.";

    private final Driver driver;
    private final Listener listener;
    private final ArrayDeque<Runnable> beforeAck = new ArrayDeque<>();
    private final Runnable checkRadio = this::checkRadio;
    private Phase phase = Phase.NEW;
    private Battery battery = Battery.NONE;
    private int generation, retries;
    private long subscribedAt, lastPacketAt, continuousSince;
    private Runnable timer;

    HrmGatt(Context context, Handler handler, BluetoothDevice device, Listener listener) {
        this(new HrmGattAndroid(context, handler, device), listener);
    }

    HrmGatt(Driver driver, Listener listener) {
        this.driver = driver;
        this.listener = listener;
    }

    void start() {
        if (phase != Phase.NEW) return;
        driver.later(checkRadio, RADIO_CHECK_MS);
        connect();
    }

    void close() {
        if (phase == Phase.CLOSED) return;
        phase = Phase.CLOSED;
        driver.cancel(checkRadio);
        releaseConnection();
    }

    private void releaseConnection() {
        beforeAck.clear();
        cancelTimer();
        driver.release();
    }

    private void fail(String message, Integer status) {
        close();
        listener.onFailure(message, generation, status);
    }

    // A disabled radio or revoked permission need user action even if Android sends no disconnect.
    private void checkRadio() {
        if (!available()) return;
        if (phase == Phase.SUBSCRIBED) {
            long now = driver.elapsedMs();
            if (lastPacketAt < 0 && now - subscribedAt >= FIRST_MEASUREMENT_MS) {
                fail("Датчик не передал ни одного измерения. Проверьте ремень и подключите датчик заново.", null);
                return;
            }
            // A peripheral can stop notifying while Android still reports an open connection.
            if (lastPacketAt >= 0 && now - lastPacketAt >= SILENT_MS) lost(generation, null);
        }
        if (phase != Phase.CLOSED) driver.later(checkRadio, RADIO_CHECK_MS);
    }

    private boolean available() {
        if (phase == Phase.CLOSED) return false;
        try {
            if (driver.enabled()) return true;
        } catch (SecurityException denied) {
            fail(PERMISSION, null);
            return false;
        } catch (RuntimeException unavailable) {
            fail("Не удалось проверить Bluetooth. Повторите подключение.", null);
            return false;
        }
        fail("Включите Bluetooth и подключите датчик заново.", null);
        return false;
    }

    // Only one operation can be in flight. A canceled timeout cannot advance its replacement.
    private void cancelTimer() {
        if (timer != null) driver.cancel(timer);
        timer = null;
    }

    private void after(long delayMs, Runnable action) {
        cancelTimer();
        timer = new Runnable() {
            @Override public void run() {
                if (timer != this) return;
                timer = null;
                action.run();
            }
        };
        driver.later(timer, delayMs);
    }

    private void begin(BooleanSupplier operation, int timeoutMs) {
        if (phase == Phase.CLOSED) return; // Listener may have stopped the session.
        boolean started;
        try {
            started = operation.getAsBoolean();
        } catch (SecurityException denied) {
            fail(PERMISSION, null);
            return;
        } catch (RuntimeException unavailable) {
            started = false;
        }
        if (started) after(timeoutMs, () -> lost(generation, null));
        else lost(generation, null);
    }

    private void connect() {
        generation++;
        phase = Phase.CONNECTING;
        if (!available()) return;
        listener.onState("connecting", generation, null);
        begin(() -> driver.connect(this, generation), 20_000);
    }

    void lost(int epoch, Integer status) {
        if (epoch != generation || phase == Phase.CLOSED || phase == Phase.WAITING) return;
        phase = Phase.WAITING;
        releaseConnection();
        listener.onState("disconnect", generation, status);
        if (!available()) return;
        if (retries == RETRY_SECONDS.length) {
            fail("Связь с датчиком потеряна. Проверьте датчик и подключите его заново.", status);
            return;
        }
        long delay = RETRY_SECONDS[retries++] * 1_000L + ThreadLocalRandom.current().nextInt(-100, 101);
        after(delay, this::connect);
        listener.onState("reconnecting", generation, status);
    }

    void connected(int epoch) {
        if (epoch != generation || phase != Phase.CONNECTING) return;
        phase = Phase.DISCOVERING;
        begin(driver::discover, OPERATION_MS);
    }

    void discovered(int epoch, int status) {
        if (epoch != generation || phase != Phase.DISCOVERING) return;
        if (status != 0) {
            lost(epoch, status);
            return;
        }
        boolean supported;
        try {
            supported = driver.supportsHeartRate();
        } catch (RuntimeException unavailable) {
            lost(epoch, null);
            return;
        }
        if (!supported) {
            fail("Устройство не поддерживает уведомления о пульсе. Выберите другой датчик.", null);
            return;
        }
        phase = Phase.SUBSCRIBING;
        listener.onState("subscribing", generation, null);
        begin(driver::subscribe, OPERATION_MS);
    }

    void descriptorWritten(int epoch, boolean heart, int status) {
        if (epoch != generation) return;
        if (!heart) {
            if (phase == Phase.SUBSCRIBED && battery == Battery.SUBSCRIBING) {
                cancelTimer();
                battery = status == 0 ? Battery.NOTIFY : Battery.NONE;
            }
            return;
        }
        if (phase != Phase.SUBSCRIBING) return;
        if (status != 0) {
            lost(epoch, status);
            return;
        }
        cancelTimer();
        phase = Phase.SUBSCRIBED;
        subscribedAt = driver.elapsedMs();
        lastPacketAt = -1;
        listener.onState("subscribed", generation, status);
        while (!beforeAck.isEmpty()) beforeAck.removeFirst().run();
        if (phase != Phase.SUBSCRIBED) return;
        // Battery is optional. Never gate heart-rate events on its completion.
        try {
            battery = driver.requestBattery();
        } catch (RuntimeException unavailable) {
            battery = Battery.NONE;
            available(); // A protected battery characteristic alone must not stop heart-rate data.
        }
        if (battery != Battery.NONE) after(OPERATION_MS, () -> battery = Battery.NONE);
    }

    // One queue per connection. Binder threads only copy and enqueue. The service drains accepted
    // packets before reporting a gap, and no new packets can be added after the first overflow.
    final class PacketQueue {
        private final int epoch;
        private int pending;
        private boolean full;

        PacketQueue(int epoch) { this.epoch = epoch; }

        synchronized void post(byte[] bytes, Consumer<byte[]> delivery) {
            if (full) return;
            if (pending == MAX_PENDING) {
                full = true;
                driver.later(() -> {
                    if (epoch == generation && phase != Phase.CLOSED && phase != Phase.WAITING)
                        fail(OVERFLOW, null);
                }, 0);
                return;
            }
            byte[] copy = bytes == null ? new byte[0] : bytes.clone();
            pending++;
            driver.later(() -> {
                synchronized (this) { pending--; }
                delivery.accept(copy);
            }, 0);
        }
    }

    void measurement(int epoch, byte[] data, long elapsedNs, long utcMs) {
        if (epoch != generation) return;
        // Some sensors notify immediately, before Android delivers the CCCD write result.
        // PacketQueue already copied the value. Keep the arrival clocks, even across a delayed ACK.
        if (phase == Phase.SUBSCRIBING) {
            if (beforeAck.size() == MAX_PENDING) fail(OVERFLOW, null);
            else beforeAck.addLast(() -> deliver(data, elapsedNs, utcMs));
        } else if (phase == Phase.SUBSCRIBED) {
            deliver(data, elapsedNs, utcMs);
        }
    }

    private void deliver(byte[] data, long elapsedNs, long utcMs) {
        long now = driver.elapsedMs();
        if (lastPacketAt < 0 || now - lastPacketAt > RADIO_CHECK_MS) continuousSince = now;
        lastPacketAt = now;
        if (now - continuousSince >= STABLE_MS) retries = 0;
        listener.onMeasurement(data, generation, elapsedNs, utcMs);
    }

    void battery(int epoch, boolean read, int status, byte[] data, long elapsedNs, long utcMs) {
        if (epoch != generation || phase != Phase.SUBSCRIBED) return;
        if (read) {
            if (battery != Battery.READING) return;
            cancelTimer();
            battery = Battery.NONE;
        } else if (battery != Battery.NOTIFY) return;
        if (status == 0) listener.onBattery(data, epoch, elapsedNs, utcMs);
    }
}
