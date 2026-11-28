package com.rootware.cheat.proxy;

import android.net.*;
import android.os.*;
import android.util.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * RootWareVpnService — TUN-интерфейс для перехвата UDP без рута.
 *
 * Схема:
 *   Игра → TUN (наш VPN) → RootWareVpnService.readLoop()
 *     → patchIpPacket() → реальный сервер
 *   Сервер → readLoop() → patchIpPacket() → TUN → игра
 *
 * UDP пакеты Mirror KCP:
 *   IP header (20б) + UDP header (8б) + KCP header (24б) + Mirror payload
 *
 * Мы работаем на уровне IP пакетов (TUN = Layer 3).
 *
 * Что фильтруем по dest port:
 *   7777 (Mirror default) — game transport
 *   Всё остальное форвардим без патчинга.
 *
 * В AndroidManifest нужно:
 *   <service android:name=".proxy.RootWareVpnService"
 *            android:permission="android.permission.BIND_VPN_SERVICE">
 *     <intent-filter>
 *       <action android:name="android.net.VpnService"/>
 *     </intent-filter>
 *   </service>
 */
public class RootWareVpnService extends VpnService {

    private static final String TAG      = "RootWareVPN";
    private static final int    GAME_PORT = 7777;   // Mirror default UDP port
    private static final int    MTU      = 1500;

    private ParcelFileDescriptor vpnInterface;
    private volatile boolean     running = false;
    private int                  proxyPort = 8899;

    // Кэш реальных сервер-адресов (для форварда после перехвата)
    // key = gameServerIP:port, value = DatagramChannel к серверу
    private final Map<String, DatagramChannel> serverChannels = new ConcurrentHashMap<>();

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) proxyPort = intent.getIntExtra("port", 8899);
        new Thread(this::runVpn, "vpn-main").start();
        return START_STICKY;
    }

    private void runVpn() {
        try {
            // Поднимаем TUN интерфейс
            Builder b = new Builder();
            b.addAddress("10.233.0.1", 24);         // наш VPN IP
            b.addRoute("0.0.0.0", 0);               // перехватываем весь трафик
            b.addDnsServer("8.8.8.8");
            b.setMtu(MTU);
            b.setSession("RootWare");

            // Не перехватываем свой трафик (иначе рекурсия)
            b.addDisallowedApplication(getPackageName());

            // Перехватываем только целевую игру
            try {
                b.addAllowedApplication("com.catsbit.oxidesurvivali");
            } catch(Exception e) {
                // если addAllowedApplication не работает — перехватываем всё
            }

            vpnInterface = b.establish();
            if (vpnInterface == null) {
                Log.e(TAG, "VPN establish failed");
                return;
            }

            running = true;
            Log.d(TAG, "VPN interface established");

            // Два потока: TUN → Server и Server → TUN
            FileDescriptor fd = vpnInterface.getFileDescriptor();
            FileInputStream  tun_in  = new FileInputStream(fd);
            FileOutputStream tun_out = new FileOutputStream(fd);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            pool.submit(() -> tunToServer(tun_in, tun_out));
            pool.submit(() -> serverToTun(tun_out));

        } catch(Exception e) {
            Log.e(TAG, "VPN error: " + e.getMessage());
        }
    }

    // ── TUN → Server (исходящие пакеты от игры) ──────────────────────
    private void tunToServer(FileInputStream tun_in, FileOutputStream tun_out) {
        byte[] pkt = new byte[MTU];
        while (running) {
            try {
                int n = tun_in.read(pkt);
                if (n <= 0) continue;

                byte[] ip = Arrays.copyOf(pkt, n);

                // Парсим IP заголовок
                if (!isIPv4(ip)) {
                    // IPv6 — пропускаем без изменений (форвардим напрямую)
                    forwardRaw(ip, tun_out);
                    continue;
                }

                int protocol = ip[9] & 0xFF;  // 17 = UDP, 6 = TCP
                if (protocol == 17) {
                    // UDP — проверяем порт
                    int destPort = getUdpDestPort(ip);
                    if (destPort == GAME_PORT) {
                        // Перехватываем game transport
                        byte[] patched = patchOutgoingUdp(ip);
                        forwardUdpToServer(patched, tun_out);
                        continue;
                    }
                }

                // Всё остальное — форвардим через обычный сокет
                forwardRaw(ip, tun_out);

            } catch(Exception e) {
                if (running) Log.d(TAG, "tunToServer: " + e.getMessage());
            }
        }
    }

    // ── Server → TUN (входящие пакеты от сервера) ────────────────────
    private void serverToTun(FileOutputStream tun_out) {
        // Слушаем ответы от всех DatagramChannel и пишем их обратно в TUN
        // с восстановленными src/dst (swap src↔dst для игры)
        Selector selector;
        try { selector = Selector.open(); } catch(Exception e) { return; }

        while (running) {
            try {
                // Опрашиваем все открытые server channels
                for (Map.Entry<String, DatagramChannel> entry : serverChannels.entrySet()) {
                    DatagramChannel ch = entry.getValue();
                    ByteBuffer buf = ByteBuffer.allocate(MTU);
                    InetSocketAddress src = (InetSocketAddress) ch.receive(buf);
                    if (src == null) continue;

                    buf.flip();
                    byte[] udpPayload = new byte[buf.remaining()];
                    buf.get(udpPayload);

                    // Патчим входящий UDP (ESP: читаем позиции)
                    patchIncomingUdp(udpPayload, src);

                    // Строим IP пакет обратно в TUN (src=server, dst=10.233.0.1)
                    byte[] ipPkt = buildUdpIpPacket(
                        src.getAddress().getAddress(),
                        new byte[]{10,  (byte)233, 0, 1},
                        (short) src.getPort(),
                        (short) GAME_PORT,
                        udpPayload
                    );
                    tun_out.write(ipPkt);
                    tun_out.flush();
                }
                Thread.sleep(1);
            } catch(Exception e) {
                if (running) Log.d(TAG, "serverToTun: " + e.getMessage());
            }
        }
    }

    // ── Патчинг исходящих UDP (игра → сервер) ────────────────────────
    /**
     * Перехватывает KCP/Mirror UDP пакеты.
     *
     * KCP header (24 байта):
     *   conv(4) + cmd(1) + frg(1) + wnd(2) + ts(4) + sn(4) + una(4) + len(4)
     *
     * После KCP header идёт Mirror payload:
     *   msgId(2) + ...
     *
     * UDP payload offset в IP пакете = IP_header_len + 8 (UDP header)
     * IP header len = (ip[0] & 0xF) * 4
     */
    private byte[] patchOutgoingUdp(byte[] ip) {
        try {
            int ipHdrLen  = (ip[0] & 0xF) * 4;
            int udpOffset = ipHdrLen;
            // UDP header: src_port(2) dst_port(2) len(2) checksum(2)
            int payloadOffset = udpOffset + 8;
            int payloadLen    = ip.length - payloadOffset;

            if (payloadLen < 24 + 2) return ip;  // слишком мало для KCP+Mirror

            // KCP + Mirror msg
            int mirrorOffset = payloadOffset + 24;  // пропускаем KCP header
            if (mirrorOffset + 2 > ip.length) return ip;

            // Здесь можно патчить Mirror CommandMessage
            // Пока возвращаем как есть
        } catch(Exception ignored) {}
        return ip;
    }

    // ── Патчинг входящих UDP (сервер → игра) ─────────────────────────
    private void patchIncomingUdp(byte[] payload, InetSocketAddress src) {
        // ESP: пробуем распарсить Mirror SpawnMessage из KCP payload
        try {
            if (payload.length < 24 + 2) return;
            int mirrorOffset = 24;  // после KCP header
            // Mirror msgId
            int msgId = ((payload[mirrorOffset] & 0xFF)) | ((payload[mirrorOffset+1] & 0xFF) << 8);
            // SpawnMessage обычно msgId ~1-10 в начале сессии
            // Позиция @ mirrorOffset + 2 + 4 (netId) + 1 + 8 + 16 = mirrorOffset + 31
            int posOff = mirrorOffset + 31;
            if (posOff + 12 <= payload.length) {
                ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                int   netId = b.getInt(mirrorOffset + 2);
                float px    = b.getFloat(posOff);
                float py    = b.getFloat(posOff + 4);
                float pz    = b.getFloat(posOff + 8);
                if (netId > 0 && netId < 100000 &&
                    Math.abs(px) < 3000 && Math.abs(py) < 500 && Math.abs(pz) < 3000) {
                    // сохраняем в ProxyEngine через статику или broadcast
                    // (в реальной реализации ProxyEngine и VpnService шарят состояние)
                    Log.v(TAG, "ESP: netId=" + netId + " pos=" + px + "," + py + "," + pz);
                }
            }
        } catch(Exception ignored) {}
    }

    // ── Форвард UDP к реальному серверу ──────────────────────────────
    private void forwardUdpToServer(byte[] ip, FileOutputStream tun_out) {
        try {
            int ipHdrLen = (ip[0] & 0xF) * 4;

            // Dest IP из IP header (bytes 16-19)
            byte[] destIp = {ip[16], ip[17], ip[18], ip[19]};
            int    destPort = getUdpDestPort(ip);
            int    payloadOffset = ipHdrLen + 8;
            byte[] udpPayload = Arrays.copyOfRange(ip, payloadOffset, ip.length);

            String key = Arrays.toString(destIp) + ":" + destPort;
            DatagramChannel ch = serverChannels.get(key);
            if (ch == null) {
                ch = DatagramChannel.open();
                ch.configureBlocking(false);
                // Важно: protect() чтобы трафик не шёл через наш же VPN (рекурсия)
                protect(ch.socket());
                serverChannels.put(key, ch);
            }

            InetAddress addr = InetAddress.getByAddress(destIp);
            ch.send(ByteBuffer.wrap(udpPayload), new InetSocketAddress(addr, destPort));
        } catch(Exception e) {
            Log.d(TAG, "forwardUdpToServer: " + e.getMessage());
        }
    }

    // ── Форвард raw IP пакета (non-game трафик) ───────────────────────
    private void forwardRaw(byte[] ip, FileOutputStream tun_out) {
        // Для non-game трафика: пишем напрямую обратно в TUN
        // TUN route 0.0.0.0/0 → ядро само отправит через реальный интерфейс
        // если мы используем addRoute только для game IP — остальное идёт нормально
        // В нашей реализации addRoute("0.0.0.0",0) перехватывает всё,
        // поэтому non-game надо реально форвардить через DatagramSocket
        try {
            // Упрощённо: для TCP создаём соединение, для UDP аналогично
            // Полная реализация требует userspace TCP stack (lwIP и т.п.)
            // Для MVP — просто дропаем non-game трафик если addAllowedApplication работает
            // (тогда только game трафик попадает к нам)
        } catch(Exception ignored) {}
    }

    // ── IP/UDP helpers ────────────────────────────────────────────────
    private boolean isIPv4(byte[] pkt) {
        return pkt.length > 0 && (pkt[0] >> 4) == 4;
    }

    private int getUdpDestPort(byte[] ip) {
        int ipHdrLen = (ip[0] & 0xF) * 4;
        // UDP dest port @ ipHdrLen + 2
        return ((ip[ipHdrLen+2] & 0xFF) << 8) | (ip[ipHdrLen+3] & 0xFF);
    }

    private byte[] buildUdpIpPacket(byte[] srcIp, byte[] dstIp,
                                     short srcPort, short dstPort, byte[] payload) {
        int totalLen = 20 + 8 + payload.length;
        ByteBuffer b = ByteBuffer.allocate(totalLen);

        // IP header
        b.put((byte)0x45);                       // version=4, IHL=5
        b.put((byte)0x00);                       // DSCP/ECN
        b.putShort((short)totalLen);             // total length
        b.putShort((short)0);                    // ID
        b.putShort((short)0x4000);               // flags: DF
        b.put((byte)64);                         // TTL
        b.put((byte)17);                         // protocol: UDP
        b.putShort((short)0);                    // checksum (placeholder)
        b.put(srcIp);
        b.put(dstIp);

        // IP checksum
        byte[] ipHdr = Arrays.copyOfRange(b.array(), 0, 20);
        b.putShort(10, ipChecksum(ipHdr));

        // UDP header
        b.putShort(srcPort);
        b.putShort(dstPort);
        b.putShort((short)(8 + payload.length));
        b.putShort((short)0);                    // UDP checksum (опционально для IPv4)

        // Payload
        b.put(payload);
        return b.array();
    }

    private short ipChecksum(byte[] header) {
        int sum = 0;
        for (int i = 0; i < header.length; i += 2) {
            sum += ((header[i] & 0xFF) << 8) | (header[i+1] & 0xFF);
        }
        while ((sum >> 16) != 0) sum = (sum & 0xFFFF) + (sum >> 16);
        return (short)(~sum & 0xFFFF);
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (vpnInterface != null) vpnInterface.close(); } catch(Exception e) {}
        for (DatagramChannel ch : serverChannels.values())
            try { ch.close(); } catch(Exception ignored) {}
        serverChannels.clear();
        super.onDestroy();
    }
}
