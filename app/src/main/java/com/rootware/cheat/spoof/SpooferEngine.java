package com.rootware.cheat.spoof;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.io.*;
import java.util.*;

/**
 * SpooferEngine — рандомизирует SSAID всех приложений + системный android_id.
 *
 * Логика портирована из peaxf_spoofer.sh (без проверки ключа Peaxf).
 *
 * Требует рут. Использует те же команды что и оригинальный sh-скрипт:
 *   abx2xml  — декодирует бинарный XML Android
 *   xml2abx  — кодирует обратно
 *   settings  — чтение/запись secure settings
 *
 * SSAID файл: /data/system/users/0/settings_ssaid.xml
 * Временный : /data/local/tmp/s.xml
 * Бэкап     : /data/local/tmp/settings_ssaid.xml.bak
 * Маппинг   : /data/local/tmp/ssid_map.txt
 */
public class SpooferEngine {

    private static final String TAG = "SpooferEngine";

    private static final String SSAID_FILE   = "/data/system/users/0/settings_ssaid.xml";
    private static final String TMP_XML      = "/data/local/tmp/s.xml";
    private static final String TMP_BAK      = "/data/local/tmp/settings_ssaid.xml.bak";
    private static final String TMP_MAP      = "/data/local/tmp/ssid_map.txt";

    public interface Callback {
        void onLog(String line);
        void onDone(boolean success, int count);
    }

    private final Context  ctx;
    private final Handler  main;
    private volatile boolean running = false;

    // Запомненный старый android_id — для fast reboot не нужен,
    // но нужен если пользователь захочет restore (оставлено в map-файле)
    private String oldAndroidId = null;
    private int    lastCount    = 0;

    public SpooferEngine(Context ctx) {
        this.ctx  = ctx;
        this.main = new Handler(Looper.getMainLooper());
    }

    // ══════════════════════════════════════════════════════════════════
    // Запуск спуфа
    // ══════════════════════════════════════════════════════════════════
    public void spoof(Callback cb) {
        if (running) return;
        running = true;
        new Thread(() -> doSpoof(cb), "spoofer").start();
    }

    private void doSpoof(Callback cb) {
        try {
            log(cb, "Проверяем инструменты...");

            if (!toolExists("abx2xml") || !toolExists("xml2abx")) {
                log(cb, "Ошибка: abx2xml/xml2abx не найдены");
                done(cb, false, 0);
                return;
            }

            if (!fileExists(SSAID_FILE)) {
                log(cb, "Ошибка: SSAID файл не найден");
                done(cb, false, 0);
                return;
            }

            // Запоминаем старый android_id
            oldAndroidId = su("settings get secure android_id").trim();
            log(cb, "Старый android_id: " + oldAndroidId);

            // abx2xml -> tmp
            log(cb, "Декодируем SSAID XML...");
            su("abx2xml " + SSAID_FILE + " " + TMP_XML);

            if (!fileSizeOk(TMP_XML)) {
                log(cb, "Ошибка чтения SSAID XML");
                done(cb, false, 0);
                return;
            }

            // Создаём бэкап
            su("cp -p " + SSAID_FILE + " " + TMP_BAK);

            // Читаем все 16-символьные hex ID (кроме android пакета)
            log(cb, "Читаем ID приложений...");
            String xmlContent = su("cat " + TMP_XML);
            List<String[]> entries = parseIds(xmlContent);

            if (entries.isEmpty()) {
                su("rm -f " + TMP_XML);
                log(cb, "ID приложений не найдены");
                done(cb, false, 0);
                return;
            }

            log(cb, "Найдено приложений: " + entries.size());

            // Генерируем новые ID и заменяем
            StringBuilder mapContent = new StringBuilder();
            String modifiedXml = xmlContent;

            for (String[] e : entries) {
                // e[0] = pkg, e[1] = old id
                String newId = randomHex16();
                mapContent.append(e[0]).append("|").append(e[1]).append("|").append(newId).append("\n");
                // Замена в XML
                modifiedXml = modifiedXml.replace(e[1], newId);
                log(cb, e[0] + ": " + e[1].substring(0,8) + "... → " + newId.substring(0,8) + "...");
            }

            // Пишем изменённый XML во tmp
            writeTmp(TMP_XML, modifiedXml);

            // Пишем map
            writeTmp(TMP_MAP, mapContent.toString());

            // xml2abx -> оригинальный файл
            log(cb, "Записываем новый SSAID...");
            String result = su("xml2abx " + TMP_XML + " " + SSAID_FILE);

            if (!fileExists(SSAID_FILE)) {
                // откат
                su("cp -p " + TMP_BAK + " " + SSAID_FILE);
                log(cb, "Ошибка записи, откат");
                done(cb, false, 0);
                return;
            }

            // Восстанавливаем права как в оригинале
            su("chown system:system " + SSAID_FILE);
            su("chmod 600 " + SSAID_FILE);
            su("restorecon " + SSAID_FILE);

            // Меняем системный android_id
            String newAndroidId = randomHex16();
            su("settings put secure android_id " + newAndroidId);
            log(cb, "Новый android_id: " + newAndroidId);

            su("rm -f " + TMP_XML);

            lastCount = entries.size();
            log(cb, "Готово. Приложений изменено: " + lastCount);
            log(cb, "Перезагрузите телефон.");

            done(cb, true, lastCount);

        } catch(Exception e) {
            log(cb, "Исключение: " + e.getMessage());
            done(cb, false, 0);
        } finally {
            running = false;
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // Парсинг ID из XML
    // ══════════════════════════════════════════════════════════════════
    // Ищем строки вида: ... package="com.xxx" ... value="<16 hex chars>" ...
    // Исключаем package="android"
    private List<String[]> parseIds(String xml) {
        List<String[]> result = new ArrayList<>();
        Set<String>    seen   = new HashSet<>();

        String[] lines = xml.split("\n");
        for (String line : lines) {
            if (!line.contains("package=")) continue;
            if (line.contains("package=\"android\"")) continue;

            // Извлекаем value=
            String valueId = extractAttr(line, "value");
            if (valueId == null || !valueId.matches("[0-9a-f]{16}")) continue;
            if (seen.contains(valueId)) continue;

            String pkg = extractAttr(line, "package");
            if (pkg == null) continue;

            seen.add(valueId);
            result.add(new String[]{pkg, valueId});
        }
        return result;
    }

    private String extractAttr(String line, String attr) {
        String needle = attr + "=\"";
        int start = line.indexOf(needle);
        if (start < 0) return null;
        start += needle.length();
        int end = line.indexOf("\"", start);
        if (end < 0) return null;
        return line.substring(start, end);
    }

    // ══════════════════════════════════════════════════════════════════
    // Reboot helpers
    // ══════════════════════════════════════════════════════════════════

    /** Fast reboot — рестарт Zygote, как в оригинале */
    public void fastReboot(Callback cb) {
        new Thread(() -> {
            log(cb, "Fast Reboot: перезапуск Zygote...");
            su("sync");
            try { Thread.sleep(500); } catch(Exception ignored) {}
            String r = su("setprop ctl.restart zygote");
            if (r.trim().isEmpty()) {
                // fallback
                su("killall zygote");
            }
            log(cb, "Zygote перезапущен.");
            done(cb, true, 0);
        }, "fast-reboot").start();
    }

    /** Full reboot */
    public void fullReboot(Callback cb) {
        new Thread(() -> {
            log(cb, "Full Reboot через 3 секунды...");
            su("sync");
            try { Thread.sleep(3000); } catch(Exception ignored) {}
            String r = su("reboot");
            if (!r.trim().isEmpty()) su("svc power reboot");
        }, "full-reboot").start();
    }

    // ══════════════════════════════════════════════════════════════════
    // Helpers
    // ══════════════════════════════════════════════════════════════════
    private String su(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append("\n");
            p.waitFor();
            return sb.toString();
        } catch(Exception e) {
            Log.e(TAG, "su error: " + e.getMessage());
            return "";
        }
    }

    private boolean toolExists(String tool) {
        String r = su("command -v " + tool + " 2>/dev/null");
        return !r.trim().isEmpty();
    }

    private boolean fileExists(String path) {
        return !su("[ -f " + path + " ] && echo yes").trim().isEmpty();
    }

    private boolean fileSizeOk(String path) {
        String size = su("wc -c < " + path + " 2>/dev/null").trim();
        try { return Integer.parseInt(size) > 0; }
        catch(Exception e) { return false; }
    }

    private String randomHex16() {
        // 8 случайных байт → 16 hex символов
        Random rnd = new Random();
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 8; i++) sb.append(String.format("%02x", rnd.nextInt(256)));
        return sb.toString();
    }

    private void writeTmp(String path, String content) {
        try {
            // Пишем через процесс чтобы не было проблем с правами tmp
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "tee " + path});
            p.getOutputStream().write(content.getBytes("UTF-8"));
            p.getOutputStream().close();
            p.waitFor();
        } catch(Exception e) {
            Log.e(TAG, "writeTmp: " + e.getMessage());
        }
    }

    private void log(Callback cb, String msg) {
        Log.d(TAG, msg);
        if (cb != null) main.post(() -> cb.onLog(msg));
    }

    private void done(Callback cb, boolean ok, int count) {
        if (cb != null) main.post(() -> cb.onDone(ok, count));
    }
}
