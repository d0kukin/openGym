package ch.duartesantos.opengym.ble;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import org.json.JSONArray;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One bounded foreground scan. Only an opaque, per-scan key crosses the bridge. */
@SuppressLint("MissingPermission") // Requested by LabHeartRatePlugin. A revocation can race any operation.
final class SensorScan {
    private static final ParcelUuid HEART = ParcelUuid.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Candidate> candidates = new HashMap<>();
    private Search current;

    static final class Candidate {
        final String id = UUID.randomUUID().toString();
        final String address;
        String name = "BLE";
        int signal;
        boolean heart;
        Candidate(String address) { this.address = address; }
    }

    Candidate selected(String id) {
        for (Candidate candidate : candidates.values()) {
            if (candidate.id.equals(id)) return candidate;
        }
        return null;
    }

    boolean busy() { return current != null; }

    void start(BluetoothAdapter adapter, PluginCall call) {
        if (busy()) { call.reject("Поиск уже идёт."); return; }
        candidates.clear();
        try {
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) { call.reject("Включите Bluetooth и повторите поиск."); return; }
            current = new Search(scanner, call);
            current.start();
        } catch (RuntimeException e) {
            if (current != null) current.finish("Проверьте доступ к Bluetooth и повторите поиск.");
            else call.reject("Включите Bluetooth и разрешите доступ к устройствам поблизости.");
        }
    }

    void cancel() {
        if (current != null) current.finish("Поиск остановлен. Откройте окно датчика и попробуйте снова.");
    }

    private final class Search extends ScanCallback {
        final BluetoothLeScanner scanner;
        final PluginCall call;
        final Runnable timeout = () -> finish(null);

        Search(BluetoothLeScanner scanner, PluginCall call) {
            this.scanner = scanner;
            this.call = call;
        }

        void start() {
            // Some straps advertise only a name. Verify the actual service after the user selects one.
            scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), this);
            main.postDelayed(timeout, 10_000);
        }

        @Override public void onScanResult(int type, ScanResult result) {
            if (this != current || result == null || result.getDevice() == null) return;
            if (android.os.Build.VERSION.SDK_INT >= 26 && !result.isConnectable()) return;
            try {
                String address = result.getDevice().getAddress();
                ScanRecord record = result.getScanRecord();
                List<ParcelUuid> services = record == null ? null : record.getServiceUuids();
                boolean advertisesHrs = services != null && services.contains(HEART);
                String name = record == null ? null : record.getDeviceName();
                if (name == null) name = result.getDevice().getName();
                if (!advertisesHrs && (name == null || name.trim().isEmpty())) return;
                if (candidates.size() >= 100 && !advertisesHrs && !candidates.containsKey(address)) return;
                Candidate c = candidates.computeIfAbsent(address, Candidate::new);
                c.signal = result.getRssi();
                c.heart |= advertisesHrs;
                if (name != null && !name.equalsIgnoreCase(address)) {
                    name = name.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
                    if (!name.isEmpty()) c.name = name.substring(0, Math.min(60, name.length()));
                }
            } catch (SecurityException denied) {
                finish("Проверьте разрешение на поиск устройств поблизости.");
            }
        }

        @Override public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult r : results) onScanResult(0, r);
        }

        @Override public void onScanFailed(int code) {
            finish("Ошибка поиска Bluetooth (" + code + "). Повторите через полминуты.");
        }

        void finish(String failure) {
            if (this != current) return;
            current = null;
            main.removeCallbacks(timeout);
            try { scanner.stopScan(this); } catch (RuntimeException ignored) {}
            if (failure != null) {
                candidates.clear();
                call.reject(failure);
                return;
            }
            List<Candidate> found = new ArrayList<>(candidates.values());
            found.sort((a, b) -> a.heart == b.heart ? Integer.compare(b.signal, a.signal) : Boolean.compare(b.heart, a.heart));
            JSONArray devices = new JSONArray();
            for (Candidate c : found) {
                devices.put(new JSObject().put("id", c.id).put("name", c.name).put("rssi", c.signal).put("heartRate", c.heart));
            }
            call.resolve(new JSObject().put("devices", devices));
        }
    }
}
