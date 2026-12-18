package io.github.sansscript.dexhere;

import android.content.AttributionSource;
import android.content.pm.ApplicationInfo;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * The privileged half of DeX Here. Runs as the shell user, started with
 *   CLASSPATH=<apk> app_process / io.github.sansscript.dexhere.DexServer
 * (by the app over its own wireless adb connection, or by hand from a PC).
 *
 * The shell user may start a Wi-Fi display session, mirror any display and inject input into any
 * display, which a normal app may not. The server hands its binder to the app through
 * ServerProvider whenever the app process (re)starts.
 *
 * The DeX display is mirrored straight into the activity's SurfaceView with a mirroring virtual
 * display (the call scrcpy uses on Android 14+), so there is no video encoding on the way: the
 * tablet composes the DeX desktop like any other window.
 */
public final class DexServer extends IDexService.Stub {
    static final String PACKAGE = "io.github.sansscript.dexhere";
    private static final String AUTHORITY = PACKAGE + ".server";
    private static final int SHELL_UID = 2000;

    private final Log log = new Log();
    private WirelessDex dex;
    private volatile int displayId = -1;
    private VirtualDisplay mirror;
    private Object inputManager;
    private Method injectMethod;
    private Method setDisplayIdMethod;
    private Surface lastSurface;
    private int lastWidth;
    private int lastHeight;
    private int lastDensity;
    private long[] restarts = new long[0];

    public static void main(String[] args) {
        Looper.prepareMainLooper();
        fakeActivityThread();
        DexServer server = new DexServer();
        server.log.i("DeX Here server started (uid " + android.os.Process.myUid() + ")");
        Thread announcer = new Thread(server::announceLoop, "DexHere-announce");
        announcer.setDaemon(true);
        announcer.start();
        Looper.loop();
    }

    /** Hands the binder to the app each time its process (re)starts. */
    private void announceLoop() {
        String lastPid = "";
        while (true) {
            String pid = pidOfApp();
            if (!pid.isEmpty() && !pid.equals(lastPid)) {
                if (announce()) lastPid = pid;
            } else if (pid.isEmpty()) {
                lastPid = "";
            }
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }

    private static String pidOfApp() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"pidof", PACKAGE});
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line = r.readLine();
                p.waitFor();
                return line == null ? "" : line.trim();
            }
        } catch (Exception e) {
            return "";
        }
    }

    private boolean announce() {
        try {
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            IBinder token = new Binder();
            Method getProvider = am.getClass().getMethod("getContentProviderExternal",
                    String.class, int.class, IBinder.class, String.class);
            Object holder = getProvider.invoke(am, AUTHORITY, 0, token, null);
            if (holder == null) {
                log.w("ServerProvider not found");
                return false;
            }
            Field f = holder.getClass().getDeclaredField("provider");
            f.setAccessible(true);
            Object provider = f.get(holder);
            Bundle extras = new Bundle();
            extras.putBinder("binder", asBinder());
            AttributionSource source = new AttributionSource.Builder(SHELL_UID).setPackageName("com.android.shell").build();
            Method call = provider.getClass().getMethod("call", AttributionSource.class, String.class,
                    String.class, String.class, Bundle.class);
            call.invoke(provider, source, AUTHORITY, "attach", null, extras);
            try {
                am.getClass().getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                        .invoke(am, AUTHORITY, token, 0);
            } catch (NoSuchMethodException ignored) {
            }
            log.i("Binder handed to the app");
            return true;
        } catch (Throwable t) {
            log.w("announce: " + t);
            return false;
        }
    }

    @Override
    public synchronized int start(Surface surface, int width, int height, int density) {
        try {
            lastSurface = surface;
            lastWidth = width;
            lastHeight = height;
            lastDensity = density;
            if (displayId < 0 || dex == null || dex.findDisplay() != displayId) {
                if (dex == null) {
                    dex = new WirelessDex(log);
                    dex.setOnClosed(() -> new Thread(this::restart, "DexHere-restart").start());
                }
                displayId = dex.start();
                if (displayId < 0) return -1;
                log.i("DeX display " + displayId);
            }
            shell("wm size " + width + "x" + height + " -d " + displayId);
            shell("wm density " + density + " -d " + displayId);
            attachSurface(surface, width, height);
            return displayId;
        } catch (Throwable t) {
            log.e("start: " + t);
            return -1;
        }
    }

    /** Samsung ended the session (it happens now and then): bring DeX back on the same surface. */
    private synchronized void restart() {
        detachSurface();
        displayId = -1;
        long now = System.currentTimeMillis();
        int recent = 0;
        for (long t : restarts) if (now - t < 60_000) recent++;
        if (recent >= 3) {
            log.e("DeX session keeps ending; not restarting again");
            return;
        }
        long[] next = new long[restarts.length + 1];
        System.arraycopy(restarts, 0, next, 0, restarts.length);
        next[restarts.length] = now;
        restarts = next;
        // Samsung can close the RTSP session while its display thread still owns port 7236.
        // Retrying immediately used to race that listener and crash system_server on One UI 9.
        // A short backoff gives Settings' display service time to tear the old session down;
        // WirelessDex also refuses to request another session while the port remains busy.
        try { Thread.sleep(Math.min(15_000L << recent, 60_000L)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        if (lastSurface == null || !lastSurface.isValid()) {
            log.w("Session ended; will restart when the app shows DeX again");
            return;
        }
        log.w("Session ended by Samsung; restarting");
        start(lastSurface, lastWidth, lastHeight, lastDensity);
    }

    @Override
    public synchronized void attachSurface(Surface surface, int width, int height) {
        detachSurface();
        if (displayId < 0) return;
        try {
            Method m = android.hardware.display.DisplayManager.class.getMethod("createVirtualDisplay",
                    String.class, int.class, int.class, int.class, Surface.class);
            mirror = (VirtualDisplay) m.invoke(null, "DexHere-mirror", width, height, displayId, surface);
            log.i("Mirroring display " + displayId + " at " + width + "x" + height);
        } catch (Throwable t) {
            log.e("mirror: " + t);
        }
    }

    @Override
    public synchronized void detachSurface() {
        if (mirror != null) {
            mirror.release();
            mirror = null;
        }
    }

    @Override
    public void injectMotion(MotionEvent event) {
        inject(event);
    }

    @Override
    public void injectKey(KeyEvent event) {
        inject(event);
    }

    private void inject(InputEvent event) {
        int id = displayId;
        if (id < 0) return;
        try {
            if (inputManager == null) {
                Class<?> cls = Class.forName("android.hardware.input.InputManagerGlobal");
                inputManager = cls.getMethod("getInstance").invoke(null);
                injectMethod = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
                setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
            }
            setDisplayIdMethod.invoke(event, id);
            injectMethod.invoke(inputManager, event, 0); // INJECT_INPUT_EVENT_MODE_ASYNC
        } catch (Throwable t) {
            log.e("inject: " + t);
        }
    }

    @Override
    public synchronized void stop() {
        lastSurface = null;
        detachSurface();
        if (displayId >= 0) {
            shell("wm size reset -d " + displayId);
            shell("wm density reset -d " + displayId);
        }
        if (dex != null) dex.stop();
        displayId = -1;
        log.i("DeX stopped");
    }

    @Override
    public void exit() {
        stop();
        new Thread(() -> {
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
            System.exit(0);
        }).start();
    }

    @Override
    public String log() {
        return log.dump();
    }

    @Override
    public int displayId() {
        return displayId;
    }

    private void shell(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream()))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append(' ');
            }
            int code = p.waitFor();
            if (code != 0) log.w(cmd + " -> " + code + " " + out);
        } catch (Exception e) {
            log.w(cmd + ": " + e);
        }
    }

    /**
     * app_process has no ActivityThread; some framework code (DisplayManagerGlobal on One UI) reads
     * its configuration. Same workaround as scrcpy / ScrcpyDex.
     */
    private static void fakeActivityThread() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Constructor<?> ctor = atClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object at = ctor.newInstance();
            Field current = atClass.getDeclaredField("sCurrentActivityThread");
            current.setAccessible(true);
            current.set(null, at);
            Field system = atClass.getDeclaredField("mSystemThread");
            system.setAccessible(true);
            system.setBoolean(at, true);
            try {
                Class<?> ccClass = Class.forName("android.app.ConfigurationController");
                Class<?> atiClass = Class.forName("android.app.ActivityThreadInternal");
                Constructor<?> cc = ccClass.getDeclaredConstructor(atiClass);
                cc.setAccessible(true);
                Field f = atClass.getDeclaredField("mConfigurationController");
                f.setAccessible(true);
                f.set(at, cc.newInstance(at));
            } catch (Throwable ignored) {
            }
            try {
                Class<?> bindClass = Class.forName("android.app.ActivityThread$AppBindData");
                Constructor<?> bc = bindClass.getDeclaredConstructor();
                bc.setAccessible(true);
                Object bind = bc.newInstance();
                ApplicationInfo info = new ApplicationInfo();
                info.packageName = "com.android.shell";
                Field ai = bindClass.getDeclaredField("appInfo");
                ai.setAccessible(true);
                ai.set(bind, info);
                Field bound = atClass.getDeclaredField("mBoundApplication");
                bound.setAccessible(true);
                bound.set(at, bind);
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            System.err.println("ActivityThread workaround failed: " + t);
        }
    }
}
