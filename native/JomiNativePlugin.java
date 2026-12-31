package com.jomihisab.app;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Base64;
import androidx.core.app.NotificationCompat;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/** Downloads to the phone's Download folder, and the app backup that runs by the phone's clock even when the app is closed. */
@CapacitorPlugin(name = "JomiNative")
public class JomiNativePlugin extends Plugin {

    static final String PREFS = "jomi_native";
    static final String CH_BK = "jomi_backup";
    static final String CH_DL = "jomi_download";
    static final String ROOT = "JomiHisab";
    static final String APP_DIR = "অ্যাপ ব্যাকআপ";
    static final String SNAP = "jomi-snap.json";
    static final String DOC_DIR = "ডকুমেন্ট PDF ব্যাকআপ";
    static final String CH_DOC_RUN = "jomi_doc_run";
    static String pendingOpen = null;
    /** True while the app is on the screen; the hidden document backup waits then, so it never slows the app down. */
    static volatile boolean onScreen = false;
    /** File work runs here, one job after another, away from the screen and from the other plugin calls. */
    static final ExecutorService IO = Executors.newSingleThreadExecutor();

    // ------------------------------------------------------------------ the phone's own copy of everything (SnapStore)
    private static SnapStore store;

    static synchronized SnapStore store(Context c) {
        if (store == null) store = new SnapStore(new File(c.getFilesDir(), "jomi-mirror"), new File(c.getFilesDir(), SNAP));
        return store;
    }

    interface Job { JSObject run() throws Exception; }

    private void io(PluginCall call, Job j) {
        IO.execute(() -> {
            try {
                call.resolve(j.run());
            } catch (Throwable e) {
                call.reject(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        });
    }

    private static List<String> strings(JSONArray a) throws Exception {
        List<String> l = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) l.add(a.getString(i));
        return l;
    }

    /** What the phone's own copy holds: records as "id sig" lines, and the ids of files kept here and in the old jomi-snap.json. */
    @PluginMethod
    public void snapState(PluginCall call) {
        io(call, () -> {
            SnapStore s = store(getContext());
            JSObject r = new JSObject();
            r.put("recs", s.recState());
            r.put("files", s.fileState());
            r.put("base", s.baseState());
            return r;
        });
    }

    /** {recs:[{i,s,f,j}], del:[id]} : new or changed records (id, sig, file ids, json) and removed ones. */
    @PluginMethod
    public void snapPut(PluginCall call) {
        io(call, () -> {
            List<String[]> l = new ArrayList<>();
            JSONArray a = call.getData().optJSONArray("recs");
            if (a != null) for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                l.add(new String[]{o.getString("i"), o.getString("s"), o.optString("f", ""), o.getString("j")});
            }
            store(getContext()).put(l, strings(call.getData().optJSONArray("del")));
            return new JSObject();
        });
    }

    @PluginMethod
    public void snapReady(PluginCall call) {
        io(call, () -> { store(getContext()).setReady(); return new JSObject(); });
    }

    @PluginMethod
    public void snapFilePut(PluginCall call) {
        io(call, () -> { store(getContext()).filePut(call.getString("id"), call.getString("data")); return new JSObject(); });
    }

    @PluginMethod
    public void snapFileGet(PluginCall call) {
        io(call, () -> {
            String d = store(getContext()).fileGet(call.getString("id"));
            JSObject r = new JSObject();
            r.put("data", d == null ? "" : d);
            return r;
        });
    }

    @PluginMethod
    public void snapDel(PluginCall call) {
        io(call, () -> {
            for (String id : strings(call.getData().optJSONArray("ids"))) store(getContext()).fileDel(id);
            return new JSObject();
        });
    }

    @PluginMethod
    public void snapRecs(PluginCall call) {
        io(call, () -> {
            JSObject r = new JSObject();
            r.put("recs", store(getContext()).recsJson());
            return r;
        });
    }

    /** Makes the app backup file now, from the phone's own copy. */
    @PluginMethod
    public void backupNow(PluginCall call) {
        io(call, () -> {
            String f = runBackup(getContext());
            JSObject r = new JSObject();
            r.put("file", f == null ? "" : f);
            r.put("miss", prefs(getContext()).getInt("miss", 0));
            return r;
        });
    }

    // ------------------------------------------------------------------ files in Documents/JomiHisab
    /** A file inside Documents/JomiHisab, never outside it. */
    static File doc(String rel) throws IOException {
        File d = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), f = new File(d, String.valueOf(rel));
        if (!f.getCanonicalPath().startsWith(new File(d, ROOT).getCanonicalPath() + File.separator)) throw new IOException("path");
        return f;
    }

    static void pump(InputStream in, OutputStream os) throws IOException {
        byte[] b = new byte[131072];
        int n;
        while ((n = in.read(b)) > 0) os.write(b, 0, n);
    }

    static boolean copy(File a, File b) {
        if (!a.isFile() || a.length() == 0) return false;
        File d = b.getParentFile();
        //noinspection ResultOfMethodCallIgnored
        if (d != null) d.mkdirs();
        try (InputStream in = new FileInputStream(a); OutputStream os = new FileOutputStream(b)) {
            pump(in, os);
            return true;
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            b.delete();
            return false;
        }
    }

    @PluginMethod
    public void fileSize(PluginCall call) {
        io(call, () -> {
            File f = doc(call.getString("src"));
            if (!f.canRead()) throw new IOException("read");
            JSObject r = new JSObject();
            r.put("size", f.length());
            return r;
        });
    }

    /** {src, off, len} -> {data: base64} : one piece of a backup file, so a big one never has to fit in memory. */
    @PluginMethod
    public void readChunk(PluginCall call) {
        io(call, () -> {
            byte[] b;
            long off = Math.max(0, call.getData().optLong("off", 0));
            int len = Math.min(8_000_000, call.getData().optInt("len", 0));
            try (RandomAccessFile in = new RandomAccessFile(doc(call.getString("src")), "r")) {
                b = new byte[(int) Math.max(0, Math.min(len, in.length() - off))];
                in.seek(off);
                in.readFully(b);
            }
            JSObject r = new JSObject();
            r.put("data", Base64.encodeToString(b, Base64.NO_WRAP));
            return r;
        });
    }

    /** An empty folder for files on their way to the share list. */
    private File shareDir() {
        File d = new File(getContext().getCacheDir(), "share");
        del(d);
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    @PluginMethod
    public void toCache(PluginCall call) {
        io(call, () -> {
            File out = new File(shareDir(), safe(call.getString("name", "file")));
            if (!copy(doc(call.getString("src")), out)) throw new IOException("copy");
            JSObject r = new JSObject();
            r.put("uri", Uri.fromFile(out).toString());
            return r;
        });
    }

    /** {src: folder, root, name, to: download|cache} : all files of a folder in one ZIP. */
    @PluginMethod
    public void zipDir(PluginCall call) {
        io(call, () -> {
            String name = safe(call.getString("name", "file.zip"));
            File z = new File(shareDir(), name);
            int n;
            try (ZipOutputStream os = new ZipOutputStream(new FileOutputStream(z))) {
                os.setLevel(Deflater.BEST_SPEED);
                n = zip(os, doc(call.getString("src")), safe(call.getString("root", "PDF")) + "/");
                if (n == 0) os.putNextEntry(new ZipEntry("empty"));
            }
            JSObject r = new JSObject();
            r.put("n", n);
            if (n > 0) {
                if ("cache".equals(call.getString("to"))) r.put("uri", Uri.fromFile(z).toString());
                else {
                    Uri uri;
                    try (InputStream in = new FileInputStream(z)) { uri = saveToDownloads(getContext(), in, name, "application/zip"); }
                    notifyDownload(getContext(), uri, name, "application/zip");
                    r.put("uri", uri.toString());
                    del(z);
                }
            }
            return r;
        });
    }

    static int zip(ZipOutputStream os, File d, String pre) throws IOException {
        File[] l = d.listFiles();
        int n = 0;
        if (l != null) for (File f : l) {
            if (f.isDirectory()) { n += zip(os, f, pre + f.getName() + "/"); continue; }
            os.putNextEntry(new ZipEntry(pre + f.getName()));
            try (InputStream in = new FileInputStream(f)) { pump(in, os); }
            os.closeEntry();
            n++;
        }
        return n;
    }

    /** {from, to} inside the document backup folder: one PDF that has not changed since the last backup. */
    @PluginMethod
    public void docCopy(PluginCall call) {
        io(call, () -> {
            JSObject r = new JSObject();
            r.put("ok", copy(doc(ROOT + "/" + DOC_DIR + "/" + call.getString("from")), doc(ROOT + "/" + DOC_DIR + "/" + call.getString("to"))));
            return r;
        });
    }

    // ------------------------------------------------------------------ download
    @PluginMethod
    public void save(PluginCall call) {
        String name = safe(call.getString("name", "file"));
        String mime = call.getString("mime", "application/octet-stream");
        String data = call.getString("data");
        String src = call.getString("src");
        if (data == null && src == null) { call.reject("no data"); return; }
        IO.execute(() -> {
            try {
                Uri uri;
                try (InputStream in = data != null ? new ByteArrayInputStream(Base64.decode(data, Base64.DEFAULT)) : new FileInputStream(doc(src))) {
                    uri = saveToDownloads(getContext(), in, name, mime);
                }
                notifyDownload(getContext(), uri, name, mime);
                JSObject r = new JSObject();
                r.put("uri", uri.toString());
                r.put("path", "Download/" + ROOT + "/" + name);
                call.resolve(r);
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    @PluginMethod
    public void open(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse(call.getString("uri")), call.getString("mime", "*/*"));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("no app");
        }
    }

    /** Writes an attached file to the app's cache, so it can be shown inside the app or handed to another app. */
    static File writeOpen(Context c, String data, String name) throws Exception {
        File dir = new File(c.getCacheDir(), "open");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File x : old) if (System.currentTimeMillis() - x.lastModified() > 600_000L) //noinspection ResultOfMethodCallIgnored
            x.delete();
        File f = new File(dir, name);
        try (FileOutputStream os = new FileOutputStream(f)) { os.write(Base64.decode(data, Base64.DEFAULT)); }
        return f;
    }

    /** Opens an attached file (a PDF) in the phone's own viewer app. */
    @PluginMethod
    public void openData(PluginCall call) {
        String data = call.getString("data");
        String name = safe(call.getString("name", "file.pdf"));
        String mime = call.getString("mime", "application/pdf");
        if (data == null) { call.reject("no data"); return; }
        getBridge().execute(() -> {
            try {
                File f = writeOpen(getContext(), data, name);
                Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", f);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(uri, mime);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(Intent.createChooser(i, "PDF খুলুন").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION));
                call.resolve();
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    // ------------------------------------------------------------------ PDF shown inside the app (phone's own PDF engine)
    private static PdfRenderer pr;
    private static ParcelFileDescriptor pfd;

    static synchronized void closePdf() {
        try { if (pr != null) pr.close(); } catch (Exception ignored) { }
        try { if (pfd != null) pfd.close(); } catch (Exception ignored) { }
        pr = null;
        pfd = null;
    }

    /** {data, name} -> {pages}. Rejects with "notpdf" when the phone cannot read it as a PDF. */
    @PluginMethod
    public void pdfOpen(PluginCall call) {
        String data = call.getString("data");
        String name = safe(call.getString("name", "file.pdf"));
        if (data == null) { call.reject("no data"); return; }
        getBridge().execute(() -> {
            synchronized (JomiNativePlugin.class) {
                closePdf();
                try {
                    File f = writeOpen(getContext(), data, name);
                    pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
                    pr = new PdfRenderer(pfd);
                    JSObject r = new JSObject();
                    r.put("pages", pr.getPageCount());
                    call.resolve(r);
                } catch (Exception e) {
                    closePdf();
                    call.reject("notpdf");
                }
            }
        });
    }

    /** {page, width} -> {data: JPEG base64, w, h} of one page of the open PDF. */
    @PluginMethod
    public void pdfPage(PluginCall call) {
        int page = call.getInt("page", 0), want = call.getInt("width", 1200);
        getBridge().execute(() -> {
            synchronized (JomiNativePlugin.class) {
                if (pr == null) { call.reject("closed"); return; }
                if (page < 0 || page >= pr.getPageCount()) { call.reject("page"); return; }
                PdfRenderer.Page p = null;
                try {
                    p = pr.openPage(page);
                    int pw = Math.max(1, p.getWidth()), ph = Math.max(1, p.getHeight());
                    int w = Math.max(200, Math.min(want, 1600)), h = (int) ((long) ph * w / pw);
                    if (h > 4000) { h = 4000; w = Math.max(100, (int) ((long) pw * h / ph)); }
                    Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    bm.eraseColor(Color.WHITE);
                    p.render(bm, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    bm.compress(Bitmap.CompressFormat.JPEG, 85, bo);
                    bm.recycle();
                    JSObject r = new JSObject();
                    r.put("data", Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                    r.put("w", w);
                    r.put("h", h);
                    call.resolve(r);
                } catch (Throwable e) {
                    call.reject("render");
                } finally {
                    try { if (p != null) p.close(); } catch (Exception ignored) { }
                }
            }
        });
    }

    @PluginMethod
    public void pdfClose(PluginCall call) {
        getBridge().execute(() -> {
            closePdf();
            call.resolve();
        });
    }

    static Uri saveToDownloads(Context c, InputStream data, String name, String mime) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = c.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + ROOT);
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IllegalStateException("insert failed");
            try (OutputStream os = cr.openOutputStream(uri)) {
                if (os == null) throw new IllegalStateException("no stream");
                pump(data, os);
            } catch (Exception e) {
                try { cr.delete(uri, null, null); } catch (Exception ignored) { }
                throw e;
            }
            return uri;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), ROOT);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File f = new File(dir, name);
        int n = 2;
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        while (f.exists()) f = new File(dir, base + " (" + (n++) + ")" + ext);
        try (FileOutputStream os = new FileOutputStream(f)) { pump(data, os); }
        return FileProvider.getUriForFile(c, c.getPackageName() + ".fileprovider", f);
    }

    static void notifyDownload(Context c, Uri uri, String name, String mime) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(c, name.hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            channels(c);
            NotificationCompat.Builder b = new NotificationCompat.Builder(c, CH_DL)
                .setSmallIcon(c.getResources().getIdentifier("ic_stat_jomi", "drawable", c.getPackageName()))
                .setContentTitle("ডাউনলোড সম্পন্ন")
                .setContentText(name)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(name + "\nফোনের Download › " + ROOT + " ফোল্ডারে রাখা হয়েছে। খুলতে চাপুন।"))
                .setColor(0xFFC5A880)
                .setAutoCancel(true)
                .setContentIntent(pi);
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(("dl" + name).hashCode(), b.build());
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ scheduled app backup
    /** {on, every, hour, keep, notify, last} — saved, and the next alarm is set by the phone's clock. */
    @PluginMethod
    public void schedule(PluginCall call) {
        SharedPreferences.Editor e = prefs(getContext()).edit();
        e.putBoolean("on", call.getBoolean("on", true));
        e.putInt("every", Math.max(1, call.getInt("every", 1)));
        e.putInt("hour", call.getInt("hour", 21));
        e.putInt("keep", Math.max(1, call.getInt("keep", 7)));
        e.putBoolean("notify", call.getBoolean("notify", true));
        Double last = call.getDouble("last");
        if (last != null && last.longValue() > prefs(getContext()).getLong("last", 0)) e.putLong("last", last.longValue());
        e.apply();
        long at = arm(getContext());
        JSObject r = new JSObject();
        r.put("next", at);
        call.resolve(r);
    }

    @PluginMethod
    public void status(PluginCall call) {
        SharedPreferences p = prefs(getContext());
        JSObject r = new JSObject();
        r.put("last", p.getLong("last", 0));
        r.put("file", p.getString("file", ""));
        r.put("miss", p.getInt("miss", 0));
        r.put("next", p.getLong("next", 0));
        r.put("exact", canExact(getContext()));
        r.put("dlast", p.getLong("d_last", 0));
        r.put("dfolder", p.getString("d_folder", ""));
        r.put("dok", p.getInt("d_ok", 0));
        r.put("dfail", p.getInt("d_fail", 0));
        r.put("dnext", p.getLong("d_next", 0));
        r.put("dbusy", DocBackupService.running);
        r.put("dcuts", p.getInt("d_cuts", 0));
        call.resolve(r);
    }

    // ------------------------------------------------------------------ scheduled document PDF backup
    /** {on, every, hour, keep, notify, last} for the document PDF backup; the phone makes the PDFs at that time, even with the app closed. */
    @PluginMethod
    public void docSchedule(PluginCall call) {
        SharedPreferences p = prefs(getContext());
        SharedPreferences.Editor e = p.edit();
        e.putBoolean("d_on", call.getBoolean("on", true));
        e.putInt("d_every", Math.max(1, call.getInt("every", 7)));
        e.putInt("d_hour", call.getInt("hour", 22));
        e.putInt("d_keep", Math.max(1, call.getInt("keep", 3)));
        e.putBoolean("d_notify", call.getBoolean("notify", true));
        e.putBoolean("d_set", true);
        Double last = call.getDouble("last");
        if (last != null && last.longValue() > p.getLong("d_last", 0)) e.putLong("d_last", last.longValue()).remove("d_retry");
        e.apply();
        long at = armDoc(getContext());
        JSObject r = new JSObject();
        r.put("next", at);
        call.resolve(r);
    }

    /** The app itself is making the document PDFs right now, so the hidden page must not start as well. */
    static volatile boolean appDoc = false;

    @PluginMethod
    public void docApp(PluginCall call) {
        appDoc = Boolean.TRUE.equals(call.getBoolean("on", false));
        call.resolve();
    }

    static long nextDocTime(Context c) {
        SharedPreferences p = prefs(c);
        long last = p.getLong("d_last", 0), now = System.currentTimeMillis();
        Calendar k = Calendar.getInstance();
        if (last > 0) {
            k.setTimeInMillis(last);
            k.add(Calendar.DAY_OF_MONTH, p.getInt("d_every", 7));
        }
        k.set(Calendar.HOUR_OF_DAY, p.getInt("d_hour", 22));
        k.set(Calendar.MINUTE, 0);
        k.set(Calendar.SECOND, 0);
        k.set(Calendar.MILLISECOND, 0);
        long t = Math.max(k.getTimeInMillis(), p.getLong("d_retry", 0));
        return t <= now ? now + 60_000L : t;
    }

    static PendingIntent docAlarmIntent(Context c) {
        Intent i = new Intent(c, BackupReceiver.class).setAction("com.jomihisab.app.DOCBACKUP");
        return PendingIntent.getBroadcast(c, 7011, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static long armDoc(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = docAlarmIntent(c);
        if (am == null) return 0;
        am.cancel(pi);
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("d_set", false) || !p.getBoolean("d_on", true)) { p.edit().putLong("d_next", 0).apply(); return 0; }
        long at = nextDocTime(c);
        try {
            if (canExact(c)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (SecurityException se) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        }
        p.edit().putLong("d_next", at).apply();
        return at;
    }

    static String bnNum(int n) {
        String d = "০১২৩৪৫৬৭৮৯", s = String.valueOf(n);
        StringBuilder b = new StringBuilder();
        for (char ch : s.toCharArray()) b.append(ch >= '0' && ch <= '9' ? d.charAt(ch - '0') : ch);
        return b.toString();
    }

    static PendingIntent openApp(Context c, String page, int code) {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (i == null) return null;
        i.putExtra("jomi_open", page);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(c, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** The only message after a scheduled document backup: it is done. */
    static void notifyDoc(Context c, int ok, int fail) {
        try {
            channels(c);
            String body = bnNum(ok) + "টি PDF ফোনের Documents › " + ROOT + " › " + DOC_DIR + " ফোল্ডারে রাখা হয়েছে।"
                + (fail > 0 ? " " + bnNum(fail) + "টি PDF তৈরি হয়নি।" : "");
            NotificationCompat.Builder b = new NotificationCompat.Builder(c, CH_BK)
                .setSmallIcon(c.getResources().getIdentifier("ic_stat_jomi", "drawable", c.getPackageName()))
                .setContentTitle("ডকুমেন্ট PDF ব্যাকআপ নেওয়া হয়েছে")
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setColor(0xFFC5A880)
                .setAutoCancel(true);
            PendingIntent pi = openApp(c, "backup", 7012);
            if (pi != null) b.setContentIntent(pi);
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(7013, b.build());
        } catch (Exception ignored) { }
    }

    /** If the phone could not make the PDFs by itself, a tap opens the app and makes them there. */
    static void notifyDocFail(Context c) {
        try {
            channels(c);
            String body = "ফোন নিজে থেকে PDF তৈরি করতে পারেনি। এখানে চাপুন, অ্যাপ খুলে সব PDF তৈরি হবে।";
            NotificationCompat.Builder b = new NotificationCompat.Builder(c, CH_BK)
                .setSmallIcon(c.getResources().getIdentifier("ic_stat_jomi", "drawable", c.getPackageName()))
                .setContentTitle("ডকুমেন্ট PDF ব্যাকআপ হয়নি")
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setColor(0xFFC5A880)
                .setAutoCancel(true);
            PendingIntent pi = openApp(c, "docbackup", 7014);
            if (pi != null) b.setContentIntent(pi);
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(7013, b.build());
        } catch (Exception ignored) { }
    }

    @PluginMethod
    public void consumeOpen(PluginCall call) {
        JSObject r = new JSObject();
        r.put("page", pendingOpen == null ? "" : pendingOpen);
        pendingOpen = null;
        call.resolve(r);
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static boolean canExact(Context c) {
        if (Build.VERSION.SDK_INT < 31) return true;
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    static long nextTime(Context c) {
        SharedPreferences p = prefs(c);
        long last = p.getLong("last", 0), now = System.currentTimeMillis();
        if (last <= 0) return now + 60_000L;
        Calendar k = Calendar.getInstance();
        k.setTimeInMillis(last);
        k.add(Calendar.DAY_OF_MONTH, p.getInt("every", 1));
        k.set(Calendar.HOUR_OF_DAY, p.getInt("hour", 21));
        k.set(Calendar.MINUTE, 0);
        k.set(Calendar.SECOND, 0);
        k.set(Calendar.MILLISECOND, 0);
        long t = k.getTimeInMillis();
        return t <= now ? now + 60_000L : t;
    }

    static PendingIntent alarmIntent(Context c) {
        Intent i = new Intent(c, BackupReceiver.class).setAction("com.jomihisab.app.BACKUP");
        return PendingIntent.getBroadcast(c, 7001, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static long arm(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = alarmIntent(c);
        if (am == null) return 0;
        am.cancel(pi);
        if (!prefs(c).getBoolean("on", true)) { prefs(c).edit().putLong("next", 0).apply(); return 0; }
        long at = nextTime(c);
        try {
            if (canExact(c)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (SecurityException se) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        }
        prefs(c).edit().putLong("next", at).apply();
        return at;
    }

    /**
     * Makes one app backup in Documents/JomiHisab/অ্যাপ ব্যাকআপ/<date>/ from the phone's own copy.
     * Until the app has been opened once after the update from v2.0.27, that copy is still the old jomi-snap.json, copied as it is.
     * The file gets its real name only when it is complete.
     */
    static synchronized String runBackup(Context c) throws Exception {
        SnapStore s = store(c);
        boolean ready = s.ready();
        File snap = new File(c.getFilesDir(), SNAP);
        if (!ready && (!snap.exists() || snap.length() < 20)) return null;
        Calendar now = Calendar.getInstance();
        String st = new SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(now.getTime());
        File dir = new File(new File(new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), ROOT), APP_DIR), st);
        boolean had = dir.exists();
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String fn = "জমি-হিসাব-অ্যাপ-ব্যাকআপ_" + st + ".json";
        File part = new File(dir, fn + ".part"), out = new File(dir, fn);
        int miss = 0, recs = 1;
        try {
            if (ready) {
                SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
                iso.setTimeZone(TimeZone.getTimeZone("UTC"));
                SnapStore.Done d = s.compose(part, iso.format(now.getTime()));
                miss = d.missing.size();
                recs = d.recs;
            } else if (!copy(snap, part)) throw new IOException("copy");
            if (recs > 0 && !part.renameTo(out) && !copy(part, out)) throw new IOException("rename");
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            if (!had) del(dir);
            throw e;
        }
        //noinspection ResultOfMethodCallIgnored
        part.delete();
        if (recs == 0) { if (!had) del(dir); return null; }
        SharedPreferences p = prefs(c);
        p.edit().putLong("last", System.currentTimeMillis()).putString("file", st + "/" + fn).putInt("miss", miss).apply();
        prune(dir.getParentFile(), p.getInt("keep", 7));
        return st + "/" + fn;
    }

    static void prune(File parent, int keep) {
        String[] names = parent.list();
        if (names == null) return;
        List<String> ds = new ArrayList<>();
        for (String n : names) if (n.matches("\\d{4}-\\d\\d-\\d\\d_\\d{4}")) ds.add(n);
        Collections.sort(ds);
        for (int i = 0; i < ds.size() - keep; i++) del(new File(parent, ds.get(i)));
    }

    static void del(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File x : k) del(x);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    static void notifyBackup(Context c, String file) {
        try {
            channels(c);
            Intent i = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
            if (i == null) return;
            i.putExtra("jomi_open", "backup");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(c, 7002, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            String body = "ফোনের Documents › " + ROOT + " › " + APP_DIR + " ফোল্ডারে রাখা হয়েছে। ডাউনলোড করতে চাপুন।";
            NotificationCompat.Builder b = new NotificationCompat.Builder(c, CH_BK)
                .setSmallIcon(c.getResources().getIdentifier("ic_stat_jomi", "drawable", c.getPackageName()))
                .setContentTitle("অ্যাপ ব্যাকআপ নেওয়া হয়েছে")
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body + "\nফাইল: " + file))
                .setColor(0xFFC5A880)
                .setAutoCancel(true)
                .setContentIntent(pi);
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(7003, b.build());
        } catch (Exception ignored) { }
    }

    static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CH_BK, "অটো ব্যাকআপ", NotificationManager.IMPORTANCE_DEFAULT));
        nm.createNotificationChannel(new NotificationChannel(CH_DL, "ডাউনলোড", NotificationManager.IMPORTANCE_DEFAULT));
        NotificationChannel run = new NotificationChannel(CH_DOC_RUN, "PDF ব্যাকআপ চলছে", NotificationManager.IMPORTANCE_LOW);
        run.setShowBadge(false);
        nm.createNotificationChannel(run);
    }

    static String safe(String n) {
        n = n.replaceAll("[\\\\/:*?\"<>|\\n\\r]", "_").trim();
        return n.isEmpty() ? "file" : n;
    }
}
