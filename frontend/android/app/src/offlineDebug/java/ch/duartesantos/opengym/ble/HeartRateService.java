package ch.duartesantos.opengym.ble;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import ch.duartesantos.opengym.MainActivity;
import ch.duartesantos.opengym.R;
import ch.duartesantos.opengym.telemetry.Hrm;
import ch.duartesantos.opengym.telemetry.TelemetryStore;
import java.util.Arrays;
import java.util.UUID;

/**
 * The service owns the GATT connection. A single queue orders commands, callbacks and commits
 * even while the WebView is asleep. No JS event, Activity or timer in the page is needed to record.
 */
public final class HeartRateService extends Service {
    static final String PROFILE = "local";
    private static final String CHANNEL = "lab-heart-rate";
    private static final int NOTIFICATION = 49162;
    private static final String STOP = "lab.stop";
    private static final String SESSION = "session";
    private static final String STORAGE_ERROR = "Не удалось сохранить запись. Проверьте свободное место.";
    private static final long STALE_MS = 4_000;
    private static final long MAX_MS = 8L * 60 * 60 * 1000;
    static final Handler queue;
    static {
        HandlerThread thread = new HandlerThread("LabHeartRate");
        thread.start();
        queue = new Handler(thread.getLooper());
    }

    // Only the session identity is read by Android's main thread. All other state is queue-owned.
    private static volatile Session current;
    private static String error;
    private static boolean recovered;
    private int lastStartId;

    static TelemetryStore store(Context context) {
        TelemetryStore db = TelemetryStore.get(context.getApplicationContext());
        if (!recovered) {
            db.recover();
            recovered = true;
        }
        return db;
    }

    static boolean busy() { return current != null; }

    static void begin(Context context, BluetoothDevice device, String wid, PluginCall call) {
        if (current != null) {
            if (current.startCall == null && wid != null && wid.equals(current.wid)) {
                call.resolve(new JSObject().put("sessionId", current.id));
            } else {
                call.reject("Сначала остановите текущую запись.");
            }
            return;
        }
        Session s = new Session(store(context), device, wid, call);
        current = s;
        error = null;
        try {
            Intent intent = new Intent(context, HeartRateService.class).putExtra(SESSION, s.id);
            ContextCompat.startForegroundService(context, intent);
            queue.postDelayed(s.startTimeout, 12_000);
        } catch (RuntimeException e) {
            s.finish("error", "Откройте приложение и разрешите Bluetooth, затем повторите запуск.");
        }
    }

    static void stop(String id, String reason, PluginCall call) {
        if (current != null && current.id.equals(id)) {
            current.finish(reason, null);
            if (error != null) { call.reject(error); return; }
        }
        // A stop retried by the page must never stop a newer session.
        call.resolve();
    }

    static void mark(String id, String kind, String eventId, String setId, String side,
                     Integer restMs, long elapsedNs, long utcMs, PluginCall call) {
        Session s = current;
        if (s == null || !s.id.equals(id) || !s.started) {
            call.reject("Запись уже завершена.");
            return;
        }
        if (!Arrays.asList("pause", "resume", "set", "undo_set", "rest_start", "rest_adjust", "rest_end", "note").contains(kind)) {
            call.reject("Неизвестная метка.");
            return;
        }
        if (("pause".equals(kind) && s.paused) || ("resume".equals(kind) && !s.paused)) {
            call.resolve();
            return;
        }
        try {
            s.expireRest(elapsedNs, utcMs);
            if ("rest_adjust".equals(kind) || "rest_end".equals(kind)) {
                if (s.rest == null || !s.rest.matches(setId, side)) {
                    call.resolve(); // Already expired or replaced by a later timer.
                    return;
                }
                if ("rest_adjust".equals(kind)) {
                    if (restMs != null) s.rest = new RestWindow(setId, side, elapsedNs, restMs);
                    call.resolve();
                    return;
                }
            }
            boolean accepted = s.db.mark(s.id, kind, eventId, setId, side, s.generation, elapsedNs, utcMs);
            if (accepted && "rest_start".equals(kind)) s.rest = new RestWindow(setId, side, elapsedNs, restMs);
            if (accepted && "rest_end".equals(kind)) s.rest = null;
            if (accepted && ("pause".equals(kind) || "resume".equals(kind))) {
                s.paused = "pause".equals(kind);
                if (!s.paused) s.resumedNs = elapsedNs;
                s.clearReading();
                s.updateNotification();
            }
            call.resolve();
        } catch (RuntimeException e) {
            s.finish("error", STORAGE_ERROR);
            call.reject(STORAGE_ERROR);
        }
    }

    static JSObject snapshot() {
        Session s = current;
        JSObject out = new JSObject();
        if (s == null) {
            if (error != null) out.put("error", error);
            return out.put("state", error == null ? "idle" : "error").put("elapsedMs", 0)
                    .put("packets", 0).put("rrCount", 0);
        }
        long now = SystemClock.elapsedRealtime();
        out.put("state", s.paused ? "paused" : s.state).put("sessionId", s.id)
                .put("mode", s.wid == null ? "test" : "workout")
                .put("elapsedMs", now - s.startMs).put("packets", s.packets).put("rrCount", s.rrCount);
        if (s.wid != null) out.put("workoutId", s.wid);
        if (s.rest != null && !s.rest.expired(SystemClock.elapsedRealtimeNanos())) {
            out.put("rest", new JSObject().put("setId", s.rest.setId).put("side", s.rest.side));
        }
        if (s.battery != null) out.put("battery", s.battery);
        if (s.lastMs >= 0) {
            long age = Math.max(0, now - s.lastMs);
            out.put("ageMs", age);
            if (age <= STALE_MS) {
                if (s.bpm != null) out.put("bpm", s.bpm);
                if (s.contact != null) out.put("contact", s.contact);
            }
        }
        return out;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        String id = intent == null ? null : intent.getStringExtra(SESSION);
        Session s = current;
        if (s == null || !s.id.equals(id)) {
            if (s == null) stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if (STOP.equals(intent.getAction())) {
            queue.post(() -> s.finish("notification", null));
            return START_NOT_STICKY;
        }
        try {
            Notification notification = notification(id, false);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION, notification);
            }
            queue.post(() -> {
                if (s == current) s.attach(this);
                else stopSelfResult(startId);
            });
        } catch (RuntimeException e) {
            queue.post(() -> s.finish("error", "Android не разрешил фоновую запись. Откройте Lab и попробуйте снова."));
            stopSelfResult(startId);
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        queue.post(() -> {
            if (current != null && current.service == this) current.finish("interrupted", "Запись прервана системой.");
        });
        super.onDestroy();
    }

    private Notification notification(String id, boolean paused) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "Пульсометр", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
        int immutable = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), immutable);
        Intent stop = new Intent(this, HeartRateService.class).setAction(STOP).putExtra(SESSION, id);
        stop.setData(android.net.Uri.parse("opengymlab://stop/" + id));
        PendingIntent end = PendingIntent.getService(this, 0, stop, immutable);
        return new NotificationCompat.Builder(this, CHANNEL)
                .setContentTitle("openGym Lab · Пульсометр")
                .setContentText(paused ? "Запись на паузе" : "Датчик активен. Открыть запись")
                .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setSmallIcon(R.drawable.ic_stat_dumbbell).setContentIntent(open)
                .addAction(0, "Остановить запись", end).build();
    }

    private static final class Session implements HrmGatt.Listener {
        final String id = UUID.randomUUID().toString();
        final long startMs = SystemClock.elapsedRealtime();
        final TelemetryStore db;
        final BluetoothDevice device;
        final String wid;
        final Runnable startTimeout = () -> {
            if (current == this && !this.started) finish("timeout", "Android не запустил запись. Повторите попытку.");
        };
        final Runnable limit = () -> finish("timeout", "Запись остановлена через 8 часов.");
        HeartRateService service;
        PluginCall startCall;
        HrmGatt client;
        String state = "connecting";
        int generation, packets, rrCount;
        boolean paused, started;
        Integer bpm, battery;
        RestWindow rest;
        Boolean contact;
        long lastMs = -1;
        long resumedNs;

        Session(TelemetryStore db, BluetoothDevice device, String wid, PluginCall call) {
            this.db = db;
            this.device = device;
            this.wid = wid;
            startCall = call;
        }

        void attach(HeartRateService owner) {
            if (started || current != this) return;
            service = owner;
            queue.removeCallbacks(startTimeout);
            try {
                db.start(id, PROFILE, wid);
                started = true;
                client = new HrmGatt(owner.getApplicationContext(), queue, device, this);
                queue.postDelayed(limit, MAX_MS);
                client.start();
                if (current == this) {
                    startCall.resolve(new JSObject().put("sessionId", id));
                    startCall = null;
                }
            } catch (RuntimeException e) {
                finish("error", STORAGE_ERROR);
            }
        }

        void updateNotification() {
            try {
                service.getSystemService(NotificationManager.class).notify(NOTIFICATION, service.notification(id, paused));
            } catch (RuntimeException ignored) { /* Notifications may have been switched off. */ }
        }

        void clearReading() { lastMs = -1; bpm = null; contact = null; }

        // Insert the boundary before the first later event, even with the display off. No alarm
        // or wake lock is needed and a late JS callback cannot extend the HRR sampling window.
        void expireRest(long ns, long utcMs) {
            if (rest == null || !rest.expired(ns)) return;
            db.mark(id, "rest_end", null, rest.setId, rest.side, generation, rest.endNs,
                    utcMs - (ns - rest.endNs) / 1_000_000L);
            rest = null;
        }

        void recordLinkEvent(String kind, int gen, Integer status) {
            long ns = SystemClock.elapsedRealtimeNanos(), utc = System.currentTimeMillis();
            expireRest(ns, utc);
            db.mark(id, kind, null, null, null, gen, ns, utc, status);
        }

        void finish(String reason, String message) {
            if (current != this) return;
            current = null;
            error = message;
            queue.removeCallbacks(startTimeout);
            queue.removeCallbacks(limit);
            if (client != null) client.close();
            if (started) {
                try {
                    expireRest(SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis());
                    db.stop(id, reason);
                } catch (RuntimeException failure) {
                    error = STORAGE_ERROR;
                    recovered = false;
                }
            }
            if (startCall != null) {
                startCall.reject(error != null ? error : "Запуск записи отменён.");
                startCall = null;
            }
            if (service != null) service.endForeground();
        }

        @Override public void onState(String next, int gen, Integer status) {
            if (current != this) return;
            generation = gen;
            state = switch (next) {
                case "subscribed" -> "subscribing"; // Wait for a real measurement.
                case "disconnect" -> "reconnecting";
                default -> next;
            };
            clearReading();
            if ("reconnecting".equals(next) || "subscribing".equals(next)) return;
            try { recordLinkEvent(next, gen, status); }
            catch (RuntimeException e) { finish("error", STORAGE_ERROR); }
        }

        // A callback held until subscription succeeds can have arrived during an earlier pause.
        private boolean accepts(int gen, long elapsedNs) {
            return current == this && !paused && gen == generation && elapsedNs >= resumedNs;
        }

        @Override public void onMeasurement(byte[] data, int gen, long elapsedNs, long utcMs) {
            if (!accepts(gen, elapsedNs)) return;
            try {
                expireRest(elapsedNs, utcMs);
                Hrm.Packet packet = db.packet(id, gen, elapsedNs, utcMs, data);
                packets++;
                rrCount += packet.rr.length;
                lastMs = elapsedNs / 1_000_000;
                contact = packet.contact;
                bpm = packet.validBpm();
                state = "recording";
            } catch (RuntimeException e) { finish("error", STORAGE_ERROR); }
        }

        @Override public void onBattery(byte[] data, int gen, long elapsedNs, long utcMs) {
            if (!accepts(gen, elapsedNs)) return;
            try {
                expireRest(elapsedNs, utcMs);
                battery = db.battery(id, gen, elapsedNs, utcMs, data);
            } catch (RuntimeException e) { finish("error", STORAGE_ERROR); }
        }

        @Override public void onFailure(String message, int gen, Integer status) {
            if (current != this) return;
            try { recordLinkEvent("error", gen, status); }
            catch (RuntimeException ignored) { message = STORAGE_ERROR; }
            finish("disconnected", message);
        }
    }

    private void endForeground() {
        new Handler(getMainLooper()).post(() -> {
            if (current == null) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelfResult(lastStartId);
            }
        });
    }
}
