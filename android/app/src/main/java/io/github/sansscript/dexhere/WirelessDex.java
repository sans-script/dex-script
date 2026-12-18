/*
 * Loopback Wireless DeX, adapted from ScrcpyDex's DexActivator
 * (https://github.com/Aureliano021/ScrcpyDex, Apache License 2.0).
 * Changes: no audio sink advertised (media keeps playing on the tablet), logging through Log,
 * the display is found by polling DisplayManagerGlobal instead of a listener.
 */
package io.github.sansscript.dexhere;

import android.os.IBinder;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Asks Samsung's Wi-Fi display service for a Wireless DeX session to 127.0.0.1 and answers the
 * Miracast (WFD) RTSP handshake itself. Samsung then creates a real DeX display
 * (FLAG_WIRELESS_DEX_DISPLAY) running the classic DeX desktop. Must run as the shell user.
 */
final class WirelessDex {
    static final String DISPLAY_NAME = "DeXHere";
    private static final int RTSP_PORT = 7236;
    private static final String DUMMY_MAC = "00:11:22:33:44:55";
    // 1920x1080p60 is what Samsung builds the display at; dex resizes it afterwards with wm size.
    private static final String VIDEO_FORMATS =
            "40 00 01 10 0001bdeb 1fffffff 00003fff 10 0000 001f 11 0780 0438";

    private final Log log;
    private final Object displayManager;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final CountDownLatch played = new CountDownLatch(1);
    private Socket rtsp;
    private int videoPort;
    private volatile Runnable onClosed;

    /** Called (on the RTSP thread) when Samsung ends the session by itself. */
    void setOnClosed(Runnable r) {
        onClosed = r;
    }

    WirelessDex(Log log) throws Exception {
        this.log = log;
        Method getService = Class.forName("android.os.ServiceManager").getMethod("getService", String.class);
        IBinder binder = (IBinder) getService.invoke(null, "display");
        Class<?> stub = Class.forName("android.hardware.display.IDisplayManager$Stub");
        displayManager = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    /** Starts the session; returns the DeX display id or -1. */
    int start() throws Exception {
        disconnect();
        // The Samsung display service opens this fixed RTSP port asynchronously. If a previous
        // session has not released it yet, connectWifiDisplayWithConfig can crash system_server
        // (android.display) on One UI 9. Do not ask Samsung to bind the occupied port again.
        if (!waitForPortFree()) {
            log.e("RTSP port " + RTSP_PORT + " is still occupied; skipping Wireless DeX retry");
            return -1;
        }
        running.set(true);
        videoPort = drain();
        int audioPort = drain();

        Class<?> builderClass = Class.forName("android.hardware.display.SemWifiDisplayConfig$Builder");
        Object builder = builderClass.getDeclaredConstructor().newInstance();
        builderClass.getMethod("setApConnection", String.class, String.class, String.class, String.class)
                .invoke(builder, "127.0.0.1", String.valueOf(RTSP_PORT), DISPLAY_NAME, DUMMY_MAC);
        builderClass.getMethod("setMode", int.class).invoke(builder, 2); // MODE_WIRELESS_DEX
        Object config = builderClass.getMethod("build").invoke(builder);

        Object callback = null;
        try {
            Class<?> cb = Class.forName("android.hardware.display.IWifiDisplayConnectionCallback");
            callback = Proxy.newProxyInstance(cb.getClassLoader(), new Class<?>[]{cb}, (proxy, m, args) -> {
                if ("onFailure".equals(m.getName())) log.e("Wi-Fi display connection failed: " + (args != null && args.length > 0 ? args[0] : "?"));
                return null;
            });
        } catch (ClassNotFoundException e) {
            log.w("No IWifiDisplayConnectionCallback: " + e);
        }
        Method connect = null;
        for (Method m : displayManager.getClass().getMethods()) {
            if ("connectWifiDisplayWithConfig".equals(m.getName())) connect = m;
        }
        if (connect == null) throw new NoSuchMethodException("connectWifiDisplayWithConfig (not a Samsung build?)");
        connect.invoke(displayManager, config, callback);
        log.i("Wireless DeX requested (RTP video " + videoPort + ", audio " + audioPort + ")");

        rtsp = connectRtsp();
        if (rtsp == null) {
            log.e("Samsung did not open the RTSP port " + RTSP_PORT);
            stop();
            return -1;
        }
        Thread t = new Thread(this::rtspLoop, "DexHere-RTSP");
        t.setDaemon(true);
        t.start();
        if (!played.await(15, TimeUnit.SECONDS)) {
            log.e("RTSP handshake timed out");
            stop();
            return -1;
        }
        for (int i = 0; i < 100; i++) {
            int id = findDisplay();
            if (id >= 0) return id;
            Thread.sleep(100);
        }
        log.e("The DeX display did not appear");
        stop();
        return -1;
    }

    /** Id of the live DeX display created by this session, or -1. */
    int findDisplay() {
        try {
            Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgClass.getMethod("getInstance").invoke(null);
            int[] ids = (int[]) dmgClass.getMethod("getDisplayIds").invoke(dmg);
            Method getInfo = dmgClass.getMethod("getDisplayInfo", int.class);
            for (int id : ids) {
                Object info = getInfo.invoke(dmg, id);
                if (info == null) continue;
                Object name = info.getClass().getField("name").get(info);
                if (DISPLAY_NAME.equals(name)) return id;
            }
        } catch (Exception e) {
            log.w("findDisplay: " + e);
        }
        return -1;
    }

    void stop() {
        running.set(false);
        if (rtsp != null) {
            try { rtsp.close(); } catch (IOException ignored) { }
            rtsp = null;
        }
        disconnect();
    }

    private void disconnect() {
        try {
            displayManager.getClass().getMethod("disconnectWifiDisplay").invoke(displayManager);
        } catch (Exception e) {
            log.w("disconnectWifiDisplay: " + e);
        }
    }

    private boolean waitForPortFree() {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (ServerSocket ss = new ServerSocket(RTSP_PORT, 1, InetAddress.getByName("127.0.0.1"))) {
                return true;
            } catch (IOException e) {
                try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return false; }
            }
        }
        return false;
    }

    /** Opens a UDP port that swallows the RTP stream Samsung sends; returns the port. */
    private int drain() throws IOException {
        DatagramSocket ds = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            byte[] buf = new byte[65536];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                while (running.get()) ds.receive(p);
            } catch (IOException ignored) {
            } finally {
                ds.close();
            }
        }, "DexHere-RTP");
        t.setDaemon(true);
        t.start();
        return ds.getLocalPort();
    }

    private Socket connectRtsp() {
        long deadline = System.currentTimeMillis() + 6000;
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket s = new Socket("127.0.0.1", RTSP_PORT);
                s.setTcpNoDelay(true);
                return s;
            } catch (IOException e) {
                try { Thread.sleep(150); } catch (InterruptedException ie) { return null; }
            }
        }
        return null;
    }

    private void rtspLoop() {
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(rtsp.getInputStream(), StandardCharsets.US_ASCII));
            OutputStream out = rtsp.getOutputStream();
            String url = "rtsp://127.0.0.1/wfd1.0/streamid=0";
            String session = null;
            int cseqOut = 1;
            while (running.get()) {
                String first = in.readLine();
                if (first == null) {
                    log.w("RTSP closed by Samsung");
                    break;
                }
                if (first.trim().isEmpty()) continue;
                log.i("RTSP < " + first);
                String cseq = "1";
                String sessionHeader = null;
                int length = 0;
                String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    String lower = line.toLowerCase();
                    if (lower.startsWith("cseq:")) cseq = line.substring(5).trim();
                    else if (lower.startsWith("content-length:")) length = Integer.parseInt(line.substring(15).trim());
                    else if (lower.startsWith("session:")) {
                        sessionHeader = line.substring(8).trim();
                        int semi = sessionHeader.indexOf(';');
                        if (semi >= 0) sessionHeader = sessionHeader.substring(0, semi).trim();
                    }
                }
                String body = "";
                if (length > 0) {
                    char[] buf = new char[length];
                    int read = 0;
                    while (read < length) {
                        int r = in.read(buf, read, length - read);
                        if (r < 0) break;
                        read += r;
                    }
                    body = new String(buf, 0, read);
                }
                if (first.startsWith("OPTIONS")) {
                    send(out, "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nPublic: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER\r\n\r\n");
                    send(out, "OPTIONS * RTSP/1.0\r\nCSeq: " + (cseqOut++) + "\r\nRequire: org.wfa.wfd1.0\r\n\r\n");
                } else if (first.startsWith("GET_PARAMETER")) {
                    if (body.contains("wfd_video_formats")) {
                        String params = "wfd_client_rtp_ports: RTP/AVP/UDP;unicast " + videoPort + " 0 mode=play\r\n"
                                + "wfd_audio_codecs: none\r\n"
                                + "wfd_video_formats: " + VIDEO_FORMATS + "\r\n"
                                + "wfd_content_protection: none\r\n"
                                + "wfd_uibc_capability: input_category_list=HIDC;hidc_cap_list=Keyboard/USB, Mouse/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB;port=none\r\n";
                        byte[] bytes = params.getBytes(StandardCharsets.US_ASCII);
                        send(out, "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nContent-Type: text/parameters\r\nContent-Length: "
                                + bytes.length + "\r\n\r\n" + params);
                    } else {
                        send(out, "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n\r\n");
                    }
                } else if (first.startsWith("SET_PARAMETER")) {
                    for (String b : body.split("\r?\n")) {
                        if (b.startsWith("wfd_presentation_URL:")) {
                            String[] parts = b.substring(21).trim().split("\\s+");
                            if (parts.length > 0 && parts[0].startsWith("rtsp://")) url = parts[0];
                        }
                    }
                    send(out, "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n\r\n");
                    if (body.contains("wfd_trigger_method: SETUP")) {
                        send(out, "SETUP " + url + " RTSP/1.0\r\nCSeq: " + (cseqOut++)
                                + "\r\nTransport: RTP/AVP/UDP;unicast;client_port=" + videoPort + "\r\n\r\n");
                    }
                } else if (first.startsWith("RTSP/1.0 200 OK")) {
                    if (sessionHeader != null && session == null) {
                        session = sessionHeader;
                        send(out, "PLAY " + url + " RTSP/1.0\r\nCSeq: " + (cseqOut++) + "\r\nSession: " + session + "\r\n\r\n");
                    } else if (session != null) {
                        played.countDown();
                    }
                }
            }
        } catch (Exception e) {
            if (running.get()) log.e("RTSP: " + e);
        }
        if (running.getAndSet(false)) {
            Runnable r = onClosed;
            if (r != null) r.run();
        }
    }

    private static void send(OutputStream out, String msg) throws IOException {
        out.write(msg.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }
}
