package io.github.sansscript.dexhere;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArrayList;

/** Receives DexServer's binder. Only the shell (2000) and root (0) users may call it. */
public final class ServerProvider extends ContentProvider {
    interface Listener {
        void onServer(IDexService server);
    }

    private static volatile IDexService server;
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final Handler main = new Handler(Looper.getMainLooper());

    static IDexService server() {
        IDexService s = server;
        if (s != null && !s.asBinder().isBinderAlive()) {
            server = null;
            return null;
        }
        return s;
    }

    static void addListener(Listener l) {
        listeners.add(l);
    }

    static void removeListener(Listener l) {
        listeners.remove(l);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        int uid = Binder.getCallingUid();
        if (uid != 2000 && uid != 0) throw new SecurityException("uid " + uid + " may not attach a server");
        if ("attach".equals(method) && extras != null) {
            IBinder binder = extras.getBinder("binder");
            if (binder != null) {
                IDexService s = IDexService.Stub.asInterface(binder);
                server = s;
                try {
                    binder.linkToDeath(() -> {
                        if (server == s) server = null;
                        main.post(() -> { for (Listener l : listeners) l.onServer(null); });
                    }, 0);
                } catch (Exception ignored) {
                }
                main.post(() -> { for (Listener l : listeners) l.onServer(s); });
            }
        }
        return new Bundle();
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
