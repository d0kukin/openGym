package ch.duartesantos.opengym.ble;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import androidx.activity.result.ActivityResult;
import androidx.lifecycle.Lifecycle;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import ch.duartesantos.opengym.telemetry.TelemetryStore;
import java.util.Arrays;

@CapacitorPlugin(name = "LabHeartRate", permissions = {
    @Permission(alias = "nearby", strings = {Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}),
    @Permission(alias = "legacy", strings = {Manifest.permission.ACCESS_FINE_LOCATION}),
    @Permission(alias = "notice", strings = {Manifest.permission.POST_NOTIFICATIONS})
})
public final class LabHeartRatePlugin extends Plugin {
    private final SensorScan search = new SensorScan();
    private SharedPreferences prefs;
    private Context app;

    @Override public void load() {
        app = getContext().getApplicationContext();
        prefs = app.getSharedPreferences("lab-sensor", Context.MODE_PRIVATE);
        SessionFiles.clean(app);
        // A process killed by Android cannot send a final callback. Recover before listing sessions.
        HeartRateService.queue.post(() -> {
            try { HeartRateService.store(app); } catch (RuntimeException ignored) { /* Retry on next access. */ }
        });
    }

    private boolean visible() {
        return getActivity() != null && !getActivity().isFinishing()
                && getActivity().getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED);
    }

    private void onScreen(PluginCall call, Runnable task) {
        getActivity().runOnUiThread(() -> {
            if (!visible()) { call.reject("Откройте openGym Lab и повторите действие."); return; }
            try { task.run(); } catch (RuntimeException unavailable) {
                call.reject("Действие недоступно. Проверьте настройки Android.");
            }
        });
    }

    private void ordered(PluginCall call, Runnable task) {
        HeartRateService.queue.post(() -> {
            try { task.run(); }
            catch (RuntimeException e) { call.reject("Не удалось открыть запись. Проверьте свободное место."); }
        });
    }

    private boolean granted(String alias) { return getPermissionState(alias) == PermissionState.GRANTED; }
    private String scanPermission() { return Build.VERSION.SDK_INT >= 31 ? "nearby" : "legacy"; }

    private BluetoothAdapter adapter(PluginCall call) {
        BluetoothManager manager = app.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) call.reject("На устройстве нет Bluetooth.");
        else if (!adapter.isEnabled()) call.reject("Включите Bluetooth и повторите попытку.");
        else return adapter;
        return null;
    }

    @PluginMethod public void scan(PluginCall call) {
        onScreen(call, () -> {
            if (HeartRateService.busy()) { call.reject("Сначала остановите запись."); return; }
            if (granted(scanPermission())) scanGranted(call);
            else requestPermissionForAlias(scanPermission(), call, "scanGranted");
        });
    }

    @PermissionCallback private void scanGranted(PluginCall call) {
        onScreen(call, () -> {
            if (!granted(scanPermission())) {
                call.reject(Build.VERSION.SDK_INT >= 31 ? "Разрешите доступ к устройствам поблизости."
                        : "На этом Android для поиска Bluetooth нужно разрешение на геолокацию.");
                return;
            }
            if (Build.VERSION.SDK_INT < 31) {
                LocationManager lm = app.getSystemService(LocationManager.class);
                boolean enabled = Build.VERSION.SDK_INT >= 28 ? lm != null && lm.isLocationEnabled()
                        : Settings.Secure.getInt(app.getContentResolver(), Settings.Secure.LOCATION_MODE, 0) != 0;
                if (!enabled) { call.reject("Включите геолокацию для поиска Bluetooth на этом Android."); return; }
            }
            BluetoothAdapter adapter = adapter(call);
            if (adapter != null) search.start(adapter, call);
        });
    }

    @Override protected void handleOnStop() { search.cancel(); }
    @Override protected void handleOnDestroy() { search.cancel(); }

    @PluginMethod public void select(PluginCall call) {
        onScreen(call, () -> {
            SensorScan.Candidate device = search.selected(call.getString("id"));
            if (device == null || search.busy()) { call.reject("Повторите поиск датчика."); return; }
            if (HeartRateService.busy()) { call.reject("Сначала остановите запись."); return; }
            prefs.edit().clear().putString("address", device.address).putString("name", device.name).apply();
            call.resolve();
        });
    }

    @PluginMethod public void forget(PluginCall call) {
        onScreen(call, () -> {
            if (HeartRateService.busy()) { call.reject("Сначала остановите запись."); return; }
            prefs.edit().clear().apply();
            call.resolve();
        });
    }

    @PluginMethod public void configure(PluginCall call) {
        onScreen(call, () -> {
            boolean enable = call.getBoolean("autoStart", false);
            if (enable && !prefs.contains("address")) { call.reject("Сначала выберите датчик."); return; }
            if (enable && shouldAskNotification()) requestPermissionForAlias("notice", call, "saveConfiguration");
            else saveConfiguration(call);
        });
    }

    @PermissionCallback private void saveConfiguration(PluginCall call) {
        prefs.edit().putBoolean("auto", prefs.contains("address") && call.getBoolean("autoStart", false)).apply();
        call.resolve();
    }

    private boolean shouldAskNotification() {
        return Build.VERSION.SDK_INT >= 33 && getPermissionState("notice") == PermissionState.PROMPT;
    }

    @PluginMethod public void start(PluginCall call) {
        onScreen(call, () -> {
            if (!prefs.contains("address")) { call.reject("Сначала выберите датчик."); return; }
            boolean needBluetooth = Build.VERSION.SDK_INT >= 31 && !granted("nearby");
            if (call.getBoolean("automatic", false)) {
                if (!prefs.getBoolean("auto", false) || !"workout".equals(call.getString("mode"))) {
                    call.reject("Автозапуск выключен.");
                    return;
                }
                startGranted(call); // Never show a system dialog on automatic start.
            } else if (needBluetooth && shouldAskNotification()) {
                requestPermissionForAliases(new String[]{"nearby", "notice"}, call, "startGranted");
            } else if (needBluetooth || shouldAskNotification()) {
                requestPermissionForAlias(needBluetooth ? "nearby" : "notice", call, "startGranted");
            } else startGranted(call);
        });
    }

    @PermissionCallback @SuppressLint("MissingPermission")
    private void startGranted(PluginCall call) {
        onScreen(call, () -> {
            if (Build.VERSION.SDK_INT >= 31 && !granted("nearby")) {
                call.reject("Разрешите доступ к устройствам поблизости.");
                return;
            }
            String mode = call.getString("mode");
            String wid = "workout".equals(mode) ? call.getString("workoutId") : null;
            if (!"test".equals(mode) && (!"workout".equals(mode) || wid == null || wid.isEmpty() || wid.length() > 180)) {
                call.reject("Укажите тренировку или начните проверку датчика.");
                return;
            }
            BluetoothAdapter adapter = adapter(call);
            if (adapter == null) return;
            String address = prefs.getString("address", "");
            if (!BluetoothAdapter.checkBluetoothAddress(address)) { call.reject("Повторите поиск датчика."); return; }
            search.cancel();
            BluetoothDevice device = adapter.getRemoteDevice(address);
            ordered(call, () -> HeartRateService.begin(app, device, wid, call));
        });
    }

    @PluginMethod public void stop(PluginCall call) {
        String reason = call.getString("reason", "manual");
        if (!Arrays.asList("manual", "finish", "cancel").contains(reason)) { call.reject("Проверьте причину остановки."); return; }
        ordered(call, () -> HeartRateService.stop(call.getString("sessionId"), reason, call));
    }

    @PluginMethod public void mark(PluginCall call) {
        long ns = SystemClock.elapsedRealtimeNanos();
        long utc = System.currentTimeMillis();
        ordered(call, () -> HeartRateService.mark(call.getString("sessionId"), call.getString("kind"),
                call.getString("eventId"), call.getString("setId"), call.getString("side"),
                call.getInt("restMs"), ns, utc, call));
    }

    @PluginMethod public void snapshot(PluginCall call) {
        ordered(call, () -> {
            JSObject out = HeartRateService.snapshot();
            out.put("selected", prefs.contains("address")).put("autoStart", prefs.getBoolean("auto", false));
            if (prefs.contains("address")) out.put("deviceName", prefs.getString("name", "BLE"));
            call.resolve(out);
        });
    }

    @PluginMethod public void sessions(PluginCall call) {
        ordered(call, () -> call.resolve(new JSObject().put("sessions",
                HeartRateService.store(app).list(HeartRateService.PROFILE))));
    }

    private interface Operation { void run(TelemetryStore store, String id) throws Exception; }

    private void withClosedSession(PluginCall call, Operation action) {
        String id = call.getString("sessionId");
        ordered(call, () -> {
            TelemetryStore db = HeartRateService.store(app);
            if (id == null || !db.owns(id, HeartRateService.PROFILE)) {
                call.reject("Запись не найдена или ещё идёт.");
                return;
            }
            SessionFiles.io.execute(() -> {
                try { action.run(db, id); }
                catch (Exception e) { call.reject("Не удалось обработать запись. Проверьте доступ к файлу и свободное место."); }
            });
        });
    }

    @PluginMethod public void summary(PluginCall call) {
        withClosedSession(call, (store, id) -> call.resolve(JSObject.fromJSONObject(store.summary(id))));
    }

    @PluginMethod public void deleteSession(PluginCall call) {
        withClosedSession(call, (store, id) -> {
            store.delete(id);
            SessionFiles.remove(id);
            call.resolve();
        });
    }

    @PluginMethod public void exportSession(PluginCall call) {
        String format = call.getString("format");
        String action = call.getString("action");
        if (!Arrays.asList("json", "csv").contains(format) || !Arrays.asList("share", "save").contains(action)) {
            call.reject("Выберите JSON или CSV.");
            return;
        }
        withClosedSession(call, (db, id) -> {
            if ("save".equals(action)) {
                onScreen(call, () -> startActivityForResult(call, SessionFiles.createDocument(format), "saveResult"));
            } else {
                Intent share = SessionFiles.share(app, db, id, format);
                onScreen(call, () -> {
                    getActivity().startActivity(share);
                    call.resolve();
                });
            }
        });
    }

    @ActivityCallback private void saveResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Uri uri = result.getData() == null ? null : result.getData().getData();
        if (result.getResultCode() != Activity.RESULT_OK || uri == null || !"content".equals(uri.getScheme())) {
            call.reject("Сохранение отменено.");
            return;
        }
        withClosedSession(call, (db, id) -> {
            SessionFiles.write(app, db, id, call.getString("format"), uri);
            call.resolve();
        });
    }

    @PluginMethod public void openSettings(PluginCall call) {
        onScreen(call, () -> {
            getActivity().startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + app.getPackageName())));
            call.resolve();
        });
    }
}
