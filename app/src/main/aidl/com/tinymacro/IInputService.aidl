package com.tinymacro;

interface IInputService {
    void destroy() = 16777114;
    void startRecording() = 1;
    void startPlayback(int loops, float speed) = 2;
    boolean isBusy() = 3;
    int size() = 4;
    byte[] read(int offset) = 5;
    void clear() = 6;
    void append(in byte[] chunk) = 7;
    String lastError() = 8;
}
