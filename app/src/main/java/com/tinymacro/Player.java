package com.tinymacro;

import android.os.IBinder;
import android.os.SystemClock;
import android.view.*;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.*;
import java.util.regex.*;

/**
 * Turns recorded raw events back into touches and injects them through Android's input
 * service. Writing to /dev/input is blocked on many phones; injecting is not.
 */
class Player {
    private static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3;
    private static final int SLOT = 0x2f, X = 0x35, Y = 0x36, ID = 0x39;

    private static class Finger {
        int x, y, id = -1;
        int pointer = -1; // Android pointer id while the finger is down on screen
    }

    private static class Screen {
        int maxX, maxY, slot;
        final TreeMap<Integer, Finger> fingers = new TreeMap<>();
    }

    private final Map<Integer, Screen> screens = new HashMap<>();
    private final List<Finger> down = new ArrayList<>();
    private final Object manager;
    private final Method inject;
    private int width, height, rotation;
    private long downTime;

    Player() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "input");
        manager = Class.forName("android.hardware.input.IInputManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        inject = Class.forName("android.hardware.input.IInputManager")
                .getMethod("injectInputEvent", InputEvent.class, int.class);
        readScreenSize();
        readTouchRanges();
    }

    private static List<String> run(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            for (String line; (line = r.readLine()) != null; ) lines.add(line);
        }
        p.waitFor();
        return lines;
    }

    /** An "Override size" line comes after the physical one and wins. */
    private void readScreenSize() throws Exception {
        Pattern size = Pattern.compile("size: (\\d+)x(\\d+)");
        for (String line : run("wm", "size")) {
            Matcher m = size.matcher(line);
            if (m.find()) {
                width = Integer.parseInt(m.group(1));
                height = Integer.parseInt(m.group(2));
            }
        }
        if (width == 0) throw new IllegalStateException("could not read the screen size");
    }

    private void readTouchRanges() throws Exception {
        Pattern device = Pattern.compile("/dev/input/event(\\d+)");
        Pattern axis = Pattern.compile("(0035|0036)\\s+: value \\d+, min \\d+, max (\\d+)");
        int current = -1;
        for (String line : run("getevent", "-p")) {
            Matcher d = device.matcher(line);
            if (d.find()) current = Integer.parseInt(d.group(1));
            Matcher a = axis.matcher(line);
            if (current >= 0 && a.find()) {
                Screen s = screens.computeIfAbsent(current, k -> new Screen());
                if (a.group(1).equals("0035")) s.maxX = Integer.parseInt(a.group(2));
                else s.maxY = Integer.parseInt(a.group(2));
            }
        }
        if (screens.isEmpty()) throw new IllegalStateException("no touchscreen found");
    }

    void feed(int dev, int type, int code, int value) throws Exception {
        Screen s = screens.get(dev);
        if (type == EV_KEY) { key(code, value); return; }
        if (s == null) return;
        if (type == EV_ABS) {
            if (code == SLOT) { s.slot = value; return; }
            Finger f = s.fingers.computeIfAbsent(s.slot, k -> new Finger());
            if (code == X) f.x = value;
            else if (code == Y) f.y = value;
            else if (code == ID) f.id = value;
        } else if (type == EV_SYN && code == 0) {
            frame(s);
        }
    }

    /** One hardware frame: lift fingers, then move the rest, then add new ones. */
    private void frame(Screen s) throws Exception {
        for (Finger f : s.fingers.values()) {
            if (f.pointer >= 0 && f.id == -1) {
                touch(s, down.size() == 1 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_POINTER_UP,
                        down.indexOf(f));
                down.remove(f);
                f.pointer = -1;
            }
        }
        if (!down.isEmpty()) touch(s, MotionEvent.ACTION_MOVE, 0);
        for (Finger f : s.fingers.values()) {
            if (f.pointer < 0 && f.id != -1) {
                int pointer = 0;
                while (used(pointer)) pointer++;
                f.pointer = pointer;
                down.add(f);
                if (down.size() == 1) {
                    downTime = SystemClock.uptimeMillis();
                    rotation = rotation();
                }
                touch(s, down.size() == 1 ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_POINTER_DOWN,
                        down.size() - 1);
            }
        }
    }

    private boolean used(int pointer) {
        for (Finger f : down) if (f.pointer == pointer) return true;
        return false;
    }

    private static int rotation() {
        try {
            Class<?> c = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object global = c.getMethod("getInstance").invoke(null);
            Display d = (Display) c.getMethod("getRealDisplay", int.class).invoke(global, 0);
            return d.getRotation();
        } catch (Exception e) {
            return Surface.ROTATION_0;
        }
    }

    private void touch(Screen s, int action, int index) throws Exception {
        int n = down.size();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            Finger f = down.get(i);
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = f.pointer;
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            // panel units to pixels, held upright
            float x = f.x * (float) width / (s.maxX + 1);
            float y = f.y * (float) height / (s.maxY + 1);
            coords[i] = new MotionEvent.PointerCoords();
            if (rotation == Surface.ROTATION_90) { coords[i].x = y; coords[i].y = width - x; }
            else if (rotation == Surface.ROTATION_180) { coords[i].x = width - x; coords[i].y = height - y; }
            else if (rotation == Surface.ROTATION_270) { coords[i].x = height - y; coords[i].y = x; }
            else { coords[i].x = x; coords[i].y = y; }
            coords[i].pressure = action == MotionEvent.ACTION_UP ? 0 : 1;
            coords[i].size = 1;
        }
        send(MotionEvent.obtain(downTime, SystemClock.uptimeMillis(),
                action | (index << MotionEvent.ACTION_POINTER_INDEX_SHIFT), n, props, coords,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0));
    }

    /** Hardware buttons other than volume. Linux codes on the left. */
    private void key(int code, int value) throws Exception {
        int key;
        if (code == 116) key = KeyEvent.KEYCODE_POWER;
        else if (code == 158) key = KeyEvent.KEYCODE_BACK;
        else if (code == 172) key = KeyEvent.KEYCODE_HOME;
        else if (code == 580) key = KeyEvent.KEYCODE_APP_SWITCH;
        else return;
        if (value > 1) return;
        long now = SystemClock.uptimeMillis();
        send(new KeyEvent(now, now, value == 1 ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, key, 0));
    }

    /** Releases anything still held. */
    void cancel() throws Exception {
        if (!down.isEmpty()) {
            touch(screens.values().iterator().next(), MotionEvent.ACTION_CANCEL, 0);
        }
        down.clear();
        for (Screen s : screens.values()) { s.fingers.clear(); s.slot = 0; }
    }

    private void send(InputEvent event) throws Exception {
        if (!(Boolean) inject.invoke(manager, event, 0)) {
            throw new IllegalStateException("Android rejected the touch");
        }
    }
}
