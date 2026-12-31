package com.jomihisab.app;

import android.content.Intent;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    private int barBottom;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(JomiNativePlugin.class);
        take(getIntent());
        super.onCreate(savedInstanceState);
        keepAboveKeyboard((ViewGroup) getBridge().getWebView().getParent());
    }

    /**
     * The page ends where the status bar, the navigation bar and the keyboard begin. Since Android 15 the phone no longer
     * makes the page shorter by itself when the keyboard opens, so it is done here (adjustMarginsForEdgeToEdge is off).
     */
    private void keepAboveKeyboard(final ViewGroup box) {
        ViewCompat.setOnApplyWindowInsetsListener(box, (v, all) -> {
            Insets bars = all.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            barBottom = bars.bottom;
            int keyboard = Build.VERSION.SDK_INT >= 30 ? all.getInsets(WindowInsetsCompat.Type.ime()).bottom : covered(v);
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, keyboard));
            return WindowInsetsCompat.CONSUMED;
        });
        if (Build.VERSION.SDK_INT < 30) {
            box.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
                int k = covered(box);
                int bottom = Math.max(barBottom, k);
                if (box.getPaddingBottom() != bottom) box.setPadding(box.getPaddingLeft(), box.getPaddingTop(), box.getPaddingRight(), bottom);
            });
        }
    }

    /** Older phones: how much of the bottom the keyboard covers, 0 when the phone has already made room for it. */
    private int covered(View v) {
        Rect r = new Rect();
        v.getWindowVisibleDisplayFrame(r);
        int[] at = new int[2];
        v.getLocationOnScreen(at);
        int c = at[1] + v.getHeight() - r.bottom;
        return v.getHeight() > 0 && c > 100 * getResources().getDisplayMetrics().density ? c : 0;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        take(intent);
    }

    @Override
    public void onStart() {
        super.onStart();
        JomiNativePlugin.onScreen = true;
    }

    @Override
    public void onStop() {
        super.onStop();
        JomiNativePlugin.onScreen = false;
    }

    private void take(Intent i) {
        if (i != null && i.getStringExtra("jomi_open") != null) {
            JomiNativePlugin.pendingOpen = i.getStringExtra("jomi_open");
            i.removeExtra("jomi_open");
        }
    }
}
