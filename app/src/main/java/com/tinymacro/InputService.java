package com.tinymacro;

import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

/** Runs in a Shizuku process with shell rights, so it can use /dev/input directly. */
public class InputService extends IInputService.Stub {
    private static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3;
    private static final int KEY_VOLUMEDOWN = 114, KEY_VOLUMEUP = 115, BTN_TOUCH = 0x14a;
    private static final int ABS_MT_SLOT = 0x2f, ABS_MT_TRACKING_ID = 0x39;
    /** Saved event: long micros, byte device, short type, short code, int value. */
    private static final int RECORD = 17, CHUNK = RECORD * 4000;
    private final int timeSize = android.os.Process.is64Bit() ? 16 : 8;
    private final int eventSize = timeSize + 8;

    private final ByteArrayOutputStream data = new ByteArrayOutputStream();
    private static final int IDLE = 0, RECORDING = 1, PLAYING = 2;
    private volatile int state = IDLE, recordings, playRequests;
    private volatile boolean stop, listening;
    private volatile long loopEnds;
    private volatile String error = "";

    public InputService() {}

    public void destroy() { System.exit(0); }
    public int state() { return state; }
    public int recordings() { return recordings; }
    public int playRequests() { return playRequests; }
    public String lastError() { return error; }
    /** Milliseconds left of the current loop. */
    public long remaining() {
        return state == PLAYING ? Math.max(0, (loopEnds - SystemClock.elapsedRealtimeNanos()) / 1_000_000) : 0;
    }
    public synchronized int size() { return data.size(); }
    public synchronized void clear() { data.reset(); }
    public synchronized void append(byte[] c) { data.write(c, 0, c.length); }
    public synchronized byte[] read(int offset) {
        byte[] all = data.toByteArray();
        return Arrays.copyOfRange(all, offset, Math.min(all.length, offset + CHUNK));
    }

    /** Watches the hardware for the whole life of the helper, so Volume Up works anywhere. */
    public synchronized void listen() {
        if (listening) return;
        listening = true;
        new Thread(() -> {
            try { watch(); }
            catch (Exception e) { error = "Cannot read input: " + e; }
            finally { listening = false; }
        }).start();
    }

    public synchronized void startRecording() {
        if (state != IDLE) return;
        error = "";
        data.reset();
        mark();
        state = RECORDING;
    }

    /**
     * An empty entry at the start and end of a recording, so waiting before the first input
     * and after the last one is replayed too. Same clock as the input event times.
     */
    private void mark() {
        save(System.currentTimeMillis() * 1000, 255, (short) 0x7fff, (short) 0, 0);
    }

    private synchronized void stopCurrent() {
        if (state == RECORDING) { mark(); state = IDLE; recordings++; }
        else if (state == PLAYING) stop = true;
        else playRequests++; // idle: the app starts playback with its current settings
    }

    private void watch() throws Exception {
        List<FileDescriptor> fds = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        String[] names = new File("/dev/input").list();
        if (names == null) throw new IOException("cannot list /dev/input");
        String failed = "";
        for (String name : names) {
            if (!name.startsWith("event")) continue;
            try {
                fds.add(Os.open("/dev/input/" + name, OsConstants.O_RDONLY | OsConstants.O_NONBLOCK, 0));
                ids.add(Integer.parseInt(name.substring(5)));
            } catch (Exception e) { failed = name + ": " + e.getMessage(); }
        }
        if (fds.isEmpty()) throw new IOException("no readable input devices. " + failed);
        StructPollfd[] polls = new StructPollfd[fds.size()];
        for (int i = 0; i < polls.length; i++) {
            polls[i] = new StructPollfd();
            polls[i].fd = fds.get(i);
            polls[i].events = (short) OsConstants.POLLIN;
        }
        byte[] buf = new byte[eventSize * 64];
        while (true) {
            if (Os.poll(polls, 100) <= 0) continue;
            for (int i = 0; i < polls.length; i++) {
                if ((polls[i].revents & OsConstants.POLLIN) == 0) continue;
                int n = Os.read(fds.get(i), buf, 0, buf.length);
                ByteBuffer b = ByteBuffer.wrap(buf, 0, n).order(ByteOrder.nativeOrder());
                while (b.remaining() >= eventSize) {
                    long sec = timeSize == 16 ? b.getLong() : b.getInt();
                    long usec = timeSize == 16 ? b.getLong() : b.getInt();
                    short type = b.getShort(), code = b.getShort();
                    int value = b.getInt();
                    if (type == EV_KEY && (code == KEY_VOLUMEDOWN || code == KEY_VOLUMEUP)) {
                        if (value == 1 && code == KEY_VOLUMEUP) startRecording();
                        if (value == 1 && code == KEY_VOLUMEDOWN) stopCurrent();
                        continue; // control keys are never saved
                    }
                    if (state == RECORDING) save(sec * 1_000_000 + usec, ids.get(i), type, code, value);
                }
            }
        }
    }

    private synchronized void save(long t, int dev, short type, short code, int value) {
        ByteBuffer r = ByteBuffer.allocate(RECORD);
        r.putLong(t).put((byte) dev).putShort(type).putShort(code).putInt(value);
        data.write(r.array(), 0, RECORD);
    }

    public synchronized void startPlayback(int loops, float speed) {
        if (state != IDLE || data.size() == 0) return;
        byte[] macro = data.toByteArray();
        ByteBuffer times = ByteBuffer.wrap(macro);
        long length = (long) ((times.getLong(macro.length - RECORD) - times.getLong(0)) * 1000 / speed);
        loopEnds = SystemClock.elapsedRealtimeNanos() + length;
        state = PLAYING; stop = false; error = "";
        new Thread(() -> {
            Player player = null;
            try {
                player = new Player();
                for (int i = 0; loops == 0 ? !stop : i < loops && !stop; i++) {
                    loopEnds = SystemClock.elapsedRealtimeNanos() + length;
                    play(macro, speed, player);
                    player.cancel(); // never carry a held finger into the next round
                    pause(SystemClock.elapsedRealtimeNanos() + 20_000_000L);
                }
            } catch (Exception e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                error = "Playback failed: " + cause;
            } finally {
                if (player != null) {
                    try { player.cancel(); } catch (Exception e) { error = "Cleanup failed: " + e; }
                }
                state = IDLE;
            }
        }).start();
    }

    private void play(byte[] macro, float speed, Player player) throws Exception {
        ByteBuffer m = ByteBuffer.wrap(macro);
        long first = -1, start = SystemClock.elapsedRealtimeNanos();
        while (m.remaining() >= RECORD && !stop) {
            long t = m.getLong();
            int dev = m.get() & 0xff;
            short type = m.getShort(), code = m.getShort();
            int value = m.getInt();
            if (first < 0) first = t;
            pause(start + (long) ((t - first) * 1000 / speed));
            if (stop) return;
            player.feed(dev, type, code, value);
        }
    }

    private void pause(long until) {
        long left;
        while (!stop && (left = until - SystemClock.elapsedRealtimeNanos()) > 0) {
            try { Thread.sleep(Math.min(left / 1_000_000, 50), (int) (left % 1_000_000)); }
            catch (InterruptedException e) { return; }
        }
    }
}
