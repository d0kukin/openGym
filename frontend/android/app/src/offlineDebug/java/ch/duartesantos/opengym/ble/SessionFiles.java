package ch.duartesantos.opengym.ble;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import androidx.core.content.FileProvider;
import ch.duartesantos.opengym.telemetry.TelemetryStore;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A single user-selected session, relative timestamps only. No network or broad storage grants. */
final class SessionFiles {
    private SessionFiles() {}
    static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final long KEEP_MS = 30L * 60 * 1000;
    private static final String SHARE_CACHE = "lab-share";
    // Index by file only in this process. The receiver sees a fresh name, never a session id.
    private static final Map<File, String> shares = new HashMap<>();

    private static String mime(String format) {
        return "csv".equals(format) ? "application/zip" : "application/json";
    }

    private static String filename(String format) {
        return "openGym-Lab-" + UUID.randomUUID().toString().substring(0, 8)
                + ("csv".equals(format) ? ".zip" : ".json");
    }

    static Intent createDocument(String format) {
        return new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime(format)).putExtra(Intent.EXTRA_TITLE, filename(format));
    }

    static void write(Context app, TelemetryStore db, String id, String format, Uri uri) throws IOException {
        OutputStream target = app.getContentResolver().openOutputStream(uri, "wt");
        if (target == null) throw new IOException("Missing stream");
        try (OutputStream out = new BufferedOutputStream(target)) {
            db.export(id, out, format, false);
        }
    }

    static Intent share(Context app, TelemetryStore db, String id, String format) throws IOException {
        File folder = new File(app.getCacheDir(), SHARE_CACHE);
        if (!folder.mkdirs() && !folder.isDirectory()) throw new IOException("Missing cache");
        File file = new File(folder, filename(format));
        try {
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(file))) {
                db.export(id, out, format, false);
            }
            Uri uri = FileProvider.getUriForFile(app, app.getPackageName() + ".fileprovider", file);
            Intent share = new Intent(Intent.ACTION_SEND).setType(mime(format))
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            share.setClipData(ClipData.newRawUri("openGym Lab", uri));
            shares.put(file, id);
            new Handler(Looper.getMainLooper()).postDelayed(() -> io.execute(() -> discard(file)), KEEP_MS);
            return Intent.createChooser(share, "Передать запись датчика");
        } catch (IOException | RuntimeException e) {
            discard(file);
            throw e;
        }
    }

    private static void discard(File file) {
        shares.remove(file);
        file.delete();
    }

    static void remove(String id) {
        for (File file : shares.keySet().toArray(new File[0])) {
            if (id.equals(shares.get(file))) discard(file);
        }
    }

    static void clean(Context app) {
        io.execute(() -> {
            File[] files = new File(app.getCacheDir(), SHARE_CACHE).listFiles();
            if (files == null) return;
            for (File file : files) {
                long age = System.currentTimeMillis() - file.lastModified();
                if (!shares.containsKey(file) || age < 0 || age >= KEEP_MS) discard(file);
            }
        });
    }
}
