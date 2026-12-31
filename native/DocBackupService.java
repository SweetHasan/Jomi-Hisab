package com.jomihisab.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONObject;

/**
 * Makes the document PDF backup at the set time with the app closed.
 * It opens the app's own page hidden (same storage as the app, so the same records and the same PDF design:
 * letterhead, footer and signature), lets that page make every PDF exactly as the app does, and saves them to
 * Documents/JomiHisab/ডকুমেন্ট PDF ব্যাকআপ/<date_time>/. When it is done, the only message is "backup taken".
 */
public class DocBackupService extends Service {

    static volatile boolean running = false;
    static final int RUN_ID = 7015;
    static final long MAX_MS = 25 * 60_000L, IDLE_MS = 4 * 60_000L;

    private WebView wv;
    private Handler h;
    private PowerManager.WakeLock wl;
    private File base;
    private String folder;
    private volatile long lastBeat;
    private volatile int saved = 0, made = 0;
    private boolean ended = false;

    /** Called by the alarm. Starts the job if it is time and nothing is running. */
    static void startDue(Context c) {
        SharedPreferences p = JomiNativePlugin.prefs(c);
        if (running || !p.getBoolean("d_set", false) || !p.getBoolean("d_on", true)) return;
        if (System.currentTimeMillis() < JomiNativePlugin.nextDocTime(c) - 120_000L) return;
        if (JomiNativePlugin.appDoc) { p.edit().putLong("d_retry", System.currentTimeMillis() + 30 * 60_000L).apply(); return; }
        // the next alarm is a safety check two hours on; a finished job moves it to the real next date
        p.edit().putLong("d_retry", System.currentTimeMillis() + 2 * 3600_000L).apply();
        try {
            ContextCompat.startForegroundService(c, new Intent(c, DocBackupService.class));
        } catch (Exception e) {
            p.edit().putLong("d_retry", System.currentTimeMillis() + 6 * 3600_000L).apply();
            if (p.getBoolean("d_notify", true)) JomiNativePlugin.notifyDocFail(c);
        }
    }

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_NOT_STICKY;
        running = true;
        h = new Handler(Looper.getMainLooper());
        try {
            JomiNativePlugin.channels(this);
            Notification n = new NotificationCompat.Builder(this, JomiNativePlugin.CH_DOC_RUN)
                .setSmallIcon(getResources().getIdentifier("ic_stat_jomi", "drawable", getPackageName()))
                .setContentTitle("ডকুমেন্ট PDF ব্যাকআপ তৈরি হচ্ছে…")
                .setColor(0xFFC5A880)
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
            if (Build.VERSION.SDK_INT >= 29) startForeground(RUN_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(RUN_ID, n);
        } catch (Exception e) {
            fail();
            return START_NOT_STICKY;
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jomi:docbackup");
            wl.acquire(MAX_MS + 60_000L);
        } catch (Exception ignored) { }
        try {
            folder = new SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Calendar.getInstance().getTime());
            base = new File(new File(new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), JomiNativePlugin.ROOT), JomiNativePlugin.DOC_DIR), folder);
            open();
        } catch (Exception e) {
            fail();
            return START_NOT_STICKY;
        }
        lastBeat = System.currentTimeMillis();
        final long start = lastBeat;
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (ended) return;
                long now = System.currentTimeMillis();
                if (now - start > MAX_MS || now - lastBeat > IDLE_MS) { cut(now - lastBeat > IDLE_MS); return; }
                h.postDelayed(this, 30_000L);
            }
        }, 30_000L);
        return START_NOT_STICKY;
    }

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    private void open() {
        wv = new WebView(this);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        if (Build.VERSION.SDK_INT >= 23) s.setOffscreenPreRaster(true);
        int w = 1280, ht = 2000;
        wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(ht, View.MeasureSpec.EXACTLY));
        wv.layout(0, 0, w, ht);
        wv.addJavascriptInterface(new Bridge(), "JomiBG");
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return true; }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (!"localhost".equals(u.getHost())) return null;
                return asset(u.getPath());
            }
        });
        wv.onResume();
        wv.resumeTimers();
        // the app runs at https://localhost, so this page reads the app's own saved records and PDF design
        wv.loadUrl("https://localhost/?bg=1");
    }

    private WebResourceResponse asset(String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) path = "/index.html";
        Map<String, String> hd = new HashMap<>();
        hd.put("Access-Control-Allow-Origin", "*");
        if (path.contains("..")) return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", hd, new ByteArrayInputStream(new byte[0]));
        try {
            InputStream in = getAssets().open("public" + path);
            String m = mime(path);
            return new WebResourceResponse(m, m.startsWith("text/") || m.endsWith("javascript") || m.endsWith("json") ? "UTF-8" : null, 200, "OK", hd, in);
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", hd, new ByteArrayInputStream(new byte[0]));
        }
    }

    private static String mime(String p) {
        String x = p.toLowerCase(Locale.US);
        if (x.endsWith(".html")) return "text/html";
        if (x.endsWith(".js") || x.endsWith(".mjs")) return "application/javascript";
        if (x.endsWith(".css")) return "text/css";
        if (x.endsWith(".json")) return "application/json";
        if (x.endsWith(".woff2")) return "font/woff2";
        if (x.endsWith(".woff")) return "font/woff";
        if (x.endsWith(".ttf")) return "font/ttf";
        if (x.endsWith(".png")) return "image/png";
        if (x.endsWith(".jpg") || x.endsWith(".jpeg")) return "image/jpeg";
        if (x.endsWith(".svg")) return "image/svg+xml";
        if (x.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    /** What the hidden page can call. */
    class Bridge {
        @JavascriptInterface
        public boolean put(String rel, String b64) {
            lastBeat = System.currentTimeMillis();
            try {
                if (rel == null || b64 == null || rel.length() > 300 || rel.contains("..") || rel.startsWith("/") || !rel.endsWith(".pdf")) return false;
                File f = new File(base, rel);
                if (!f.getCanonicalPath().startsWith(base.getCanonicalPath() + File.separator)) return false;
                File d = f.getParentFile();
                //noinspection ResultOfMethodCallIgnored
                if (d != null) d.mkdirs();
                try (FileOutputStream os = new FileOutputStream(f)) { os.write(Base64.decode(b64, Base64.DEFAULT)); }
                saved++;
                made++;
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String folder() { return folder; }

        /** While the app is on the screen the hidden page waits, so it never slows the app down. */
        @JavascriptInterface
        public boolean busy() { return JomiNativePlugin.onScreen; }

        /** Takes over a PDF from an earlier backup when nothing in it has changed. */
        @JavascriptInterface
        public boolean reuse(String old, String rel) {
            lastBeat = System.currentTimeMillis();
            if (!okFolder(old) || rel == null || rel.contains("..") || !rel.endsWith(".pdf")) return false;
            if (!JomiNativePlugin.copy(new File(new File(base.getParentFile(), old), rel), new File(base, rel))) return false;
            saved++;
            return true;
        }

        /** Removes the folder of an earlier run that was stopped half way. */
        @JavascriptInterface
        public void drop(String old) {
            if (okFolder(old) && !old.equals(folder)) JomiNativePlugin.del(new File(base.getParentFile(), old));
        }

        @JavascriptInterface
        public void progress(String text) { lastBeat = System.currentTimeMillis(); }

        @JavascriptInterface
        public void done(String json) {
            int ok = saved, fl = 0;
            boolean empty = false;
            try {
                JSONObject o = new JSONObject(json);
                fl = o.optInt("fail", 0);
                empty = o.optBoolean("empty", false);
            } catch (Exception ignored) { }
            final int a = ok, b = fl;
            final boolean e = empty;
            h.post(() -> { if (e) finishEmpty(); else finish(a, b); });
        }
    }

    static boolean okFolder(String f) { return f != null && f.matches("\\d{4}-\\d\\d-\\d\\d_\\d{4}"); }

    /** Time is up (or Android stopped the job) before every PDF was made: go on in half an hour, from what is already there. */
    private void cut(boolean stuck) {
        if (ended) return;
        SharedPreferences p = JomiNativePlugin.prefs(this);
        int n = p.getInt("d_cuts", 0) + 1;
        if (n > 12 || (stuck && made == 0)) { p.edit().remove("d_cuts").apply(); finish(saved, -1); return; }
        p.edit().putInt("d_cuts", n).putLong("d_retry", System.currentTimeMillis() + 30 * 60_000L).apply();
        end();
    }

    private void finishEmpty() {
        if (ended) return;
        JomiNativePlugin.prefs(this).edit().putLong("d_retry", System.currentTimeMillis() + 24 * 3600_000L).apply();
        JomiNativePlugin.del(base);
        end();
    }

    /** fail < 0 means the page stopped answering. */
    private void finish(int ok, int fail) {
        if (ended) return;
        SharedPreferences p = JomiNativePlugin.prefs(this);
        if (ok > 0) {
            int notMade = Math.max(0, fail);
            p.edit().putLong("d_last", System.currentTimeMillis()).remove("d_retry").remove("d_cuts")
                .putString("d_folder", folder).putInt("d_ok", ok).putInt("d_fail", notMade).apply();
            JomiNativePlugin.prune(base.getParentFile(), p.getInt("d_keep", 3));
            if (p.getBoolean("d_notify", true)) JomiNativePlugin.notifyDoc(this, ok, notMade);
            end();
        } else {
            fail();
        }
    }

    private void fail() {
        SharedPreferences p = JomiNativePlugin.prefs(this);
        p.edit().putLong("d_retry", System.currentTimeMillis() + 6 * 3600_000L).apply();
        if (base != null) JomiNativePlugin.del(base);
        if (p.getBoolean("d_notify", true)) JomiNativePlugin.notifyDocFail(this);
        end();
    }

    private void end() {
        ended = true;
        try { if (h != null) h.removeCallbacksAndMessages(null); } catch (Exception ignored) { }
        try { if (wv != null) { wv.stopLoading(); wv.removeJavascriptInterface("JomiBG"); wv.destroy(); } } catch (Exception ignored) { }
        wv = null;
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception ignored) { }
        JomiNativePlugin.armDoc(this);
        running = false;
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Exception ignored) { }
        try { ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).cancel(RUN_ID); } catch (Exception ignored) { }
        stopSelf();
    }

    /** Android 15 may stop a long job; keep what was made. */
    public void onTimeout(int startId, int fgsType) {
        if (h != null) h.post(() -> cut(false));
    }

    @Override
    public void onDestroy() {
        if (!ended) {
            ended = true;
            try { if (wv != null) wv.destroy(); } catch (Exception ignored) { }
            try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception ignored) { }
            running = false;
        }
        super.onDestroy();
    }
}
