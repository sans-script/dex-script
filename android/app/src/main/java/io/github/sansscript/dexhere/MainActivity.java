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
import android.view.inputmethod.EditorInfo;
import android.text.InputType;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Full-screen window that shows the DeX desktop. Touch, mouse and keys that reach it are sent to
 * the DeX display; the picture is the DeX display mirrored into the SurfaceView by DexServer.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, ServerProvider.Listener {
    private static final String ACTION_STOP = DexServer.PACKAGE + ".STOP";
    private static final String CHANNEL = "dex";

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

    // Wireless pairing (no PC needed): a one-line shell prompt shown only while waiting for dexd,
    // styled like the rest of this boot-log screen rather than buttons/fields, so it never breaks
    // the terminal look. Typing "auto" drives PairingAccessibilityService (it reads the host:port
    // and code off Settings' own pairing screen itself); typing "manual" asks for them the same
    // way a Linux shell would, one prompt at a time. AutoPairWorker (shared with the service) does
    // the actual pairing and shell session.
    private LinearLayout pairingPanel;
    private TextView shellPrompt;
    private EditText shellInput;
    private int pairStep; // 0 = choose auto/manual, 1 = awaiting host:port, 2 = awaiting code
    private String pendingHost;
    private int pendingPort;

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

    /** Builds (but doesn't show) the Wi-Fi pairing prompt; refresh() shows it only in no_server.
     *  One line, styled exactly like the boot log above it (same monospace font and colors), no
     *  buttons or extra fields: the user types "auto" or "manual" the way they'd answer a Linux
     *  shell prompt, and (for manual) host:port then the code on the lines after that. */
    private LinearLayout buildPairingPanel() {
        int pad = (int) (12 * getResources().getDisplayMetrics().density);

        shellPrompt = new TextView(this);
        shellPrompt.setTypeface(Typeface.MONOSPACE);
        shellPrompt.setTextColor(Color.parseColor("#F2F2F2"));
        shellPrompt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        shellPrompt.setText(promptForStep(0));

        shellInput = new EditText(this);
        shellInput.setTypeface(Typeface.MONOSPACE);
        shellInput.setTextColor(Color.parseColor("#F2F2F2"));
        shellInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        shellInput.setBackground(null);
        shellInput.setPadding(0, 0, 0, 0);
        shellInput.setSingleLine(true);
        shellInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        shellInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        shellInput.setOnEditorActionListener((v, actionId, event) -> {
            boolean enterKey = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_NULL || enterKey) {
                onShellLine(shellInput.getText().toString());
                return true;
            }
            return false;
        });

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(shellPrompt, new LinearLayout.LayoutParams(-2, -2));
        row.addView(shellInput, new LinearLayout.LayoutParams(0, -2, 1f));

        pairingPanel = new LinearLayout(this);
        pairingPanel.setOrientation(LinearLayout.VERTICAL);
        pairingPanel.setBackgroundColor(Color.BLACK);
        pairingPanel.setPadding(pad, pad, pad, pad);
        pairingPanel.addView(row);
        pairingPanel.setVisibility(View.GONE);
        return pairingPanel;
    }

    private String promptForStep(int step) {
        switch (step) {
            case 1: return "host:port> ";
            case 2: return "code> ";
            default: return "pair [auto/manual]> ";
        }
    }

    private void showPairingPanel() {
        pairingPanel.setVisibility(View.VISIBLE);
    }

    private void hidePairingPanel() {
        pairingPanel.setVisibility(View.GONE);
    }

    /** Handles one line the user typed at the pairing prompt, the way a shell reads stdin: echoes
     *  it into the boot log first, then advances the tiny auto/manual/host:port/code state
     *  machine the prompt label (shellPrompt) reflects. */
    private void onShellLine(String raw) {
        String line = raw.trim();
        logBlock(null, shellPrompt.getText().toString() + line);
        shellInput.setText("");
        switch (pairStep) {
            case 0: {
                String cmd = line.toLowerCase(Locale.US);
                if (cmd.isEmpty() || cmd.equals("auto")) {
                    onAutoPairCommand();
                } else if (cmd.equals("manual")) {
                    pairStep = 1;
                    shellPrompt.setText(promptForStep(1));
                } else {
                    logBlock("fail", "pair: unknown command '" + line + "', type auto or manual");
                }
                break;
            }
            case 1: {
                int idx = line.lastIndexOf(':');
                int port = -1;
                if (idx > 0) {
                    try {
                        port = Integer.parseInt(line.substring(idx + 1));
                    } catch (NumberFormatException ignored) {
                        port = -1;
                    }
                }
                if (port <= 0) {
                    logBlock("fail", "pair: expected host:port, e.g. 192.168.1.5:41235");
                    break;
                }
                pendingHost = line.substring(0, idx);
                pendingPort = port;
                pairStep = 2;
                shellPrompt.setText(promptForStep(2));
                break;
            }
            case 2: {
                if (!line.matches("\\d{6}")) {
                    logBlock("fail", "pair: code must be 6 digits");
                    break;
                }
                String host = pendingHost;
                int port = pendingPort;
                pairStep = 0;
                shellPrompt.setText(promptForStep(0));
                worker.execute(() -> AutoPairWorker.run(getApplicationContext(), host, port, line, this::logBlock));
                break;
            }
            default:
                pairStep = 0;
                shellPrompt.setText(promptForStep(0));
        }
    }

    private boolean isPairingAccessibilityServiceEnabled() {
        String expected = getPackageName() + "/" + PairingAccessibilityService.class.getName();
        String enabled = android.provider.Settings.Secure.getString(getContentResolver(),
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return enabled != null && enabled.contains(expected);
    }

    /** First time (service not yet on) sends the user to turn it on; once it's on, every "auto"
     *  just opens Developer options, since from there it's two taps Settings itself draws and
     *  PairingAccessibilityService reads on its own, with no further typing in this app. */
    private void onAutoPairCommand() {
        if (!isPairingAccessibilityServiceEnabled()) {
            logBlock(null, getString(R.string.pair_enable_accessibility, getString(R.string.accessibility_service_label)));
            startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } else {
            logBlock(null, getString(R.string.pair_open_dev_options));
            startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        }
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
