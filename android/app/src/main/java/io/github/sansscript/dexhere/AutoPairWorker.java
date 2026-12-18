package io.github.sansscript.dexhere;

import android.content.Context;
import android.util.Log;

import io.github.sansscript.dexhere.adb.AdbClient;
import io.github.sansscript.dexhere.adb.AdbInvalidPairingCodeException;
import io.github.sansscript.dexhere.adb.AdbKey;
import io.github.sansscript.dexhere.adb.AdbMdns;
import io.github.sansscript.dexhere.adb.AdbPairingClient;
import io.github.sansscript.dexhere.adb.PreferenceAdbKeyStore;

/**
 * The pair-then-start flow (SPAKE2 handshake, mDNS connect-port discovery, and starting DexServer
 * on this same tablet through its wireless-debugging service), shared by the manual code form and
 * PairingAccessibilityService's automatic path. It does not use a PC. Takes a plain Context, never
 * an Activity: live
 * testing confirmed that bringing MainActivity to the foreground while Settings' own "Pair device
 * with pairing code" dialog is still open kills that dialog's ephemeral pairing session right as
 * we try to use it (ECONNREFUSED), because covering/backgrounding it tears the session down. So
 * the automatic path must never start any Activity of ours until after pairing has succeeded.
 */
final class AutoPairWorker {
    private static final String TAG = "AutoPairWorker";

    /** Mirrors MainActivity.logBlock's signature so a method reference to it can be passed as-is;
     *  PairingAccessibilityService instead adapts this to a Toast since it has no boot log. */
    interface Logger {
        void log(String tag, String text);
    }

    private AutoPairWorker() {
    }

    static void run(Context appContext, String host, int port, String code, Logger log) {
        log.log(null, appContext.getString(R.string.pair_pairing, host, port));
        AdbKey key = new AdbKey(new PreferenceAdbKeyStore(
                appContext.getSharedPreferences("dexhere_adbkey", Context.MODE_PRIVATE)), "dexhere");
        try {
            boolean ok;
            try (AdbPairingClient pairingClient = new AdbPairingClient(host, port, code, key)) {
                ok = pairingClient.start();
            }
            if (!ok) {
                log.log("fail", appContext.getString(R.string.pair_failed_handshake));
                return;
            }
        } catch (Exception e) {
            boolean badCode = e instanceof AdbInvalidPairingCodeException;
            Log.w(TAG, "pairing failed", e);
            log.log("fail", badCode ? appContext.getString(R.string.pair_bad_code)
                    : appContext.getString(R.string.pair_error, e.toString()));
            return;
        }
        log.log("ok", appContext.getString(R.string.pair_paired, host));
        connectAndStart(appContext, host, key, log);
    }

    /** After pairing, finds the wireless-debugging connect port via mDNS and starts DexServer on
     *  the tablet through an authenticated ADB connection back to itself. */
    private static void connectAndStart(Context appContext, String host, AdbKey key, Logger log) {
        log.log(null, appContext.getString(R.string.pair_discovering));
        final Object lock = new Object();
        final int[] portHolder = {-1};
        AdbMdns mdns = new AdbMdns(appContext, AdbMdns.TLS_CONNECT, p -> {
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
            log.log("fail", appContext.getString(R.string.pair_no_connect_port));
            return;
        }
        log.log(null, appContext.getString(R.string.pair_connecting, host, port));
        try (AdbClient client = new AdbClient(host, port, key)) {
            client.connect();
            String cmd = "CLASSPATH=" + appContext.getApplicationInfo().sourceDir
                    + " nohup app_process / io.github.sansscript.dexhere.DexServer >/dev/null 2>&1 &";
            client.shellCommand(cmd, null);
            log.log("ok", appContext.getString(R.string.pair_started));
        } catch (Exception e) {
            Log.w(TAG, "connect/start failed", e);
            log.log("fail", appContext.getString(R.string.pair_connect_error, e.toString()));
        }
    }
}
