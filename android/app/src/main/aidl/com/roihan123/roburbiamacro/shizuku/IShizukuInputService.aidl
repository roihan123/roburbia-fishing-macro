package com.roihan123.roburbiamacro.shizuku;

interface IShizukuInputService {
    void destroy() = 16777114;
    boolean touchDown(float x, float y) = 1;
    boolean touchUp(float x, float y) = 2;
    boolean tap(float x, float y, long holdMs) = 3;
    void forceRelease() = 4;
    boolean isReady() = 5;
}
