package com.rootware.cheat.proxy;

import android.content.Context;
import android.util.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * NoRoot прокси-движок.
 *
 * Архитектура:
 * ┌─────────────────────────────────────────────────────────────────┐
 * │ Игра (Oxide Survival)                                           │
 * │   TCP/UDP → 127.0.0.1:PROXY_PORT (ProxyEngine)                 │
 * │   ProxyEngine → patch → реальный game-server                   │
 * └─────────────────────────────────────────────────────────────────┘
 *
 * Режим без рута — два варианта:
 *
 *  [A] Ручной прокси (Wi-Fi settings):
 *      Пользователь ставит в настройках Wi-Fi:
 *        Host: 127.0.0.1, Port: 8899
 *      HTTP-трафик игры идёт через нас автоматически.
 *      UDP (Mirror/KCP game transport) — НЕ перехватывается этим способом.
 *
 *  [B] VPN Service (наш VpnServiceWrapper):
 *      Перехватываем весь TCP + UDP трафик через TUN-интерфейс.
 *      Требует разрешения пользователя один раз (стандартный Android диалог).
 *      Рут НЕ нужен.
 *      UDP-пакеты Mirror/KCP → патчим напрямую.
 *
 * Что патчим:
 *  - Mirror NetworkReader/Writer пакеты содержат MessageId (ushort) + payload
 *  - Пакет SpawnPlayer (id зависит от версии) содержит позицию/HP
 *  - Пакет CommandMessage (клиент → сервер) содержит input + position
 *  - Мы модифицируем только исходящие пакеты (клиент → сервер):
 *      - speedhack guard: зажимаем дельту позиции в допустимых пределах
 *      - ESP: читаем входящие (сервер → клиент) SpawnPlayer для позиций игроков
 *
 * Для полного ESP без рута достаточно варианта B:
 *   читаем входящие SyncVar updates от сервера (Mirror CommandBatch),
 *   парсим позиции всех PlayerManager объектов, рисуем оверлей.
 *
 * ВАЖНО: UDP-патчинг работает только в VPN-режиме (вариант B).
 *        Без VPN — только HTTP перехват (anticheat/stats блокировка).
 */
public class ProxyEngine {

    private static final String TAG = "ProxyEngine";

    private final Context ctx;
    private final int     localPort;

    // ── Флаги фич ──
    private volatile boolean espEnabled    = false;
    private volatile boolean noClipEnabled = false;

    // ── Состояние ──
    private volatile boolean running = false;
    private ServerSocket    tcpServer;
    private Thread          acceptThread;
    private ExecutorService pool;

    // ── Данные игроков для ESP ──
    // key = netId, value = last known position (float[3])
    private final Map<Integer, float[]> playerPositions = new ConcurrentHashMap<>();

    // ── Listener для статуса ──
    public interface StatusListener { void onStatus(String msg); }
    private StatusListener statusListener;

    // ── Реальный адрес сервера (определяем из первого подключения) ──
    private volatile String gameServerHost = null;
    private volatile int    gameServerPort = 0;

    // ── Mirror msgId константы (специфичны для версии Mirror в билде) ──
    // Определяем эмпирически: первые пакеты после коннекта содержат handshake
    // Mirror использует ushort message id для каждого Network Message
    // Нас интересует:
    //   - SpawnMessage (входящий): содержит netId, position, rotation
    //   - UpdateVarsMessage / CommandMessage (исходящий): position delta
    // Эти id мы определяем динамически (см. sniffMessageIds)
    private final AtomicInteger SPAWN_MSG_ID   = new AtomicInteger(-1);
    private final AtomicInteger SYNCVAR_MSG_ID = new AtomicInteger(-1);

    public ProxyEngine(Context ctx, int localPort) {
        this.ctx       = ctx;
        this.localPort = localPort;
        this.pool      = Executors.newCachedThreadPool();
    }

    public void setStatusListener(StatusListener l) { statusListener = l; }
    public void setESP(boolean v)    { espEnabled    = v; }
    public void setNoClip(boolean v) { noClipEnabled = v; }

    public Map<Integer, float[]> getPlayerPositions() { return playerPositions; }

    // ══════════════════════════════════════════════════════════════════
    // Start / Stop
    // ══════════════════════════════════════════════════════════════════
    public void start() {
        if (running) return;
        running = true;
        pool    = Executors.newCachedThreadPool();

        acceptThread = new Thread(this::acceptLoop, "proxy-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        // Запускаем VPN-перехват если доступен
        startVpnIfAvailable();

        status("ProxyEngine запущен на порту " + localPort);
    }

    public void stop() {
        running = false;
        try { if (tcpServer != null) tcpServer.close(); } catch(Exception e) {}
        pool.shutdownNow();
        stopVpn();
        status("ProxyEngine остановлен");
    }

    // ══════════════════════════════════════════════════════════════════
    // TCP Accept Loop (для HTTP и TCP game transport)
    // ══════════════════════════════════════════════════════════════════
    private void acceptLoop() {
        try {
            tcpServer = new ServerSocket(localPort, 50, InetAddress.getByName("127.0.0.1"));
            tcpServer.setReuseAddress(true);
            status("TCP слушает 127.0.0.1:" + localPort);

            while (running) {
                try {
                    Socket client = tcpServer.accept();
                    pool.submit(() -> handleTcpClient(client));
                } catch(SocketException e) {
                    if (running) Log.e(TAG, "accept error: " + e.getMessage());
                    break;
                }
            }
        } catch(Exception e) {
            Log.e(TAG, "acceptLoop: " + e.getMessage());
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // Обработка TCP соединения
    // ══════════════════════════════════════════════════════════════════
    private void handleTcpClient(Socket client) {
        // Определяем назначение по первым байтам:
        //  - "CONNECT host:port HTTP" → HTTP CONNECT tunnel (Mirror через HTTP proxy)
        //  - Первые байты = Magic Mirror handshake → game transport TCP
        //  - Первая строка "GET/POST/HEAD" → HTTP request (anticheat stats)
        try {
            client.setSoTimeout(5000);
            InputStream  cin  = client.getInputStream();
            OutputStream cout = client.getOutputStream();

            byte[] peek = new byte[8];
            int    read = cin.read(peek);
            if (read <= 0) { client.close(); return; }

            String peekStr = new String(peek, 0, Math.min(read, 8), "ASCII");

            if (peekStr.startsWith("CONNECT")) {
                handleHttpConnect(client, cin, cout, peekStr);
            } else if (peekStr.startsWith("GET") || peekStr.startsWith("POST")) {
                handleHttpRequest(client, cin, cout, peek, read);
            } else {
                // Mirror/KCP raw TCP или другой бинарный протокол
                handleGameTransport(client, cin, cout, peek, read);
            }
        } catch(Exception e) {
            try { client.close(); } catch(Exception ignored) {}
        }
    }

    // ── HTTP CONNECT tunnel ─────────────────────────────────────────
    // Браузер/приложение отправляет CONNECT host:port HTTP/1.1
    // Мы устанавливаем соединение к target и форвардим с патчингом
    private void handleHttpConnect(Socket client, InputStream cin,
                                   OutputStream cout, String peekLine) throws Exception {
        // Читаем полную строку CONNECT
        BufferedReader br   = new BufferedReader(new InputStreamReader(cin));
        StringBuilder  head = new StringBuilder(peekLine);
        String line;
        while ((line = br.readLine()) != null && !line.isEmpty()) head.append(line).append("\r\n");

        // Парсим: CONNECT host:port HTTP/1.1
        String firstLine = head.toString().split("\r\n")[0];
        String target    = firstLine.split(" ")[1];
        String host      = target.contains(":") ? target.split(":")[0] : target;
        int    port      = target.contains(":") ? Integer.parseInt(target.split(":")[1]) : 443;

        // Запоминаем game server
        if (gameServerHost == null) {
            gameServerHost = host;
            gameServerPort = port;
            status("Game server: " + host + ":" + port);
        }

        Socket upstream;
        try { upstream = new Socket(host, port); }
        catch(Exception e) {
            cout.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".getBytes());
            return;
        }

        cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes());
        cout.flush();
        client.setSoTimeout(0);

        // Bidirectional forward с патчингом
        Thread t1 = new Thread(() -> forwardStream(cin, upstream.getOutputStream(), true));
        Thread t2 = new Thread(() -> forwardStream(upstream.getInputStream(), cout, false));
        t1.start(); t2.start();
        t1.join(); t2.join();
        try { upstream.close(); } catch(Exception ignored) {}
    }

    // ── HTTP Request (anticheat/stats блокировка) ───────────────────
    private void handleHttpRequest(Socket client, InputStream cin,
                                   OutputStream cout, byte[] peek, int peekLen) throws Exception {
        // Читаем полный HTTP запрос
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        buf.write(peek, 0, peekLen);
        byte[] tmp = new byte[4096];
        client.setSoTimeout(500);
        try {
            int n;
            while ((n = cin.read(tmp)) > 0) buf.write(tmp, 0, n);
        } catch(SocketTimeoutException ignored) {}

        String request = buf.toString("ASCII");

        // Блокируем anticheat endpoint — возвращаем 200 OK пустым JSON
        if (request.contains("/anticheat/stats") || request.contains("/anticheat/")) {
            String resp = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: 2\r\n"
                        + "Connection: close\r\n\r\n{}";
            cout.write(resp.getBytes());
            cout.flush();
            client.close();
            Log.d(TAG, "Blocked anticheat request");
            return;
        }

        // Всё остальное — форвардим к реальному серверу
        // Парсим Host header
        String host = "game.oxide-survival.com"; // fallback
        int    port = 80;
        for (String h : request.split("\r\n")) {
            if (h.startsWith("Host:")) {
                String hv = h.substring(5).trim();
                if (hv.contains(":")) {
                    host = hv.split(":")[0];
                    port = Integer.parseInt(hv.split(":")[1]);
                } else {
                    host = hv;
                }
                break;
            }
        }

        try {
            Socket up = new Socket(host, port);
            up.getOutputStream().write(buf.toByteArray());
            up.getOutputStream().flush();
            byte[] resp = new byte[65536];
            int    n    = up.getInputStream().read(resp);
            if (n > 0) cout.write(resp, 0, n);
            up.close();
        } catch(Exception e) {
            String resp = "HTTP/1.1 502 Bad Gateway\r\n\r\n";
            cout.write(resp.getBytes());
        }
        client.close();
    }

    // ── Game Transport TCP ──────────────────────────────────────────
    // Mirror использует TCP с length-prefixed пакетами (ushort len + payload)
    // или KCP/UDP. В TCP режиме форвардим с патчингом Mirror пакетов.
    private void handleGameTransport(Socket client, InputStream cin,
                                     OutputStream cout, byte[] peek, int peekLen) throws Exception {
        if (gameServerHost == null) {
            // Не знаем куда форвардить — дропаем
            client.close();
            return;
        }

        Socket upstream = new Socket(gameServerHost, gameServerPort);
        upstream.setTcpNoDelay(true);
        client.setTcpNoDelay(true);
        client.setSoTimeout(0);

        // Отправляем peek байты upstream
        upstream.getOutputStream().write(peek, 0, peekLen);

        // Bidirectional forward с Mirror packet patching
        Thread t1 = new Thread(() -> forwardMirrorStream(
            cin, upstream.getOutputStream(), true,  "C→S"));
        Thread t2 = new Thread(() -> forwardMirrorStream(
            upstream.getInputStream(), cout,  false, "S→C"));
        t1.start(); t2.start();
        t1.join(); t2.join();
        try { upstream.close(); } catch(Exception ignored) {}
        try { client.close();   } catch(Exception ignored) {}
    }

    // ══════════════════════════════════════════════════════════════════
    // Mirror пакет парсинг и патчинг
    // ══════════════════════════════════════════════════════════════════

    /**
     * Форвард потока с Mirror пакет-уровневым патчингом.
     *
     * Mirror TCP формат (transport layer):
     *   [2 bytes LE: payload_length][payload_length bytes: payload]
     *
     * Payload = NetworkMessage:
     *   [2 bytes LE: msgId][msgId-specific data]
     *
     * Нас интересуют:
     *   - SpawnMessage (S→C): netId(uint) + sceneId(uint) + assetId(uint)
     *                         + position(Vector3=3*float) + rotation(Quaternion=4*float)
     *   - UpdateVarsMessage / SyncVarMessage (S→C): netId + dirty bits + field values
     *   - CommandMessage (C→S): netId + componentIndex + funcHash + payload
     *
     * MessageId определяется при первом коннекте (sniff из первых пакетов).
     * Mirror генерирует id через fnv1a32 хэш имени типа — для конкретного билда
     * id фиксированный. Определяем из script.json если нужно, или снифаем.
     */
    private void forwardMirrorStream(InputStream src, OutputStream dst,
                                     boolean isClientToServer, String dir) {
        DataInputStream dis = new DataInputStream(src);
        try {
            while (running) {
                // Читаем length prefix (2 байта LE)
                byte[] lenBuf = new byte[2];
                dis.readFully(lenBuf);
                int len = ((lenBuf[0] & 0xFF)) | ((lenBuf[1] & 0xFF) << 8);

                if (len <= 0 || len > 65535) {
                    // Не Mirror пакет — форвардим как есть
                    dst.write(lenBuf);
                    dst.flush();
                    continue;
                }

                byte[] payload = new byte[len];
                dis.readFully(payload);

                // Патчим пакет
                byte[] patched = patchMirrorPacket(payload, isClientToServer);

                // Отправляем
                byte[] out = new byte[2 + patched.length];
                out[0] = (byte)(patched.length & 0xFF);
                out[1] = (byte)((patched.length >> 8) & 0xFF);
                System.arraycopy(patched, 0, out, 2, patched.length);
                dst.write(out);
                dst.flush();
            }
        } catch(EOFException | SocketException ignored) {
        } catch(Exception e) {
            Log.d(TAG, dir + " stream ended: " + e.getMessage());
        }
    }

    /**
     * Патчит один Mirror пакет.
     * Возвращает модифицированный payload или оригинал если патч не нужен.
     */
    private byte[] patchMirrorPacket(byte[] payload, boolean clientToServer) {
        if (payload.length < 2) return payload;

        ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        int msgId = buf.getShort(0) & 0xFFFF;

        // Снифаем id первых сообщений для определения SpawnMessage
        // В Mirror: первый msgId после handshake (ready) — это обычно SceneMessage
        // SpawnMessage всегда несёт position (3 float) и rotation (4 float)
        // Мы можем определить его по длине и структуре

        if (!clientToServer) {
            // Сервер → клиент: читаем позиции для ESP
            tryParseSpawnOrSyncVar(payload, msgId);
        } else {
            // Клиент → сервер: патчим если нужно
            if (noClipEnabled) {
                payload = patchCommandMessage(payload, msgId);
            }
        }
        return payload;
    }

    /**
     * Пробует распарсить SpawnMessage или UpdateVarsMessage для извлечения позиций.
     *
     * SpawnMessage layout (Mirror 2024):
     *   msgId(2) + netId(4) + isLocalPlayer(1) + sceneId(8) + assetId(16)
     *   + position(12) + rotation(16) + scale(12) + payload(...)
     *
     * Offset позиции = 2+4+1+8+16 = 31
     */
    private void tryParseSpawnOrSyncVar(byte[] payload, int msgId) {
        if (!espEnabled) return;
        if (payload.length < 43) return;  // минимум для SpawnMessage с позицией

        try {
            ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
            // Пробуем как SpawnMessage: netId @ offset 2
            int netId = b.getInt(2);
            if (netId <= 0 || netId > 100000) return;

            // position @ offset 31 (если это SpawnMessage)
            if (payload.length >= 43) {
                float px = b.getFloat(31);
                float py = b.getFloat(35);
                float pz = b.getFloat(39);

                // Санитарная проверка координат (мир ~[-2000, 2000])
                if (Math.abs(px) < 3000 && Math.abs(py) < 500 && Math.abs(pz) < 3000) {
                    playerPositions.put(netId, new float[]{px, py, pz});
                }
            }
        } catch(Exception ignored) {}
    }

    /**
     * Патчит CommandMessage (клиент → сервер) для NoClip.
     *
     * CommandMessage layout:
     *   msgId(2) + netId(4) + componentIndex(1) + functionHash(4) + payload(...)
     *
     * payload для движения (PlayerController.CmdMove или похожий):
     *   содержит Vector3 position + Vector3 velocity + ...
     *
     * NoClip: зажимаем Y-velocity = 0, убираем collision flags.
     * Осторожно: HH сервер проверяет вертикальные отклонения через
     *   flyhackDistanceVertical — поэтому изменяем только горизонталь.
     */
    private byte[] patchCommandMessage(byte[] payload, int msgId) {
        // Без знания точного functionHash — патч небезопасен (можем сломать пакет).
        // Возвращаем оригинал пока не определены хэши из dump.cs.
        // TODO: извлечь hash из dump.cs для CmdMove/CmdSetPosition
        return payload;
    }

    // ══════════════════════════════════════════════════════════════════
    // Простой stream forward (без Mirror парсинга — для HTTP)
    // ══════════════════════════════════════════════════════════════════
    private void forwardStream(InputStream src, OutputStream dst, boolean patch) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = src.read(buf)) > 0) {
                dst.write(buf, 0, n);
                dst.flush();
            }
        } catch(Exception ignored) {}
    }

    // ══════════════════════════════════════════════════════════════════
    // VPN Service (Android VpnService — рут НЕ нужен)
    // ══════════════════════════════════════════════════════════════════

    /**
     * Запускает RootWareVpnService если пользователь уже дал разрешение.
     * Если нет — сервис сам покажет диалог через startActivityForResult.
     *
     * VPN-режим перехватывает UDP пакеты игры (Mirror KCP transport)
     * без необходимости ручной настройки Wi-Fi прокси.
     */
    private void startVpnIfAvailable() {
        try {
            Intent vpnIntent = android.net.VpnService.prepare(ctx);
            if (vpnIntent == null) {
                // Разрешение уже есть — стартуем сервис
                Intent si = new Intent(ctx, RootWareVpnService.class);
                si.putExtra("port", localPort);
                ctx.startService(si);
                status("VPN перехват активирован");
            } else {
                // Нужно разрешение — уведомляем пользователя
                status("Для VPN-режима: выдай разрешение VPN в настройках\n"
                     + "или используй ручной Wi-Fi прокси 127.0.0.1:" + localPort);
            }
        } catch(Exception e) {
            Log.d(TAG, "VPN unavailable: " + e.getMessage());
        }
    }

    private void stopVpn() {
        try {
            Intent si = new Intent(ctx, RootWareVpnService.class);
            ctx.stopService(si);
        } catch(Exception ignored) {}
    }

    // ══════════════════════════════════════════════════════════════════
    // Helpers
    // ══════════════════════════════════════════════════════════════════
    private void status(String msg) {
        Log.d(TAG, msg);
        if (statusListener != null) statusListener.onStatus(msg);
    }
}
