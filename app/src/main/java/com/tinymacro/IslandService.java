package com.tinymacro;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.file.Files;
import java.util.Arrays;
import rikka.shizuku.Shizuku;

/** The floating island. Stays in the foreground so Android does not freeze the app. */
public class IslandService extends Service {
    private static final float[] SPEEDS = {1f, 2f, 0.5f};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager windows;
    private WindowManager.LayoutParams params;
    private LinearLayout island, panel;
    private TextView pill;
    private IInputService input;
    private Shizuku.UserServiceArgs args;
    private int loops, speed, saved, played, lastState, countdown;
    private Button repeat;
    private GridLayout keypad;
    private TextView typedView;
    private LinearLayout entry;
    private String typed = "";
    private String message = "Connecting to Shizuku…", shownError = "";
    private long messageUntil, recordStart; // 0 means the message stays

    private final ServiceConnection connection = new ServiceConnection() {
        public void onServiceConnected(ComponentName c, IBinder b) {
            input = IInputService.Stub.asInterface(b);
            try {
                input.listen();
                saved = input.recordings();
                played = input.playRequests();
                message = "Ready";
            } catch (RemoteException e) { show(e.toString()); }
        }
        public void onServiceDisconnected(ComponentName c) {
            input = null;
            message = "Helper stopped. Quit and reopen.";
            messageUntil = 0;
        }
    };

    /** A passing message; the island goes back to "Ready" afterwards. */
    private void show(String text) {
        message = text;
        messageUntil = SystemClock.elapsedRealtime() + (text.contains("failed") || text.contains("Cannot") ? 8000 : 3000);
    }

    private static String clock(long ms) {
        return String.format(java.util.Locale.ROOT, "%d:%02d.%d", ms / 60000, ms / 1000 % 60, ms / 100 % 10);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("island", "Floating controls",
                NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "island")
                .setContentTitle("TinyMacro is running")
                .setSmallIcon(android.R.drawable.ic_media_play).build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else startForeground(1, n);

        build();
        args = new Shizuku.UserServiceArgs(new ComponentName(getPackageName(), InputService.class.getName()))
                .daemon(false).processNameSuffix("input").version(6);
        try { Shizuku.bindUserService(args, connection); }
        catch (Exception e) { message = "Shizuku error: " + e.getMessage(); }
        handler.post(tick);
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private void build() {
        windows = getSystemService(WindowManager.class);
        island = new LinearLayout(this);
        island.setOrientation(LinearLayout.VERTICAL);
        island.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(20, 20, 24));
        bg.setCornerRadius(dp(22));
        island.setBackground(bg);

        pill = new TextView(this);
        pill.setTextColor(Color.WHITE);
        pill.setTextSize(16);
        pill.setGravity(Gravity.CENTER);
        pill.setMaxWidth(dp(260));
        pill.setMinWidth(dp(150));
        pill.setPadding(dp(6), dp(8), dp(6), dp(8));
        island.addView(pill, new LinearLayout.LayoutParams(-1, -2)); // the whole top bar is tappable

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setVisibility(View.GONE);
        button("● Record", v -> startCountdown());
        button("▶ Play", v -> play());
        loops = getSharedPreferences("settings", MODE_PRIVATE).getInt("loops", 1);
        repeat = button(repeatLabel(), v -> showKeypad(true));
        button("Speed: 1×", v -> {
            speed = (speed + 1) % SPEEDS.length;
            ((Button) v).setText("Speed: " + (SPEEDS[speed] == 0.5f ? "0.5" : "" + (int) SPEEDS[speed]) + "×");
        });
        button("▲ Hide menu", v -> panel.setVisibility(View.GONE));
        button("✕ Quit", v -> stopSelf());
        island.addView(panel);
        buildKeypad();

        params = new WindowManager.LayoutParams(-2, -2,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = dp(40);

        // drag to move, tap to expand or collapse
        pill.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startX, startY;
            boolean moved;
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    downX = e.getRawX(); downY = e.getRawY();
                    startX = params.x; startY = params.y; moved = false;
                } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                    float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                    if (Math.abs(dx) > dp(8) || Math.abs(dy) > dp(8)) moved = true;
                    if (moved) {
                        params.x = startX + (int) dx; params.y = startY + (int) dy;
                        windows.updateViewLayout(island, params);
                    }
                } else if (e.getAction() == MotionEvent.ACTION_UP && !moved) {
                    boolean open = panel.getVisibility() == View.VISIBLE || entry.getVisibility() == View.VISIBLE;
                    entry.setVisibility(View.GONE);
                    panel.setVisibility(open ? View.GONE : View.VISIBLE);
                }
                return true;
            }
        });
        windows.addView(island, params);
    }

    private String repeatLabel() { return "Repeat: " + (loops == 0 ? "∞" : loops + "×"); }

    /** Own number pad: an overlay that takes keyboard focus would get in the way of other apps. */
    private void buildKeypad() {
        entry = new LinearLayout(this);
        entry.setOrientation(LinearLayout.VERTICAL);
        entry.setVisibility(View.GONE);
        typedView = new TextView(this);
        typedView.setTextColor(Color.WHITE);
        typedView.setTextSize(18);
        typedView.setGravity(Gravity.CENTER);
        entry.addView(typedView);
        keypad = new GridLayout(this);
        keypad.setColumnCount(3);
        for (String k : new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "⌫", "0", "OK", "∞", "Cancel"}) {
            Button b = new Button(this);
            b.setText(k);
            b.setAllCaps(false);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setOnClickListener(v -> press(k));
            keypad.addView(b, new ViewGroup.LayoutParams(dp(68), -2));
        }
        entry.addView(keypad);
        island.addView(entry);
    }

    private void showKeypad(boolean show) {
        typed = "";
        typedView.setText("Loops: type a number");
        entry.setVisibility(show ? View.VISIBLE : View.GONE);
        panel.setVisibility(show ? View.GONE : View.VISIBLE);
    }

    private void press(String k) {
        if (k.equals("Cancel")) { showKeypad(false); return; }
        if (k.equals("∞")) { setLoops(0); return; }
        if (k.equals("OK")) {
            int n = typed.isEmpty() ? 0 : Integer.parseInt(typed);
            if (n > 0) setLoops(n); else showKeypad(false);
            return;
        }
        if (k.equals("⌫")) {
            if (!typed.isEmpty()) typed = typed.substring(0, typed.length() - 1);
        } else if (typed.length() < 6) typed += k;
        typedView.setText("Loops: " + typed);
    }

    private void setLoops(int n) {
        loops = n;
        getSharedPreferences("settings", MODE_PRIVATE).edit().putInt("loops", n).apply();
        repeat.setText(repeatLabel());
        showKeypad(false);
    }

    private Button button(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        panel.addView(b, new LinearLayout.LayoutParams(dp(180), -2));
        return b;
    }

    /** While recording or playing, touches go straight through the island to the app below. */
    private void passThrough(boolean on) {
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | (on ? WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE : 0);
        if (params.flags == flags) return;
        params.flags = flags;
        params.alpha = on ? 0.7f : 1f; // Android blocks pass-through touches above 0.8
        if (on) {
            panel.setVisibility(View.GONE);
            entry.setVisibility(View.GONE);
        }
        windows.updateViewLayout(island, params);
    }

    private void startCountdown() {
        if (input == null || countdown > 0) return;
        panel.setVisibility(View.GONE);
        countdown = 3;
        handler.postDelayed(countDown, 1000);
    }

    private final Runnable countDown = new Runnable() {
        public void run() {
            if (--countdown > 0) { handler.postDelayed(this, 1000); return; }
            try { if (input != null) input.startRecording(); }
            catch (RemoteException e) { show(e.toString()); }
        }
    };

    private final Runnable tick = new Runnable() {
        public void run() {
            int state = 0;
            try {
                if (input != null) {
                    state = input.state();
                    if (input.recordings() != saved) save();
                    int requests = input.playRequests();
                    if (requests != played) {
                        played = requests;
                        if (countdown > 0) { // Volume Down during the countdown cancels it
                            countdown = 0;
                            handler.removeCallbacks(countDown);
                        } else play();
                    }
                    String error = input.lastError();
                    if (!error.equals(shownError)) {
                        shownError = error;
                        if (!error.isEmpty()) show(error);
                    } else if (lastState == 2 && state == 0 && error.isEmpty()) show("Playback done");
                }
            } catch (Exception e) { show(e.toString()); }
            long now = SystemClock.elapsedRealtime();
            if (state == 1 && lastState != 1) recordStart = now;
            if (messageUntil != 0 && now > messageUntil) { message = "Ready"; messageUntil = 0; }
            lastState = state;
            passThrough(state != 0);
            String text = message;
            if (countdown > 0) text = "Recording in " + countdown;
            else if (state == 1) text = "● REC " + clock(now - recordStart);
            else if (state == 2) {
                try { text = "▶ " + clock(input.remaining()); }
                catch (Exception e) { text = "▶ Playing"; }
            }
            pill.setText(text);
            handler.postDelayed(this, 100);
        }
    };

    private File file() { return new File(getFilesDir(), "macro1.bin"); }

    private void save() throws Exception {
        int size = input.size();
        boolean hasInput = size > 2 * 17; // more than the start and end marks
        if (hasInput) {
            try (FileOutputStream out = new FileOutputStream(file())) {
                for (int at = 0; at < size; ) {
                    byte[] chunk = input.read(at);
                    out.write(chunk);
                    at += chunk.length;
                }
            }
        }
        saved = input.recordings();
        show(hasInput ? "Saved " + (size / 17 - 2) + " events" : "Recorded nothing");
    }

    private void play() {
        if (input == null) return;
        panel.setVisibility(View.GONE);
        try {
            if (!file().exists()) { show("Record something first"); return; }
            byte[] all = Files.readAllBytes(file().toPath());
            input.clear();
            for (int at = 0; at < all.length; at += 68000) {
                input.append(Arrays.copyOfRange(all, at, Math.min(all.length, at + 68000)));
            }
            message = "Ready";
            messageUntil = 0;
            shownError = "";
            // let the finger that pressed Play leave the screen first
            handler.postDelayed(() -> {
                try { if (input != null) input.startPlayback(loops, SPEEDS[speed]); }
                catch (RemoteException e) { show(e.toString()); }
            }, 500);
        } catch (Exception e) { show("Cannot play: " + e); }
    }

    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        windows.removeView(island);
        try { Shizuku.unbindUserService(args, connection, true); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
