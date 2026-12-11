package com.jomihisab.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Fires at the backup times (phone clock), after a restart and after an app update. */
public class BackupReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        final PendingResult pr = goAsync();
        final Context ctx = c.getApplicationContext();
        final String act = intent == null ? "" : String.valueOf(intent.getAction());
        new Thread(() -> {
            try {
                if ("com.jomihisab.app.BACKUP".equals(act) && JomiNativePlugin.prefs(ctx).getBoolean("on", true)
                        && System.currentTimeMillis() >= JomiNativePlugin.nextTime(ctx) - 120_000L) {
                    try {
                        String f = JomiNativePlugin.runBackup(ctx);
                        if (f != null && JomiNativePlugin.prefs(ctx).getBoolean("notify", true)) JomiNativePlugin.notifyBackup(ctx, f);
                    } catch (Exception ignored) { }
                }
                if ("com.jomihisab.app.DOCBACKUP".equals(act)) DocBackupService.startDue(ctx);
                JomiNativePlugin.arm(ctx);
                JomiNativePlugin.armDoc(ctx);
            } finally {
                pr.finish();
            }
        }).start();
    }
}
