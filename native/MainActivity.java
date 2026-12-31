package com.jomihisab.app;

import android.content.Intent;
import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(JomiNativePlugin.class);
        take(getIntent());
        super.onCreate(savedInstanceState);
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
