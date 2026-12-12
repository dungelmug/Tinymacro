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
    private static final int KEY_VOLUMEDOWN = 114, BTN_TOUCH = 0x14a;
    private static final int ABS_MT_SLOT = 0x2f, ABS_MT_TRACKING_ID = 0x39;
    /** Saved event: long micros, byte device, short type, short code, int value. */
    private static final int RECORD = 17, CHUNK = RECORD * 4000;
    private final int timeSize = android.os.Process.is64Bit() ? 16 : 8;
    private final int eventSize = timeSize + 8;

    private final ByteArrayOutputStream data = new ByteArrayOutputStream();
    private volatile boolean busy, stop;
    private volatile String error = "";

    public InputService() {}

    public void destroy() { System.exit(0); }
    public boolean isBusy() { return busy; }
    public String lastError() { return error; }
    public synchronized int size() { return data.size(); }
    public synchronized void clear() { data.reset(); }
    public synchronized void append(byte[] c) { data.write(c, 0, c.length); }
    public synchronized byte[] read(int offset) {
        byte[] all = data.toByteArray();
        return Arrays.copyOfRange(all, offset, Math.min(all.length, offset + CHUNK));
    }

    public synchronized void startRecording() {
        if (busy) return;
        busy = true; stop = false; error = ""; data.reset();
        new Thread(() -> {
            try { watch(true); }
            catch (Exception e) { error = "Record failed: " + e; }
            finally { busy = false; }
        }).start();
    }

    /** Reads every input device until Volume Down is pressed (or playback ends). */
    private void watch(boolean save) throws Exception {
        List<FileDescriptor> fds = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        String[] names = new File("/dev/input").list();
        if (names == null) throw new IOException("cannot list /dev/input");
        for (String name : names) {
            if (!name.startsWith("event")) continue;
            try {
                fds.add(Os.open("/dev/input/" + name, OsConstants.O_RDONLY | OsConstants.O_NONBLOCK, 0));
                ids.add(Integer.parseInt(name.substring(5)));
            } catch (Exception e) { error = "Cannot read " + name + ": " + e.getMessage(); }
        }
        if (fds.isEmpty()) throw new IOException("no readable input devices. " + error);
        error = "";
        StructPollfd[] polls = new StructPollfd[fds.size()];
        for (int i = 0; i < polls.length; i++) {
            polls[i] = new StructPollfd();
            polls[i].fd = fds.get(i);
            polls[i].events = (short) OsConstants.POLLIN;
        }
        byte[] buf = new byte[eventSize * 64];
        try {
            while (!stop) {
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
                        if (type == EV_KEY && code == KEY_VOLUMEDOWN) {
                            if (value == 1) stop = true;
                            continue; // the stop key is never saved
                        }
                        if (save) save(sec * 1_000_000 + usec, ids.get(i), type, code, value);
                    }
                }
            }
        } finally {
            for (FileDescriptor fd : fds) Os.close(fd);
        }
    }

    private synchronized void save(long t, int dev, short type, short code, int value) {
        ByteBuffer r = ByteBuffer.allocate(RECORD);
        r.putLong(t).put((byte) dev).putShort(type).putShort(code).putInt(value);
        data.write(r.array(), 0, RECORD);
    }

    public synchronized void startPlayback(int loops, float speed) {
        if (busy || data.size() == 0) return;
        busy = true; stop = false; error = "";
        byte[] macro = data.toByteArray();
        Thread watcher = new Thread(() -> {
            try { watch(false); } catch (Exception e) { error = "Stop key unavailable: " + e; }
        });
        watcher.start();
        new Thread(() -> {
            Map<Integer, FileDescriptor> out = new HashMap<>();
            Map<Integer, Set<Integer>> touching = new HashMap<>();
            try {
                for (int i = 0; loops == 0 ? !stop : i < loops && !stop; i++) {
                    play(macro, speed, out, touching);
                    pause(SystemClock.elapsedRealtimeNanos() + 500_000_000L);
                }
            } catch (Exception e) {
                error = "Playback failed: " + e;
            } finally {
                release(out, touching);
                stop = true;
                try { watcher.join(); } catch (InterruptedException ignored) {}
                busy = false;
            }
        }).start();
    }

    private void play(byte[] macro, float speed, Map<Integer, FileDescriptor> out,
                      Map<Integer, Set<Integer>> touching) throws Exception {
        ByteBuffer m = ByteBuffer.wrap(macro);
        long first = -1, start = SystemClock.elapsedRealtimeNanos();
        Map<Integer, Integer> slots = new HashMap<>();
        while (m.remaining() >= RECORD && !stop) {
            long t = m.getLong();
            int dev = m.get() & 0xff;
            short type = m.getShort(), code = m.getShort();
            int value = m.getInt();
            if (first < 0) first = t;
            pause(start + (long) ((t - first) * 1000 / speed));
            if (stop) return;
            FileDescriptor fd = out.get(dev);
            if (fd == null) {
                fd = Os.open("/dev/input/event" + dev, OsConstants.O_WRONLY, 0);
                out.put(dev, fd);
            }
            write(fd, type, code, value);
            if (type == EV_ABS && code == ABS_MT_SLOT) slots.put(dev, value);
            if (type == EV_ABS && code == ABS_MT_TRACKING_ID) {
                Set<Integer> s = touching.computeIfAbsent(dev, k -> new HashSet<>());
                int slot = slots.getOrDefault(dev, 0);
                if (value == -1) s.remove(slot); else s.add(slot);
            }
        }
    }

    private void pause(long until) {
        long left;
        while (!stop && (left = until - SystemClock.elapsedRealtimeNanos()) > 0) {
            try { Thread.sleep(Math.min(left / 1_000_000, 50), (int) (left % 1_000_000)); }
            catch (InterruptedException e) { return; }
        }
    }

    private void write(FileDescriptor fd, int type, int code, int value) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(eventSize).order(ByteOrder.nativeOrder());
        b.position(timeSize); // the kernel fills in the time
        b.putShort((short) type).putShort((short) code).putInt(value);
        Os.write(fd, b.array(), 0, eventSize);
    }

    /** Lifts any finger still down, so stopping early cannot leave the screen stuck. */
    private void release(Map<Integer, FileDescriptor> out, Map<Integer, Set<Integer>> touching) {
        for (Map.Entry<Integer, FileDescriptor> e : out.entrySet()) {
            try {
                Set<Integer> s = touching.get(e.getKey());
                if (s != null && !s.isEmpty()) {
                    for (int slot : s) {
                        write(e.getValue(), EV_ABS, ABS_MT_SLOT, slot);
                        write(e.getValue(), EV_ABS, ABS_MT_TRACKING_ID, -1);
                    }
                    write(e.getValue(), EV_KEY, BTN_TOUCH, 0);
                    write(e.getValue(), EV_SYN, 0, 0);
                }
                Os.close(e.getValue());
            } catch (Exception ex) { error = "Cleanup failed: " + ex; }
        }
    }
}
