package com.tinymacro;

interface IInputService {
    void destroy() = 16777114;
    void startRecording() = 1;
    void listen() = 9;
    int state() = 10;
    int recordings() = 11;
    int playRequests() = 12;
    long remaining() = 13;
    void startPlayback(int loops, float speed) = 2;
    int size() = 4;
    byte[] read(int offset) = 5;
    void clear() = 6;
    void append(in byte[] chunk) = 7;
    String lastError() = 8;
}
