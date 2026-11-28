package com.rootware.cheat.network;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import com.rootware.cheat.overlay.CheatConfig;
import org.json.*;
import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class FridaConnector {

    private static final String TAG  = "FridaConnector";
    private static final String HOST = "127.0.0.1";
    private static final int    PORT = 27042;
    private static final int    RECONNECT_MS = 2000;

    private final Context ctx;
    private final Handler main;
    private volatile boolean          running = false;
    private volatile boolean          ready   = false;
    private volatile DataOutputStream writer;
    private Thread                    readerThread;

    public FridaConnector(Context ctx) {
        this.ctx  = ctx;
        this.main = new Handler(Looper.getMainLooper());
    }

    public void connect() {
        running = true;
        readerThread = new Thread(this::readerLoop, "frida-reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    public void disconnect() {
        running = false;
        if (readerThread != null) readerThread.interrupt();
        ready = false;
    }

    public boolean isReady() { return ready; }

    private void readerLoop() {
        while (running) {
            try {
                connectAndRead();
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                ready = false;
                try { Thread.sleep(RECONNECT_MS); } catch (InterruptedException ie) { break; }
            }
        }
    }

    private void connectAndRead() throws Exception {
        Socket sock = new Socket(HOST, PORT);
        sock.setTcpNoDelay(true);
        DataInputStream  dis = new DataInputStream(sock.getInputStream());
        DataOutputStream dos = new DataOutputStream(sock.getOutputStream());
        writer = dos;
        sendMsg(dos, buildMsg("resume", null));

        while (running) {
            byte[] msg = readMsg(dis);
            if (msg == null) break;
            try { handle(new JSONObject(new String(msg, "UTF-8"))); }
            catch (JSONException ignored) {}
        }
        writer = null;
        sock.close();
    }

    private void handle(JSONObject msg) throws JSONException {
        String type = msg.optString("type", "");
        if ("send".equals(type)) {
            JSONObject p = msg.optJSONObject("payload");
            if (p != null && "ready".equals(p.optString("type"))) ready = true;
        } else if ("ready".equals(type)) {
            ready = true;
        }
    }

    public void sendConfig(CheatConfig cfg) {
        DataOutputStream dos = writer;
        if (dos == null || !ready) return;
        try {
            JSONObject p = new JSONObject();
            p.put("type", "config_update");
            p.put("payload", cfg.toJson());
            sendMsg(dos, buildMsg("message", p));
        } catch (Exception ignored) {}
    }

    private static byte[] readMsg(DataInputStream dis) throws IOException {
        byte[] lb = new byte[4];
        dis.readFully(lb);
        int len = ByteBuffer.wrap(lb).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (len <= 0 || len > 4 * 1024 * 1024) return null;
        byte[] data = new byte[len];
        dis.readFully(data);
        return data;
    }

    private static void sendMsg(DataOutputStream dos, String json) throws IOException {
        byte[] payload = json.getBytes("UTF-8");
        byte[] lb = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                              .putInt(payload.length).array();
        synchronized (dos) { dos.write(lb); dos.write(payload); dos.flush(); }
    }

    private static String buildMsg(String type, JSONObject payload) {
        JSONObject m = new JSONObject();
        try {
            m.put("type", type);
            if (payload != null) m.put("payload", payload);
        } catch (JSONException ignored) {}
        return m.toString();
    }
}
