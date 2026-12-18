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
    private View homeLayout;
    private View homeContent;
    private View settingsContent;
    private TextView statusText;
    private TextView setupStepsText;
    private TextView brandText;
    private TextView accessStateText;
    private android.widget.Button connectButton;
    private TextView detailsButton;
    private boolean showDetails;
    private SurfaceHolder holder;
    private int width;
    private int height;
    private volatile boolean started;
    private volatile boolean startInProgress;
    private volatile boolean startFailed;

    // Diagnostic log stays available behind "Detalhes"; the normal screen uses native DeviceDefault
    // controls and keeps setup steps readable without exposing shell commands.
    private static final long MIN_BOOT_MS = 1800;
    private static final int COLOR_OK = Color.parseColor("#4CD964");
    private static final int COLOR_FAIL = Color.parseColor("#FF4D4D");
    private final SpannableStringBuilder bootLog = new SpannableStringBuilder();
    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private long bootStartMs;
    private String lastState = "";
    private Runnable pendingHide;

    // Optional manual pairing fallback. The default path uses the single primary action and the
    // scoped accessibility service to read Settings' pairing dialog.
    private LinearLayout pairingPanel;
    private TextView pairingPrompt;
    private EditText pairingInput;
    private int pairStep; // 1 = awaiting host:port, 2 = awaiting code
    private String pendingHost;
    private int pendingPort;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // Android 15+ enforces edge-to-edge for modern targets. Setup/settings are normal app
        // screens, so keep their content below the status bar and above navigation; only the
        // actual DeX desktop switches to immersive mode once it starts.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(true);
        }
        bootStartMs = SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getAttributes().layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(themeColor(android.R.attr.colorBackground, Color.WHITE));
        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        surfaceView.setOnTouchListener(this::onSurfaceTouch);
        surfaceView.setFocusable(true);
        surfaceView.setFocusableInTouchMode(true);
        surfaceView.setVisibility(View.GONE);
        root.addView(surfaceView, new FrameLayout.LayoutParams(-1, -1));

        info = new TextView(this);
        info.setTypeface(Typeface.MONOSPACE);
        info.setTextColor(themeColor(android.R.attr.textColorSecondary, Color.GRAY));
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        info.setTextIsSelectable(true);
        int pad = dp(16);
        info.setPadding(pad, pad, pad, pad);
        infoScroll = new ScrollView(this);
        infoScroll.setBackgroundColor(themeColor(android.R.attr.colorBackground, Color.WHITE));
        infoScroll.addView(info);
        infoScroll.setVisibility(View.GONE);
        homeLayout = buildHome();
        root.addView(homeLayout, new FrameLayout.LayoutParams(-1, -1));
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
        if (started) {
            hideSystemBars();
            requestFullscreenIfWindowed();
        } else {
            showSystemBars();
            showPairingPanel();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && started) hideSystemBars();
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

    private void showSystemBars() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) c.show(WindowInsets.Type.systemBars());
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int themeColor(int attr, int fallback) {
        TypedValue value = new TypedValue();
        if (!getTheme().resolveAttribute(attr, value, true)) return fallback;
        if (value.type >= TypedValue.TYPE_FIRST_COLOR_INT && value.type <= TypedValue.TYPE_LAST_COLOR_INT) return value.data;
        if (value.resourceId != 0) {
            try { return getResources().getColor(value.resourceId, getTheme()); }
            catch (RuntimeException ignored) { }
        }
        return fallback;
    }

    private TextView label(String value, float size, int color, boolean medium) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        v.setTextColor(color);
        if (medium) v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return v;
    }

    private android.graphics.drawable.GradientDrawable rounded(int color, float radius) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        boolean night = (getResources().getConfiguration().uiMode & 0x30) == 0x20;
        d.setStroke(dp(1), night ? Color.rgb(67, 67, 75) : Color.rgb(207, 209, 216));
        return d;
    }

    private View buildHome() {
        int ink = themeColor(android.R.attr.textColorPrimary, Color.BLACK);
        int muted = themeColor(android.R.attr.textColorSecondary, Color.DKGRAY);
        int accent = themeColor(android.R.attr.colorAccent, Color.parseColor("#E8792B"));
        boolean night = (getResources().getConfiguration().uiMode & 0x30) == 0x20;
        int cardColor = night ? Color.rgb(45, 45, 52) : Color.rgb(229, 230, 235);
        int pad = dp(24);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(themeColor(android.R.attr.colorBackground, Color.WHITE));
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(pad, dp(28), pad, dp(28));
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));

        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(themeColor(android.R.attr.colorBackground, Color.WHITE));
        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(pad, dp(12), pad, dp(12));
        brandText = label("DeX", 24, accent, false);
        brandText.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        toolbar.addView(brandText, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView settings = label(getString(R.string.settings_title), 14, muted, true);
        settings.setPadding(dp(12), dp(8), 0, dp(8));
        settings.setOnClickListener(v -> {
            boolean showSettings = settingsContent.getVisibility() != View.VISIBLE;
            homeContent.setVisibility(showSettings ? View.GONE : View.VISIBLE);
            settingsContent.setVisibility(showSettings ? View.VISIBLE : View.GONE);
            settings.setText(showSettings ? getString(R.string.back) : getString(R.string.settings_title));
        });
        toolbar.addView(settings);
        screen.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
        homeContent = scroll;
        screen.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        settingsContent = buildSettingsContent(muted, ink, cardColor);
        settingsContent.setVisibility(View.GONE);
        screen.addView(settingsContent, new LinearLayout.LayoutParams(-1, 0, 1f));

        TextView product = label(getString(R.string.product_subtitle), 16, muted, false);
        product.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams productLp = new LinearLayout.LayoutParams(-2, -2);
        productLp.topMargin = dp(2);
        page.addView(product, productLp);

        statusText = label(getString(R.string.status_ready), 13, accent, true);
        statusText.setPadding(0, dp(4), 0, dp(4));
        statusText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(-2, -2);
        statusLp.topMargin = dp(24);
        page.addView(statusText, statusLp);

        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(28), dp(24), dp(28), dp(24));
        hero.setBackground(rounded(cardColor, 28));
        int contentWidth = Math.min(dp(760), getResources().getDisplayMetrics().widthPixels - 2 * pad);
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(contentWidth, -2);
        heroLp.topMargin = dp(20);
        heroLp.gravity = Gravity.CENTER_HORIZONTAL;
        page.addView(hero, heroLp);

        TextView heroTitle = label(getString(R.string.home_title), 30, ink, false);
        heroTitle.setGravity(Gravity.CENTER);
        hero.addView(heroTitle);
        TextView body = label(getString(R.string.home_description), 15, muted, false);
        body.setGravity(Gravity.CENTER);
        body.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(-1, -2);
        bodyLp.topMargin = dp(10);
        hero.addView(body, bodyLp);

        connectButton = new android.widget.Button(this);
        connectButton.setAllCaps(false);
        connectButton.setOnClickListener(v -> onAutoPairCommand());
        LinearLayout.LayoutParams buttonLp = new LinearLayout.LayoutParams(Math.min(dp(380), contentWidth), -2);
        buttonLp.topMargin = dp(22);
        buttonLp.gravity = Gravity.CENTER_HORIZONTAL;
        hero.addView(connectButton, buttonLp);

        LinearLayout setupCard = new LinearLayout(this);
        setupCard.setOrientation(LinearLayout.VERTICAL);
        setupCard.setPadding(dp(24), dp(22), dp(24), dp(22));
        setupCard.setBackground(rounded(cardColor, 28));
        LinearLayout.LayoutParams setupCardLp = new LinearLayout.LayoutParams(contentWidth, -2);
        setupCardLp.topMargin = dp(26);
        setupCardLp.gravity = Gravity.CENTER_HORIZONTAL;
        page.addView(setupCard, setupCardLp);

        TextView setupTitle = label(getString(R.string.setup_title), 18, ink, true);
        setupTitle.setGravity(Gravity.CENTER);
        setupCard.addView(setupTitle, new LinearLayout.LayoutParams(-1, -2));
        setupStepsText = label(getString(R.string.setup_steps), 14, muted, false);
        setupStepsText.setGravity(Gravity.CENTER);
        setupStepsText.setLineSpacing(dp(5), 1f);
        LinearLayout.LayoutParams stepsLp = new LinearLayout.LayoutParams(-1, -2);
        stepsLp.topMargin = dp(10);
        setupCard.addView(setupStepsText, stepsLp);

        TextView manual = label(getString(R.string.manual_pair), 14, accent, true);
        manual.setGravity(Gravity.CENTER);
        manual.setPadding(0, dp(20), 0, dp(12));
        manual.setOnClickListener(v -> {
            pairingPanel.setVisibility(pairingPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            if (pairingPanel.getVisibility() == View.VISIBLE) {
                pairStep = 1;
                pairingPrompt.setText(promptForStep(1));
            }
        });
        page.addView(manual);
        page.addView(buildPairingPanel());

        updateSetupState();
        return screen;
    }

    private View buildSettingsContent(int muted, int ink, int cardColor) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(24), dp(26), dp(24), dp(24));
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        body.addView(label(getString(R.string.settings_title), 28, ink, true));

        LinearLayout access = new LinearLayout(this);
        access.setOrientation(LinearLayout.VERTICAL);
        access.setPadding(dp(18), dp(18), dp(18), dp(18));
        access.setBackground(rounded(cardColor, 26));
        LinearLayout.LayoutParams accessLp = new LinearLayout.LayoutParams(-1, -2);
        accessLp.topMargin = dp(20);
        body.addView(access, accessLp);
        access.addView(label(getString(R.string.accessibility_title), 17, ink, true));
        accessStateText = label(isPairingAccessibilityServiceEnabled()
                ? getString(R.string.accessibility_on) : getString(R.string.accessibility_off), 14, muted, false);
        LinearLayout.LayoutParams accessStateLp = new LinearLayout.LayoutParams(-1, -2);
        accessStateLp.topMargin = dp(6);
        access.addView(accessStateText, accessStateLp);
        android.widget.Button accessButton = new android.widget.Button(this);
        accessButton.setText(getString(R.string.accessibility_setup));
        accessButton.setOnClickListener(v -> startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        LinearLayout.LayoutParams accessButtonLp = new LinearLayout.LayoutParams(-1, -2);
        accessButtonLp.topMargin = dp(10);
        access.addView(accessButton, accessButtonLp);

        LinearLayout wireless = new LinearLayout(this);
        wireless.setOrientation(LinearLayout.VERTICAL);
        wireless.setPadding(dp(18), dp(18), dp(18), dp(18));
        wireless.setBackground(rounded(cardColor, 26));
        LinearLayout.LayoutParams wirelessLp = new LinearLayout.LayoutParams(-1, -2);
        wirelessLp.topMargin = dp(12);
        body.addView(wireless, wirelessLp);
        wireless.addView(label(getString(R.string.wireless_title), 17, ink, true));
        TextView wirelessDesc = label(getString(R.string.wireless_description), 14, muted, false);
        LinearLayout.LayoutParams wirelessDescLp = new LinearLayout.LayoutParams(-1, -2);
        wirelessDescLp.topMargin = dp(6);
        wireless.addView(wirelessDesc, wirelessDescLp);
        android.widget.Button wirelessButton = new android.widget.Button(this);
        wirelessButton.setText(getString(R.string.open_developer_options));
        wirelessButton.setOnClickListener(v -> startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)));
        LinearLayout.LayoutParams wirelessButtonLp = new LinearLayout.LayoutParams(-1, -2);
        wirelessButtonLp.topMargin = dp(10);
        wireless.addView(wirelessButton, wirelessButtonLp);

        TextView about = label(getString(R.string.about), 14, muted, false);
        LinearLayout.LayoutParams aboutLp = new LinearLayout.LayoutParams(-1, -2);
        aboutLp.topMargin = dp(22);
        body.addView(about, aboutLp);
        detailsButton = label(getString(R.string.technical_details), 14, muted, false);
        detailsButton.setPadding(0, dp(22), 0, dp(10));
        detailsButton.setOnClickListener(v -> {
            showDetails = !showDetails;
            infoScroll.setVisibility(showDetails ? View.VISIBLE : View.GONE);
            detailsButton.setText(showDetails ? getString(R.string.hide_details) : getString(R.string.technical_details));
        });
        body.addView(detailsButton);
        infoScroll.setVisibility(View.GONE);
        body.addView(infoScroll, new LinearLayout.LayoutParams(-1, dp(260)));
        return scroll;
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
        } else {
            startFailed = false;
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
            logStateOnce("no_server", null, getString(R.string.no_server));
            return;
        }
        if (startFailed || startInProgress) return;
        if (holder == null || width == 0) return;
        runOnUiThread(this::hidePairingPanel);
        startInProgress = true;
        runOnUiThread(() -> statusText.setText(getString(R.string.status_connecting)));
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
                    startFailed = false;
                    logStateOnce("ready", "ok", "Classic DeX ready (display id=" + id + ")");
                    runOnUiThread(() -> {
                        homeLayout.setVisibility(View.GONE);
                        surfaceView.setVisibility(View.VISIBLE);
                        hideSystemBars();
                        postNotification();
                        scheduleHide();
                    });
                } else {
                    startFailed = true;
                    String log = s.log();
                    lastState = ""; // a fresh failure dump is always worth a new line
                    runOnUiThread(this::cancelPendingHide);
                    logBlock("fail", getString(R.string.start_failed) + "\n" + log);
                }
            } catch (RemoteException e) {
                startFailed = true;
                lastState = "";
                runOnUiThread(this::cancelPendingHide);
                logBlock("fail", getString(R.string.start_failed) + "\n" + e);
            } finally {
                startInProgress = false;
            }
        });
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
            if ("fail".equals(tag) && statusText != null) {
                statusText.setText(getString(R.string.status_error));
                statusText.setTextColor(COLOR_FAIL);
            }
            if (showDetails) infoScroll.setVisibility(View.VISIBLE);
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
        homeLayout.setVisibility(View.GONE);
        surfaceView.setVisibility(View.VISIBLE);
        surfaceView.requestFocus();
    }

    /** Optional manual fallback, hidden until requested. */
    private LinearLayout buildPairingPanel() {
        int ink = themeColor(android.R.attr.textColorPrimary, Color.BLACK);
        int muted = themeColor(android.R.attr.textColorSecondary, Color.DKGRAY);
        int pad = dp(18);

        pairingPrompt = new TextView(this);
        pairingPrompt.setTextColor(muted);
        pairingPrompt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pairingPrompt.setText(getString(R.string.manual_host));

        pairingInput = new EditText(this);
        pairingInput.setTextColor(ink);
        pairingInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        pairingInput.setSingleLine(true);
        pairingInput.setHintTextColor(muted);
        pairingInput.setHint(getString(R.string.manual_input_hint));
        pairingInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        pairingInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        pairingInput.setOnEditorActionListener((v, actionId, event) -> {
            boolean enterKey = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_NULL || enterKey) {
                submitManualPairing(pairingInput.getText().toString());
                return true;
            }
            return false;
        });

        pairingPanel = new LinearLayout(this);
        pairingPanel.setOrientation(LinearLayout.VERTICAL);
        boolean night = (getResources().getConfiguration().uiMode & 0x30) == 0x20;
        pairingPanel.setBackground(rounded(night ? Color.rgb(45, 45, 52) : Color.rgb(229, 230, 235), 26));
        pairingPanel.setPadding(pad, pad, pad, pad);
        TextView caption = label(getString(R.string.manual_pair_caption), 14, muted, false);
        pairingPanel.addView(caption);
        LinearLayout.LayoutParams promptLp = new LinearLayout.LayoutParams(-1, -2);
        promptLp.topMargin = dp(12);
        pairingPanel.addView(pairingPrompt, promptLp);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(-1, -2);
        inputLp.topMargin = dp(4);
        pairingPanel.addView(pairingInput, inputLp);
        android.widget.Button next = new android.widget.Button(this);
        next.setText(getString(R.string.continue_label));
        next.setOnClickListener(v -> submitManualPairing(pairingInput.getText().toString()));
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(-1, -2);
        nextLp.topMargin = dp(8);
        pairingPanel.addView(next, nextLp);
        pairingPanel.setVisibility(View.GONE);
        return pairingPanel;
    }

    private String promptForStep(int step) {
        switch (step) {
            case 1: return getString(R.string.manual_host);
            case 2: return getString(R.string.manual_code_label);
            default: return getString(R.string.manual_host);
        }
    }

    private void showPairingPanel() {
        homeLayout.setVisibility(View.VISIBLE);
        surfaceView.setVisibility(View.GONE);
        if (accessStateText != null) {
            accessStateText.setText(isPairingAccessibilityServiceEnabled()
                    ? getString(R.string.accessibility_on) : getString(R.string.accessibility_off));
        }
        updateSetupState();
    }

    private void updateSetupState() {
        boolean accessibility = isPairingAccessibilityServiceEnabled();
        boolean wireless = isWirelessDebuggingEnabled();
        if (accessStateText != null) {
            accessStateText.setText(accessibility
                    ? getString(R.string.accessibility_on) : getString(R.string.accessibility_off));
        }
        if (startFailed) {
            statusText.setText(getString(R.string.status_error));
            statusText.setTextColor(COLOR_FAIL);
            connectButton.setText(getString(R.string.retry_start));
            setupStepsText.setText(getString(R.string.setup_steps_failed));
        } else if (!accessibility) {
            statusText.setText(getString(R.string.setup_status_accessibility));
            connectButton.setText(getString(R.string.setup_button_accessibility));
            setupStepsText.setText(getString(R.string.setup_steps_accessibility));
        } else if (!wireless) {
            statusText.setText(getString(R.string.setup_status_wireless));
            connectButton.setText(getString(R.string.setup_button_wireless));
            setupStepsText.setText(getString(R.string.setup_steps_wireless));
        } else if (ServerProvider.server() != null) {
            statusText.setText(getString(R.string.status_connecting));
            connectButton.setText(getString(R.string.setup_button_start));
            setupStepsText.setText(getString(R.string.setup_steps_connected));
        } else {
            statusText.setText(getString(R.string.setup_status_pair));
            connectButton.setText(getString(R.string.setup_button_pair));
            setupStepsText.setText(getString(R.string.setup_steps_pair));
        }
        statusText.setTextColor(themeColor(android.R.attr.colorAccent, Color.parseColor("#E8792B")));
    }

    private void hidePairingPanel() {
        pairingPanel.setVisibility(View.GONE);
    }

    /** Handles the optional host:port then six-digit pairing-code fallback. */
    private void submitManualPairing(String raw) {
        String line = raw.trim();
        // Never write the temporary pairing code into the optional diagnostics log.
        logBlock(null, getString(R.string.manual_pair_progress));
        pairingInput.setText("");
        switch (pairStep) {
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
                    logBlock("fail", getString(R.string.pair_host_invalid));
                    break;
                }
                pendingHost = line.substring(0, idx);
                pendingPort = port;
                pairStep = 2;
                pairingPrompt.setText(promptForStep(2));
                pairingInput.setHint(getString(R.string.manual_code_hint));
                pairingInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
                break;
            }
            case 2: {
                if (!line.matches("\\d{6}")) {
                    logBlock("fail", getString(R.string.pair_code_invalid));
                    break;
                }
                String host = pendingHost;
                int port = pendingPort;
                pairStep = 1;
                pairingPrompt.setText(promptForStep(1));
                pairingInput.setHint(getString(R.string.manual_input_hint));
                pairingInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                worker.execute(() -> AutoPairWorker.run(getApplicationContext(), host, port, line, this::logBlock));
                break;
            }
            default:
                pairStep = 1;
                pairingPrompt.setText(promptForStep(1));
        }
    }

    private boolean isPairingAccessibilityServiceEnabled() {
        String expected = getPackageName() + "/" + PairingAccessibilityService.class.getName();
        String enabled = android.provider.Settings.Secure.getString(getContentResolver(),
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return enabled != null && enabled.contains(expected);
    }

    private boolean isWirelessDebuggingEnabled() {
        return android.provider.Settings.Global.getInt(getContentResolver(), "adb_wifi_enabled", 0) == 1;
    }

    /** Opens the exact Android setup area needed for the next pairing step. */
    private void onAutoPairCommand() {
        if (ServerProvider.server() != null) {
            startFailed = false;
            started = false;
            refresh();
            return;
        }
        if (!isPairingAccessibilityServiceEnabled()) {
            statusText.setText(getString(R.string.accessibility_required));
            startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } else if (!isWirelessDebuggingEnabled()) {
            statusText.setText(getString(R.string.setup_status_wireless));
            startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } else {
            statusText.setText(getString(R.string.setup_status_pair));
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
