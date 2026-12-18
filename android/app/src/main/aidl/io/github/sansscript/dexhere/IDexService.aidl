package io.github.sansscript.dexhere;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

// Implemented by DexServer, which runs as the shell user (started with app_process).
interface IDexService {
    // Ends the DeX session and the server process.
    void exit() = 9;

    // Starts the loopback Wireless DeX session (if not running), sizes the DeX display to
    // width x height at density and mirrors it into surface. Returns the DeX display id, or -1.
    int start(in Surface surface, int width, int height, int density) = 1;

    // Mirrors the running DeX display into a new surface (activity came back to the front).
    void attachSurface(in Surface surface, int width, int height) = 2;

    // Stops mirroring; the DeX session keeps running.
    void detachSurface() = 3;

    oneway void injectMotion(in MotionEvent event) = 4;

    oneway void injectKey(in KeyEvent event) = 5;

    // Ends the DeX session: apps move back to the tablet screen.
    void stop() = 6;

    String log() = 7;

    int displayId() = 8;
}
