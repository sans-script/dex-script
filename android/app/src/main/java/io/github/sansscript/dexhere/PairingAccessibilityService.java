package io.github.sansscript.dexhere;

import android.accessibilityservice.AccessibilityService;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Watches Settings' own "Wireless debugging" screen (nothing else: see
 * pairing_accessibility_service.xml, scoped to the com.android.settings package) for the pairing
 * dialog Settings itself draws when the user taps "Pair device with pairing code". Reads the
 * IP:port and 6-digit code straight off that dialog's text and pairs with them itself, in the
 * background, so nobody has to copy or type either one.
 *
 * Deliberately never starts any Activity of ours to do this: live testing showed that bringing
 * MainActivity to the foreground here covers/backgrounds Settings' dialog, which tears down its
 * ephemeral pairing session right as AutoPairWorker tries to connect (ECONNREFUSED). Running the
 * whole flow headless, through this service's own (application) Context, leaves that dialog alone
 * on screen until pairing has actually finished.
 *
 * Read-only as far as Settings' UI goes: this service never performs an action on it, it only
 * reads text from the one screen it's scoped to.
 */
public final class PairingAccessibilityService extends AccessibilityService {
    private static final Pattern HOST_PORT = Pattern.compile("\\b(\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{3,5})\\b");
    private static final Pattern CODE = Pattern.compile("\\d{6}");

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AutoPairWorker.Logger toastLogger = (tag, text) -> {
        String prefix = "ok".equals(tag) ? "\u2713 " : "fail".equals(tag) ? "\u2717 " : "";
        mainHandler.post(() -> Toast.makeText(getApplicationContext(), prefix + text, Toast.LENGTH_LONG).show());
    };

    private String lastHandled = "";
    private volatile boolean pairing;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (pairing) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        List<String> texts = new ArrayList<>();
        collectText(root, texts);

        String hostPort = null;
        String code = null;
        for (String t : texts) {
            if (hostPort == null) {
                Matcher m = HOST_PORT.matcher(t);
                if (m.find()) hostPort = m.group(1) + ":" + m.group(2);
            }
            // A standalone 6-digit node, not a longer digit run (like a phone number or an
            // IP:port on the same screen) that merely contains six digits in a row.
            if (code == null && CODE.matcher(t.trim()).matches()) {
                code = t.trim();
            }
        }
        if (hostPort == null || code == null) return;

        String key = hostPort + "/" + code;
        if (key.equals(lastHandled)) return;
        lastHandled = key;

        int idx = hostPort.lastIndexOf(':');
        String host = hostPort.substring(0, idx);
        int port = Integer.parseInt(hostPort.substring(idx + 1));
        final String pairCode = code;
        pairing = true;
        worker.execute(() -> {
            try {
                AutoPairWorker.run(getApplicationContext(), host, port, pairCode, toastLogger);
            } finally {
                pairing = false;
            }
        });
    }

    private void collectText(AccessibilityNodeInfo node, List<String> out) {
        if (node == null) return;
        CharSequence t = node.getText();
        if (t != null && t.length() > 0) out.add(t.toString());
        int n = node.getChildCount();
        for (int i = 0; i < n; i++) {
            collectText(node.getChild(i), out);
        }
    }

    @Override
    public void onInterrupt() {
    }
}
