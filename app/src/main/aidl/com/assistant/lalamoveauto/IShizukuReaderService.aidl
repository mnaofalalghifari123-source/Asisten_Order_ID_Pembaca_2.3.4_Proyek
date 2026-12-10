package com.assistant.lalamoveauto;

interface IShizukuReaderService {
    String dumpWindowTree(String targetPackage);
    int classifyCardPayment(int left, int top, int right, int bottom);
    boolean tap(float x, float y);
    boolean swipe(float x1, float y1, float x2, float y2, long durationMs);
    void destroy();
}
