package io.github.sansscript.dexhere;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Small in-memory log of the shell service, shown in the app when something fails. */
final class Log {
    private static final String TAG = "DexHere";
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);

    synchronized void add(char level, String msg) {
        if (lines.size() >= 200) lines.removeFirst();
        lines.addLast(time.format(new Date()) + " " + level + " " + msg);
        switch (level) {
            case 'E': android.util.Log.e(TAG, msg); break;
            case 'W': android.util.Log.w(TAG, msg); break;
            default: android.util.Log.i(TAG, msg);
        }
    }

    void i(String msg) { add('I', msg); }
    void w(String msg) { add('W', msg); }
    void e(String msg) { add('E', msg); }

    synchronized String dump() {
        return String.join("\n", lines);
    }
}
