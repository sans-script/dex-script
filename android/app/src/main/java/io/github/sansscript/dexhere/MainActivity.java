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
import android.os.Bundle;
import android.os.RemoteException;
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
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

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

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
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
        info.setTextColor(Color.WHITE);
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        info.setTextIsSelectable(true);
        int pad = (int) (32 * getResources().getDisplayMetrics().density);
        info.setPadding(pad, pad, pad, pad);
        infoScroll = new ScrollView(this);
        infoScroll.setBackgroundColor(Color.BLACK);
        infoScroll.addView(info);
        root.addView(infoScroll, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        setContentView(root);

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
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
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
        // With Samsung's own tablet DeX (desktop windowing) on, apps open as windows: ask to fill
        // the screen, like a native full-screen DeX.
        if (android.os.Build.VERSION.SDK_INT >= 35 && isInMultiWindowMode()) {
            try {
                requestFullscreenMode(Activity.FULLSCREEN_MODE_REQUEST_ENTER, null);
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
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
        worker.shutdown();
        super.onDestroy();
    }

    @Override
    public void onServer(IDexService server) {
        if (server == null) started = false;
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
            showInfo(getString(R.string.no_server, apkPath()));
            return;
        }
        if (holder == null || width == 0) return;
        final SurfaceHolder h = holder;
        final int w = width;
        final int hh = height;
        // DeX at about 5/6 of the tablet's own density: a desktop-sized layout that stays readable.
        final int density = Math.round(getResources().getDisplayMetrics().densityDpi * 5f / 6f);
        worker.execute(() -> {
            try {
                // start() is cheap when DeX already runs: it resizes the DeX display to this
                // surface (so touch coordinates match one to one) and mirrors into it again.
                if (!started) runOnUiThread(() -> showInfo(getString(R.string.starting)));
                int id = s.start(h.getSurface(), w, hh, density);
                if (id >= 0) {
                    started = true;
                    runOnUiThread(() -> { hideInfo(); postNotification(); });
                } else {
                    String log = s.log();
                    runOnUiThread(() -> showInfo(getString(R.string.start_failed, log)));
                }
            } catch (RemoteException e) {
                runOnUiThread(() -> showInfo(getString(R.string.start_failed, e.toString())));
            }
        });
    }

    private String apkPath() {
        return getApplicationInfo().sourceDir;
    }

    private void showInfo(String text) {
        info.setText(text);
        infoScroll.setVisibility(View.VISIBLE);
    }

    private void hideInfo() {
        infoScroll.setVisibility(View.GONE);
        surfaceView.requestFocus();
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
