package com.tinymacro;

import android.app.Activity;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.*;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import java.io.*;
import java.nio.file.Files;
import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private IInputService service;
    private TextView status;
    private EditText name, loops, speed;
    private File recordingTo;
    private boolean counting;

    private final ServiceConnection connection = new ServiceConnection() {
        public void onServiceConnected(ComponentName c, IBinder b) {
            service = IInputService.Stub.asInterface(b);
            status.setText("Ready. Volume Down stops recording and playback.");
        }
        public void onServiceDisconnected(ComponentName c) {
            service = null;
            status.setText("Helper disconnected. Reopen the app.");
        }
    };
    private final Shizuku.OnRequestPermissionResultListener permission = (code, result) -> connect();
    private final Shizuku.OnBinderReceivedListener received = this::connect;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad * 2, pad, pad);
        status = new TextView(this);
        status.setText("Start Shizuku, then open this app.");
        root.addView(status);
        name = field(root, "Macro name", "macro1", InputType.TYPE_CLASS_TEXT);
        loops = field(root, "Repeats (0 = until stopped)", "1", InputType.TYPE_CLASS_NUMBER);
        speed = field(root, "Speed (2 = twice as fast)", "1",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        button(root, "Record", v -> countdown(this::record));
        button(root, "Play", v -> countdown(this::play));
        setContentView(root);
        Shizuku.addRequestPermissionResultListener(permission);
        Shizuku.addBinderReceivedListenerSticky(received);
    }

    private EditText field(LinearLayout root, String label, String value, int type) {
        TextView t = new TextView(this);
        t.setText(label);
        root.addView(t);
        EditText e = new EditText(this);
        e.setInputType(type);
        e.setText(value);
        root.addView(e);
        return e;
    }

    private void button(LinearLayout root, String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(l);
        root.addView(b);
    }

    private void connect() {
        if (service != null || !Shizuku.pingBinder()) return;
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            if (!Shizuku.shouldShowRequestPermissionRationale()) Shizuku.requestPermission(1);
            else status.setText("Allow TinyMacro in the Shizuku app.");
            return;
        }
        Shizuku.bindUserService(new Shizuku.UserServiceArgs(
                new ComponentName(getPackageName(), InputService.class.getName()))
                .daemon(false).processNameSuffix("input").version(1), connection);
    }

    /** Three seconds to switch to the app you want to automate. */
    private void countdown(Runnable then) {
        if (service == null) { connect(); return; }
        if (counting) return;
        counting = true;
        for (int i = 0; i < 3; i++) {
            int left = 3 - i;
            handler.postDelayed(() -> Toast.makeText(this, "Starting in " + left, Toast.LENGTH_SHORT).show(), i * 1000L);
        }
        moveTaskToBack(true);
        handler.postDelayed(() -> { counting = false; then.run(); }, 3000);
    }

    private File file() {
        String n = name.getText().toString().replaceAll("[^A-Za-z0-9_-]", "");
        return new File(getFilesDir(), (n.isEmpty() ? "macro1" : n) + ".bin");
    }

    private void record() {
        try {
            if (service.isBusy()) return;
            recordingTo = file();
            service.startRecording();
            handler.postDelayed(this::saveWhenDone, 300);
        } catch (RemoteException e) { status.setText(e.toString()); }
    }

    private void saveWhenDone() {
        if (service == null || recordingTo == null) return;
        try {
            if (service.isBusy()) { handler.postDelayed(this::saveWhenDone, 300); return; }
            String error = service.lastError();
            if (!error.isEmpty()) { status.setText(error); recordingTo = null; return; }
            int size = service.size();
            try (FileOutputStream out = new FileOutputStream(recordingTo)) {
                for (int at = 0; at < size; ) {
                    byte[] chunk = service.read(at);
                    out.write(chunk);
                    at += chunk.length;
                }
            }
            status.setText("Saved " + size / 17 + " events to " + recordingTo.getName());
            recordingTo = null;
        } catch (Exception e) { status.setText(e.toString()); }
    }

    private void play() {
        try {
            if (service.isBusy()) return;
            byte[] all = Files.readAllBytes(file().toPath());
            service.clear();
            for (int at = 0; at < all.length; at += 68000) {
                service.append(java.util.Arrays.copyOfRange(all, at, Math.min(all.length, at + 68000)));
            }
            int n = Integer.parseInt(loops.getText().toString());
            float s = Float.parseFloat(speed.getText().toString());
            service.startPlayback(n, s > 0 ? s : 1);
        } catch (Exception e) { status.setText("Cannot play: " + e); }
    }

    @Override protected void onResume() {
        super.onResume();
        saveWhenDone();
        try {
            if (service != null && !service.lastError().isEmpty()) status.setText(service.lastError());
        } catch (RemoteException e) { status.setText(e.toString()); }
    }

    @Override protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permission);
        Shizuku.removeBinderReceivedListener(received);
        super.onDestroy();
    }
}
