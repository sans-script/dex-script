package io.github.sansscript.dexhere;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.RemoteException;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.sansscript.dexhere.adb.AdbClient;
import io.github.sansscript.dexhere.adb.AdbKey;
import io.github.sansscript.dexhere.adb.AdbMdns;
import io.github.sansscript.dexhere.adb.AdbPairingClient;
import io.github.sansscript.dexhere.adb.PreferenceAdbKeyStore;

/**
 * Full-screen window that shows the DeX desktop. Touch, mouse and keys that reach it are sent to
 * the DeX display; the picture is the DeX display mirrored into the SurfaceView by DexServer.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, ServerProvider.Listener {
    private static final String ACTION_STOP = DexServer.PACKAGE + ".STOP";
    private static final String CHANNEL = "dex";

    // Fired by PairingAccessibilityService once it's read a host:port + code off Settings' own
    // pairing dialog; carries everything doPair() needs, no manual entry involved.
    static final String ACTION_AUTO_PAIR = DexServer.PACKAGE + ".AUTO_PAIR";
    static final String EXTRA_HOST = "host";
    static final String EXTRA_PORT = "port";
    static final String EXTRA_CODE = "code";

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private SurfaceView surfaceView;
    private TextView info;
    private ScrollView infoScroll;
    private SurfaceHolder holder;
    private int width;
    private int height;
    private boolean started;

    // Boot-log style status screen: a monospace, dmesg-like scroll of timestamped lines instead of
    // a single replaced message, so a stuck or failing start looks (and reads) like a Linux boot.
    // The real start() is almost instant on a warm server, so we hold the log on screen for at
    // least MIN_BOOT_MS to actually be readable instead of flashing by.
    private static final long MIN_BOOT_MS = 1800;
    private static final int COLOR_OK = Color.parseColor("#4CD964");
    private static final int COLOR_FAIL = Color.parseColor("#FF4D4D");
    private final SpannableStringBuilder bootLog = new SpannableStringBuilder();
    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private long bootStartMs;
    private String lastState = "";
    private Runnable pendingHide;

    // Wireless pairing (no PC needed): a small panel shown only while waiting for dexd, so
    // someone without a computer can still get going straight from Settings' own pairing-code
    // screen. PairingAccessibilityService reads the host:port + code off that screen itself and
    // fires ACTION_AUTO_PAIR; nothing is ever typed into this app. Ported ADB client/crypto does
    // the actual pairing and shell session (see adb/).
    private LinearLayout pairingPanel;
    private Button pairButton;
    private volatile boolean pairing;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        bootStartMs = SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getAttributes().layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        surfaceView.setOnTouchListener(this::onSurfaceTouch);
        surfaceView.setFocusable(true);
        surfaceView.setFocusableInTouchMode(true);
        root.addView(surfaceView, new FrameLayout.LayoutParams(-1, -1));

        info = new TextView(this);
        info.setTypeface(Typeface.MONOSPACE);
        info.setTextColor(Color.parseColor("#F2F2F2"));
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        info.setTextIsSelectable(true);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        info.setPadding(pad, pad, pad, pad);
        infoScroll = new ScrollView(this);
        infoScroll.setBackgroundColor(Color.BLACK);
        infoScroll.addView(info);
        root.addView(infoScroll, new FrameLayout.LayoutParams(-1, -1, Gravity.TOP));
        root.addView(buildPairingPanel(), new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);

        logBlock(null, "Classic DeX init\nstarting on " + Build.MODEL + " (API " + Build.VERSION.SDK_INT + ")");

        ServerProvider.addListener(this);
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        handleIntent(getIntent());
        refresh();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        if (ACTION_STOP.equals(intent.getAction())) {
            IDexService s = ServerProvider.server();
            worker.execute(() -> {
                try { if (s != null) s.exit(); } catch (RemoteException ignored) { }
            });
            getSystemService(NotificationManager.class).cancelAll();
            finishAndRemoveTask();
            return;
        }
        if (ACTION_AUTO_PAIR.equals(intent.getAction())) {
            String host = intent.getStringExtra(EXTRA_HOST);
            int port = intent.getIntExtra(EXTRA_PORT, -1);
            String code = intent.getStringExtra(EXTRA_CODE);
            if (host != null && port > 0 && code != null && !pairing) {
                pairing = true;
                worker.execute(() -> doPair(host, port, code));
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        requestFullscreenIfWindowed();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    /** With Samsung's own tablet DeX (desktop windowing) on, apps open as resizable windows: ask
     *  to fill the screen instead, like a native full-screen DeX. No-op outside multi-window. */
    private void requestFullscreenIfWindowed() {
        if (android.os.Build.VERSION.SDK_INT >= 35 && isInMultiWindowMode()) {
            try {
                requestFullscreenMode(Activity.FULLSCREEN_MODE_REQUEST_ENTER, null);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void hideSystemBars() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    protected void onDestroy() {
        ServerProvider.removeListener(this);
        if (isFinishing()) {
            // The app is really going away (explicit Stop, or swiped off Recents), not just
            // backgrounded: disconnect the Wireless DeX session for good. Leaving it connected
            // with nobody attached makes Samsung's own "Connected devices" screen think a display
            // is still plugged in, and disconnecting it from there (instead of through us) crashed
            // and rebooted the tablet once, since that session wasn't created through its normal
            // Miracast flow.
            IDexService s = ServerProvider.server();
            if (s != null) {
                new Thread(() -> {
                    try { s.exit(); } catch (RemoteException ignored) { }
                }).start();
            }
        }
        worker.shutdown();
        super.onDestroy();
    }

    @Override
    public void onServer(IDexService server) {
        if (server == null) {
            started = false;
            // Force the next refresh() to log this even if "no_server" was the last state logged
            // before: dexd dropping mid-session is worth its own boot-log line.
            lastState = "";
            cancelPendingHide();
        }
        refresh();
    }

    @Override
    public void surfaceCreated(SurfaceHolder h) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int w, int hgt) {
        holder = h;
        width = w;
        height = hgt;
        refresh();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        holder = null;
        IDexService s = ServerProvider.server();
        if (s != null) {
            try { s.detachSurface(); } catch (RemoteException ignored) { }
        }
    }

    /** Starts DeX or re-attaches the picture once both the server and the surface are ready. */
    private void refresh() {
        IDexService s = ServerProvider.server();
        if (s == null) {
            runOnUiThread(this::showPairingPanel);
            logStateOnce("no_server", null, getString(R.string.no_server, apkPath()));
            return;
        }
        if (holder == null || width == 0) return;
        runOnUiThread(this::hidePairingPanel);
        final SurfaceHolder h = holder;
        final int w = width;
        final int hh = height;
        // DeX at about 5/6 of the tablet's own density: a desktop-sized layout that stays readable.
        final int density = Math.round(getResources().getDisplayMetrics().densityDpi * 5f / 6f);
        worker.execute(() -> {
            try {
                // start() is cheap when DeX already runs: it resizes the DeX display to this
                // surface (so touch coordinates match one to one) and mirrors into it again.
                if (!started) logStateOnce("starting", null, getString(R.string.starting));
                int id = s.start(h.getSurface(), w, hh, density);
                if (id >= 0) {
                    started = true;
                    logStateOnce("ready", "ok", "Classic DeX ready (display id=" + id + ")");
                    runOnUiThread(() -> { postNotification(); scheduleHide(); });
                } else {
                    String log = s.log();
                    lastState = ""; // a fresh failure dump is always worth a new line
                    runOnUiThread(this::cancelPendingHide);
                    logBlock("fail", getString(R.string.start_failed, log));
                }
            } catch (RemoteException e) {
                lastState = "";
                runOnUiThread(this::cancelPendingHide);
                logBlock("fail", getString(R.string.start_failed, e.toString()));
            }
        });
    }

    private String apkPath() {
        return getApplicationInfo().sourceDir;
    }

    /**
     * Appends a dmesg-timestamped line (or block of lines) to the boot log and shows it. tag is
     * null for a plain in-progress line, or "ok"/"fail" to color a "[ OK ]"/"[FAIL]" marker right
     * after the timestamp, the way Ubuntu's own boot log marks a finished step.
     */
    private void logBlock(String tag, String text) {
        double t = (SystemClock.elapsedRealtime() - bootStartMs) / 1000.0;
        String[] lines = text.split("\n", -1);
        bootLog.append(String.format(Locale.US, "[%10.6f] ", t));
        if (tag != null) {
            int tagStart = bootLog.length();
            bootLog.append("ok".equals(tag) ? "[ OK ]" : "[FAIL]");
            bootLog.setSpan(new ForegroundColorSpan("ok".equals(tag) ? COLOR_OK : COLOR_FAIL),
                    tagStart, bootLog.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            bootLog.append(' ');
        }
        bootLog.append(lines[0]).append('\n');
        for (int i = 1; i < lines.length; i++) {
            bootLog.append(lines[i]).append('\n');
        }
        runOnUiThread(() -> {
            info.setText(bootLog);
            infoScroll.setVisibility(View.VISIBLE);
            infoScroll.post(() -> infoScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    /** Like logBlock, but skips re-logging the same status on every refresh() re-entry. */
    private void logStateOnce(String key, String tag, String text) {
        if (key.equals(lastState)) return;
        lastState = key;
        logBlock(tag, text);
    }

    private void hideInfo() {
        infoScroll.setVisibility(View.GONE);
        hidePairingPanel();
        surfaceView.requestFocus();
    }

    /** Builds (but doesn't show) the Wi-Fi pairing panel; refresh() shows it only in no_server.
     *  Just one button: nothing to type, PairingAccessibilityService reads the host:port and code
     *  straight off Settings' own pairing screen and fires ACTION_AUTO_PAIR back at this activity. */
    private LinearLayout buildPairingPanel() {
        int pad = (int) (16 * getResources().getDisplayMetrics().density);

        pairButton = new Button(this);
        pairButton.setText(getString(R.string.pair_auto_button));
        pairButton.setOnClickListener(v -> onAutoPairButtonClick());

        pairingPanel = new LinearLayout(this);
        pairingPanel.setOrientation(LinearLayout.VERTICAL);
        pairingPanel.setBackgroundColor(Color.BLACK);
        pairingPanel.setPadding(pad, pad, pad, pad);
        pairingPanel.addView(pairButton);
        pairingPanel.setVisibility(View.GONE);
        return pairingPanel;
    }

    private void showPairingPanel() {
        pairingPanel.setVisibility(View.VISIBLE);
    }

    private void hidePairingPanel() {
        pairingPanel.setVisibility(View.GONE);
    }

    private boolean isPairingAccessibilityServiceEnabled() {
        String expected = getPackageName() + "/" + PairingAccessibilityService.class.getName();
        String enabled = android.provider.Settings.Secure.getString(getContentResolver(),
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return enabled != null && enabled.contains(expected);
    }

    /** First tap (service not yet on) sends the user to turn it on; once it's on, every tap just
     *  opens Developer options, since from there it's two taps Settings itself draws and this
     *  service reads on its own. */
    private void onAutoPairButtonClick() {
        if (!isPairingAccessibilityServiceEnabled()) {
            logBlock(null, getString(R.string.pair_enable_accessibility, getString(R.string.accessibility_service_label)));
            startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } else {
            logBlock(null, getString(R.string.pair_open_dev_options));
            startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        }
    }

    private AdbKey adbKey() {
        return new AdbKey(new PreferenceAdbKeyStore(getSharedPreferences("dexhere_adbkey", MODE_PRIVATE)), "dexhere");
    }

    private void doPair(String host, int port, String code) {
        logBlock(null, getString(R.string.pair_pairing, host, port));
        AdbKey key;
        try {
            key = adbKey();
            boolean ok;
            try (AdbPairingClient pairingClient = new AdbPairingClient(host, port, code, key)) {
                ok = pairingClient.start();
            }
            if (!ok) {
                logBlock("fail", getString(R.string.pair_failed_handshake));
                pairing = false;
                return;
            }
        } catch (Exception e) {
            // AdbInvalidPairingCodeException isn't declared `throws` on the Kotlin side (Kotlin
            // has no checked exceptions), so javac won't let a Java try-catch name it specifically
            // here; an instanceof check gets the same "wrong code" message.
            boolean badCode = e instanceof io.github.sansscript.dexhere.adb.AdbInvalidPairingCodeException;
            logBlock("fail", badCode ? getString(R.string.pair_bad_code) : getString(R.string.pair_error, e.toString()));
            pairing = false;
            return;
        }
        logBlock("ok", getString(R.string.pair_paired, host));
        connectAndStart(host, key);
    }

    /** After pairing, finds the (separate) wireless-debugging connect port via mDNS and runs the
     *  same dexd start command the PC flow uses, over our own in-process adb shell session. */
    private void connectAndStart(String host, AdbKey key) {
        logBlock(null, getString(R.string.pair_discovering));
        final Object lock = new Object();
        final int[] portHolder = {-1};
        AdbMdns mdns = new AdbMdns(this, AdbMdns.TLS_CONNECT, p -> {
            synchronized (lock) {
                if (p > 0 && portHolder[0] < 0) {
                    portHolder[0] = p;
                    lock.notifyAll();
                }
            }
            return kotlin.Unit.INSTANCE;
        });
        mdns.start();
        synchronized (lock) {
            if (portHolder[0] < 0) {
                try { lock.wait(8000); } catch (InterruptedException ignored) { }
            }
        }
        mdns.stop();
        int port = portHolder[0];
        if (port < 0) {
            logBlock("fail", getString(R.string.pair_no_connect_port));
            pairing = false;
            return;
        }
        logBlock(null, getString(R.string.pair_connecting, host, port));
        try (AdbClient client = new AdbClient(host, port, key)) {
            client.connect();
            String cmd = "CLASSPATH=" + apkPath()
                    + " nohup app_process / io.github.sansscript.dexhere.DexServer >/dev/null 2>&1 &";
            client.shellCommand(cmd, null);
            logBlock("ok", getString(R.string.pair_started));
        } catch (Exception e) {
            logBlock("fail", getString(R.string.pair_connect_error, e.toString()));
        }
        pairing = false;
    }

    /** Hides the boot log only after it has been visible for at least MIN_BOOT_MS. */
    private void scheduleHide() {
        cancelPendingHide();
        long elapsed = SystemClock.elapsedRealtime() - bootStartMs;
        long delay = Math.max(0, MIN_BOOT_MS - elapsed);
        pendingHide = this::hideInfo;
        mainHandler.postDelayed(pendingHide, delay);
    }

    private void cancelPendingHide() {
        if (pendingHide != null) {
            mainHandler.removeCallbacks(pendingHide);
            pendingHide = null;
        }
    }

    private void postNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, MainActivity.class).setAction(ACTION_STOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent po = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(getString(R.string.running))
                .setContentIntent(po)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, getString(R.string.stop), pi).build())
                .build();
        nm.notify(1, n);
    }

    private boolean onSurfaceTouch(View v, MotionEvent e) {
        IDexService s = ServerProvider.server();
        if (s == null || !started) return false;
        try {
            s.injectMotion(MotionEvent.obtain(e));
        } catch (RemoteException ignored) {
        }
        return true;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent e) {
        IDexService s = ServerProvider.server();
        if (s != null && started) {
            try {
                s.injectMotion(MotionEvent.obtain(e));
                return true;
            } catch (RemoteException ignored) {
            }
        }
        return super.onGenericMotionEvent(e);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        boolean system = code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE || code == KeyEvent.KEYCODE_POWER;
        IDexService s = ServerProvider.server();
        if (!system && s != null && started) {
            try {
                s.injectKey(new KeyEvent(e));
                return true;
            } catch (RemoteException ignored) {
            }
        }
        return super.dispatchKeyEvent(e);
    }
}
