package io.github.sansscript.dexhere;

import android.app.Application;
import android.os.Build;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

/**
 * Lifts the hidden-API restriction once at startup (needed for Conscrypt.exportKeyingMaterial(),
 * used by the wireless-debugging pairing handshake) and loads the native pairing-crypto library,
 * the same way Shizuku's own ShizukuApplication does it.
 */
public final class DexHereApplication extends Application {
    static {
        if (Build.VERSION.SDK_INT >= 28) {
            HiddenApiBypass.setHiddenApiExemptions("");
        }
        System.loadLibrary("adb");
    }
}
