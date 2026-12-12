package com.tinymacro;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.*;
import rikka.shizuku.Shizuku;

/** Collects the two permissions, then hands over to the floating island. */
public class MainActivity extends Activity {
    private TextView status;
    private final Shizuku.OnRequestPermissionResultListener permission = (c, r) -> check();
    private final Shizuku.OnBinderReceivedListener received = this::check;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad * 2, pad, pad);
        status = new TextView(this);
        root.addView(status);
        Button retry = new Button(this);
        retry.setText("Continue");
        retry.setOnClickListener(v -> {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } else check();
        });
        root.addView(retry);
        setContentView(root);
        Shizuku.addRequestPermissionResultListener(permission);
        Shizuku.addBinderReceivedListenerSticky(received);
    }

    @Override protected void onResume() {
        super.onResume();
        check();
    }

    private void check() {
        if (isFinishing()) return;
        if (!Settings.canDrawOverlays(this)) {
            status.setText("Tap Continue and allow TinyMacro to display over other apps.");
        } else if (!Shizuku.pingBinder()) {
            status.setText("Shizuku is not running. Start it, then tap Continue.");
        } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            status.setText("Allow TinyMacro in Shizuku, then tap Continue.");
            Shizuku.requestPermission(1);
        } else {
            startForegroundService(new Intent(this, IslandService.class));
            finish();
        }
    }

    @Override protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permission);
        Shizuku.removeBinderReceivedListener(received);
        super.onDestroy();
    }
}
