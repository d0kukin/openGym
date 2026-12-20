package ch.duartesantos.opengym.ble;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import java.util.UUID;

/** Android side of the serial GATT client. HrmGatt checks enabled() and handles revocation mid-call. */
@SuppressLint("MissingPermission")
final class HrmGattAndroid implements HrmGatt.Driver {
    private static final UUID HEART = uuid("180d"), MEASUREMENT = uuid("2a37");
    private static final UUID BATTERY = uuid("180f"), LEVEL = uuid("2a19");
    private static final UUID CCCD = uuid("2902");

    private final Context context;
    private final Handler handler;
    private final BluetoothDevice device;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic pulse, battery;

    HrmGattAndroid(Context context, Handler handler, BluetoothDevice device) {
        this.context = context;
        this.handler = handler;
        this.device = device;
    }

    private static UUID uuid(String code) {
        return UUID.fromString("0000" + code + "-0000-1000-8000-00805f9b34fb");
    }

    @Override public boolean enabled() {
        if (Build.VERSION.SDK_INT >= 31 && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) throw new SecurityException();
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        return adapter != null && adapter.isEnabled();
    }

    @Override public boolean connect(HrmGatt client, int generation) {
        gatt = device.connectGatt(context, false, new Events(client, generation), BluetoothDevice.TRANSPORT_LE);
        return gatt != null;
    }

    @Override public boolean discover() {
        return gatt.discoverServices();
    }

    private BluetoothGattCharacteristic find(UUID service, UUID characteristic) {
        BluetoothGattService remote = gatt.getService(service);
        return remote == null ? null : remote.getCharacteristic(characteristic);
    }

    // Match the discovered attribute even if a callback supplies a different Java object.
    private static boolean matches(BluetoothGattCharacteristic actual, BluetoothGattCharacteristic expected) {
        return actual != null && expected != null && actual.getInstanceId() == expected.getInstanceId()
                && actual.getUuid().equals(expected.getUuid());
    }

    @Override public boolean supportsHeartRate() {
        pulse = find(HEART, MEASUREMENT);
        return pulse != null && (pulse.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                && pulse.getDescriptor(CCCD) != null;
    }

    @SuppressWarnings("deprecation")
    private boolean enableNotifications(BluetoothGattCharacteristic characteristic) {
        BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CCCD);
        if (descriptor == null || !gatt.setCharacteristicNotification(characteristic, true)) return false;
        byte[] value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE.clone();
        if (Build.VERSION.SDK_INT >= 33) {
            int result = gatt.writeDescriptor(descriptor, value);
            if (result == BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION)
                throw new SecurityException();
            return result == BluetoothStatusCodes.SUCCESS;
        }
        return descriptor.setValue(value) && gatt.writeDescriptor(descriptor);
    }

    @Override public boolean subscribe() {
        return enableNotifications(pulse);
    }

    @Override public HrmGatt.Battery requestBattery() {
        battery = find(BATTERY, LEVEL);
        if (battery == null) return HrmGatt.Battery.NONE;
        int properties = battery.getProperties();
        if ((properties & BluetoothGattCharacteristic.PROPERTY_READ) != 0 && gatt.readCharacteristic(battery))
            return HrmGatt.Battery.READING;
        if ((properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 && enableNotifications(battery))
            return HrmGatt.Battery.SUBSCRIBING;
        return HrmGatt.Battery.NONE;
    }

    @Override public void release() {
        BluetoothGatt old = gatt;
        gatt = null;
        pulse = battery = null;
        if (old == null) return;
        // Either call can fail independently after a permission change or a Bluetooth stack restart.
        try { old.disconnect(); } catch (RuntimeException ignored) {}
        try { old.close(); } catch (RuntimeException ignored) {}
    }

    @Override public void later(Runnable task, long delayMs) { handler.postDelayed(task, delayMs); }
    @Override public void cancel(Runnable task) { handler.removeCallbacks(task); }
    @Override public long elapsedMs() { return SystemClock.elapsedRealtime(); }

    private final class Events extends BluetoothGattCallback {
        private final HrmGatt client;
        private final int generation;
        private final HrmGatt.PacketQueue packets;

        Events(HrmGatt client, int generation) {
            this.client = client;
            this.generation = generation;
            packets = client.new PacketQueue(generation);
        }

        private void post(BluetoothGatt source, Runnable event) {
            handler.post(() -> {
                if (source == gatt) event.run();
            });
        }

        @Override public void onConnectionStateChange(BluetoothGatt source, int status, int state) {
            post(source, () -> {
                if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED)
                    client.lost(generation, status);
                else if (state == BluetoothProfile.STATE_CONNECTED) client.connected(generation);
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt source, int status) {
            post(source, () -> client.discovered(generation, status));
        }

        @Override public void onServiceChanged(BluetoothGatt source) {
            // Handles are invalid. Re-discover on a fresh connection and record a stream boundary.
            post(source, () -> client.lost(generation, null));
        }

        @Override public void onDescriptorWrite(BluetoothGatt source, BluetoothGattDescriptor descriptor, int status) {
            post(source, () -> {
                if (!CCCD.equals(descriptor.getUuid())) return;
                BluetoothGattCharacteristic target = descriptor.getCharacteristic();
                boolean heart = matches(target, pulse);
                if (heart || matches(target, battery)) client.descriptorWritten(generation, heart, status);
            });
        }

        // Capture the value and both clocks on arrival, before queuing work on the service thread.
        private void value(BluetoothGatt source, BluetoothGattCharacteristic target, byte[] bytes,
                           boolean read, int status) {
            long elapsedNs = SystemClock.elapsedRealtimeNanos();
            long utcMs = System.currentTimeMillis();
            packets.post(bytes, copy -> {
                if (source != gatt) return;
                if (!read && matches(target, pulse)) client.measurement(generation, copy, elapsedNs, utcMs);
                else if (matches(target, battery)) client.battery(generation, read, status, copy, elapsedNs, utcMs);
            });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic target,
                                                       byte[] bytes) {
            value(source, target, bytes, false, BluetoothGatt.GATT_SUCCESS);
        }

        @Override public void onCharacteristicRead(BluetoothGatt source, BluetoothGattCharacteristic target,
                                                    byte[] bytes, int status) {
            value(source, target, bytes, true, status);
        }

        // On 33+ take only the byte[] callbacks, including when the framework invokes both overloads.
        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic target) {
            if (Build.VERSION.SDK_INT < 33) value(source, target, target.getValue(), false, BluetoothGatt.GATT_SUCCESS);
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicRead(BluetoothGatt source, BluetoothGattCharacteristic target, int status) {
            if (Build.VERSION.SDK_INT < 33) value(source, target, target.getValue(), true, status);
        }
    }
}
