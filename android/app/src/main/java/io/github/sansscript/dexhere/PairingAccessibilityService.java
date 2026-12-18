package io.github.sansscript.dexhere;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Watches Settings' own "Wireless debugging" screen (nothing else: see
 * pairing_accessibility_service.xml, scoped to the com.android.settings package) for the pairing
 * dialog Settings itself draws when the user taps "Pair device with pairing code". Reads the
 * IP:port and 6-digit code straight off that dialog's text and hands them to MainActivity, which
 * pairs and starts dexd on its own, so nobody has to copy or type either one.
 *
 * Read-only: this service never performs an action on Settings' UI, it only reads text from the
 * one screen it's scoped to.
 */
public final class PairingAccessibilityService extends AccessibilityService {
    private static final Pattern HOST_PORT = Pattern.compile("\\b(\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{3,5})\\b");
    private static final Pattern CODE = Pattern.compile("\\d{6}");

    private String lastHandled = "";

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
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
        Intent intent = new Intent(this, MainActivity.class);
        intent.setAction(MainActivity.ACTION_AUTO_PAIR);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(MainActivity.EXTRA_HOST, hostPort.substring(0, idx));
        intent.putExtra(MainActivity.EXTRA_PORT, Integer.parseInt(hostPort.substring(idx + 1)));
        intent.putExtra(MainActivity.EXTRA_CODE, code);
        startActivity(intent);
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
