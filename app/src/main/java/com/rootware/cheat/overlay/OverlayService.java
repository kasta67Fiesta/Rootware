package com.rootware.cheat.overlay;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import com.rootware.cheat.network.FridaConnector;
import com.rootware.cheat.spoof.SpooferEngine;

/**
 * OverlayService — два состояния:
 *
 *  [1] Главное меню (пока не заинжектились):
 *        кнопка Inject | Spoof ID | (Fast/Full Reboot) | Telegram
 *
 *  [2] После Inject:
 *        - запускается игра (startActivity com.catsbit.oxidesurvivali)
 *        - главное меню скрывается
 *        - поверх игры показывается MenuView (root.exe ImGui меню)
 *        - MenuView.Misc → "Выйти" → скрывает MenuView, показывает главное меню
 */
public class OverlayService extends Service {

    public static CheatConfig config = new CheatConfig();

    private static final String GAME_PKG = "com.catsbit.oxidesurvivali";
    private static final String TG_URL   = "https://t.me/+WDUFyHgCpLo0MTUy";
    private static final int    NOTIF_ID = 1337;

    private FridaConnector frida;
    private boolean        injected = false;

    private SpooferEngine spoofer;
    private boolean       spoofRunning = false;

    private WindowManager wm;

    // ── Главное меню ──
    private LinearLayout mainOverlay;
    private Button       injBtn;
    private TextView     injStatus;
    private LinearLayout rebootRow;
    private TextView     spoofLog;

    // ── In-game меню ──
    private MenuView menuView;
    private WindowManager.LayoutParams menuParams;

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(NOTIF_ID, buildNotif());
        wm      = (WindowManager) getSystemService(WINDOW_SERVICE);
        spoofer = new SpooferEngine(this);
        buildMainUI();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (frida != null) frida.disconnect();
        removeView(mainOverlay);
        removeView(menuView);
    }

    // ══════════════════════════════════════════════════════════════════
    // Главное меню
    // ══════════════════════════════════════════════════════════════════
    private void buildMainUI() {
        mainOverlay = new LinearLayout(this);
        mainOverlay.setOrientation(LinearLayout.VERTICAL);
        mainOverlay.setBackgroundColor(0xED0d0d0d);
        mainOverlay.setPadding(dp(14), dp(14), dp(14), dp(14));

        // Шапка
        LinearLayout hdr = new LinearLayout(this);
        hdr.setPadding(0, 0, 0, dp(10));
        TextView title = tv("root.exe", 13, 0xFFFFFFFF, true);
        hdr.addView(title, new LinearLayout.LayoutParams(0, LP.WC, 1f));
        hdr.addView(tv("· · ·", 10, 0xFF444444, false));
        mainOverlay.addView(hdr);

        // Inject
        injBtn = btn("Inject", v -> toggleInject());
        styleBtn(injBtn, 0xFF1a2f4a, 0xFF4a9eff);
        mainOverlay.addView(injBtn, fullW());

        injStatus = tv("не подключено", 10, 0xFF444444, false);
        injStatus.setGravity(Gravity.CENTER);
        injStatus.setPadding(0, dp(3), 0, dp(5));
        mainOverlay.addView(injStatus);

        // Divider
        mainOverlay.addView(divider(10));

        // Spoof
        mainOverlay.addView(tv("SPOOFER", 9, 0xFF555555, false));
        Button spoofBtn = btn("Spoof ID", v -> runSpoof());
        styleBtn(spoofBtn, 0xFF0f1f0f, 0xFF2a5a2a);
        spoofBtn.setTextColor(0xFF5aff5a);
        mainOverlay.addView(spoofBtn, fullW());

        // Reboot row (скрыт)
        rebootRow = new LinearLayout(this);
        rebootRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rrp = new LinearLayout.LayoutParams(LP.MATCH, LP.WC);
        rrp.setMargins(0, dp(6), 0, 0);
        rebootRow.setLayoutParams(rrp);
        rebootRow.setVisibility(View.GONE);

        Button fastBtn = btn("Fast Reboot", v ->
            spoofer.fastReboot(logCb()));
        styleBtn(fastBtn, 0xFF1a1a30, 0xFF4a4aaa);
        fastBtn.setTextColor(0xFF8a8aff);
        fastBtn.setTextSize(10);
        rebootRow.addView(fastBtn, new LinearLayout.LayoutParams(0, LP.WC, 1f));

        rebootRow.addView(spacer(6));

        Button fullBtn = btn("Full Reboot", v ->
            spoofer.fullReboot(logCb()));
        styleBtn(fullBtn, 0xFF2a1a0d, 0xFF8a5a2a);
        fullBtn.setTextColor(0xFFffaa5a);
        fullBtn.setTextSize(10);
        rebootRow.addView(fullBtn, new LinearLayout.LayoutParams(0, LP.WC, 1f));

        mainOverlay.addView(rebootRow);

        // Spoof log
        spoofLog = tv("", 9, 0xFF3a9a3a, false);
        spoofLog.setBackgroundColor(0xFF070f07);
        spoofLog.setPadding(dp(6), dp(4), dp(6), dp(4));
        spoofLog.setVisibility(View.GONE);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LP.MATCH, LP.WC);
        slp.setMargins(0, dp(5), 0, 0);
        spoofLog.setLayoutParams(slp);
        mainOverlay.addView(spoofLog);

        // Divider
        mainOverlay.addView(divider(10));

        // Telegram
        Button tgBtn = btn("Telegram", v -> openTelegram());
        styleBtn(tgBtn, 0xFF0d1f2d, 0xFF1e5a8a);
        tgBtn.setTextColor(0xFF3a9adf);
        mainOverlay.addView(tgBtn, fullW());

        // Drag
        mainOverlay.setOnTouchListener(makeDrag(mainOverlay));

        // Add to WM
        WindowManager.LayoutParams p = overlayParams(dp(200), LP.WC);
        p.x = dp(10); p.y = dp(60);
        wm.addView(mainOverlay, p);
    }

    // ══════════════════════════════════════════════════════════════════
    // Inject → запуск игры + показ MenuView
    // ══════════════════════════════════════════════════════════════════
    private void toggleInject() {
        if (!injected) {
            // Подключаем Frida
            if (frida == null) frida = new FridaConnector(this);
            frida.connect();
            injected = true;

            // Запускаем игру
            launchGame();

            // Небольшая задержка чтобы игра успела загрузиться
            new Handler(Looper.getMainLooper()).postDelayed(this::showGameMenu, 1500);

        } else {
            // Отключаем
            if (frida != null) frida.disconnect();
            injected = false;
            hideGameMenu();
            injBtn.setText("Inject");
            styleBtn(injBtn, 0xFF1a2f4a, 0xFF4a9eff);
            injBtn.setTextColor(0xFF4a9eff);
            injStatus.setText("не подключено");
            injStatus.setTextColor(0xFF444444);
        }
    }

    private void launchGame() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(GAME_PKG);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
            }
        } catch(Exception e) {
            // игра не установлена — просто показываем меню
        }
    }

    // ── Показать in-game MenuView ─────────────────────────────────────
    private void showGameMenu() {
        if (menuView != null) return;

        // Обновляем кнопку
        injBtn.setText("Injected");
        styleBtn(injBtn, 0xFF1a3a1a, 0xFF4aff6a);
        injBtn.setTextColor(0xFF4aff6a);
        injStatus.setText("✓ gadget подключён");
        injStatus.setTextColor(0xFF3a8a3a);

        // Создаём MenuView
        menuView = new MenuView(this);

        // Когда что-то меняется — пушим конфиг во Frida
        menuView.setOnStateChanged(state -> {
            syncStateToConfig(state);
            if (frida != null && frida.isReady()) frida.sendConfig(config);
        });

        // Кнопка Выйти в Misc
        menuView.setOnExitListener(() -> {
            hideGameMenu();
            // Кнопка обратно в Inject
            injBtn.setText("Inject");
            styleBtn(injBtn, 0xFF1a2f4a, 0xFF4a9eff);
            injBtn.setTextColor(0xFF4a9eff);
            injStatus.setText("не подключено");
            injStatus.setTextColor(0xFF444444);
            if (frida != null) frida.disconnect();
            injected = false;
        });

        menuParams = overlayParams(LP.MATCH, LP.MATCH);
        menuParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        // Убираем FLAG_NOT_FOCUSABLE чтобы меню получало touch
        menuParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;

        wm.addView(menuView, menuParams);
    }

    private void hideGameMenu() {
        removeView(menuView);
        menuView = null;
    }

    // Синхронизируем MenuView.State → CheatConfig
    private void syncStateToConfig(MenuView.State s) {
        config.aimbot.enabled    = s.showFOV || s.adsOnly;  // упрощённо
        config.aimbot.fov        = s.aimFov;
        config.aimbot.smooth     = s.aimSmooth / 200f;
        config.aimbot.bone       = s.aimBone;
        config.aimbot.silent     = s.silentAim;
        config.esp.players       = s.espPlayers;
        config.esp.boxes         = s.espBoxes;
        config.esp.health        = s.espHealth;
        config.esp.names         = s.espNames;
        config.esp.skeletons     = s.espSkeletons;
        config.esp.loot          = s.espLoot;
        config.esp.airdrops      = s.espAirdrops;
        config.esp.distance      = s.espDistance;
        config.misc.fastLoot     = s.fastLoot;
        config.misc.nightMode    = s.nightMode;
        config.misc.freecam      = s.freecam;
        config.misc.noRecoil     = s.noRecoil;
        config.misc.magicBullets = s.magicBullets;
        config.misc.skipAds      = s.skipAds;
        config.antiac.bypassHH   = s.bypassHH;
    }

    // ══════════════════════════════════════════════════════════════════
    // Spoof
    // ══════════════════════════════════════════════════════════════════
    private void runSpoof() {
        if (spoofRunning) return;
        spoofRunning = true;
        spoofLog.setText("");
        spoofLog.setVisibility(View.VISIBLE);
        rebootRow.setVisibility(View.GONE);

        spoofer.spoof(new SpooferEngine.Callback() {
            @Override public void onLog(String line) {
                ui(() -> spoofLog.append(line + "\n"));
            }
            @Override public void onDone(boolean ok, int count) {
                spoofRunning = false;
                ui(() -> {
                    spoofLog.append(ok
                        ? "✓ готово (" + count + " приложений)\nперезагрузите!"
                        : "✗ ошибка");
                    if (ok) rebootRow.setVisibility(View.VISIBLE);
                });
            }
        });
    }

    private SpooferEngine.Callback logCb() {
        return new SpooferEngine.Callback() {
            @Override public void onLog(String line) {
                ui(() -> spoofLog.append(line + "\n"));
            }
            @Override public void onDone(boolean ok, int count) {}
        };
    }

    // ══════════════════════════════════════════════════════════════════
    // Telegram
    // ══════════════════════════════════════════════════════════════════
    private void openTelegram() {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(TG_URL));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch(Exception ignored) {}
    }

    // ══════════════════════════════════════════════════════════════════
    // UI helpers
    // ══════════════════════════════════════════════════════════════════
    private static class LP {
        static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
        static final int WC    = LinearLayout.LayoutParams.WRAP_CONTENT;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void ui(Runnable r) {
        new Handler(Looper.getMainLooper()).post(r);
    }

    private TextView tv(String text, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(android.graphics.Typeface.MONOSPACE, bold ? android.graphics.Typeface.BOLD : 0);
        return t;
    }

    private Button btn(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(12);
        b.setTypeface(android.graphics.Typeface.MONOSPACE);
        b.setOnClickListener(l);
        return b;
    }

    private void styleBtn(Button b, int bg, int border) {
        b.setBackgroundColor(bg);
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
    }

    private LinearLayout.LayoutParams fullW() {
        return new LinearLayout.LayoutParams(LP.MATCH, LP.WC);
    }

    private View divider(int topMargin) {
        View v = new View(this);
        v.setBackgroundColor(0xFF222222);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LP.MATCH, 1);
        p.setMargins(0, dp(topMargin), 0, dp(topMargin));
        v.setLayoutParams(p);
        return v;
    }

    private View spacer(int widthDp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(widthDp), 0));
        return v;
    }

    private void removeView(View v) {
        if (v != null) try { wm.removeView(v); } catch(Exception ignored) {}
    }

    private WindowManager.LayoutParams overlayParams(int w, int h) {
        return new WindowManager.LayoutParams(
            w, h,
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        );
    }

    private View.OnTouchListener makeDrag(View target) {
        return new View.OnTouchListener() {
            float ix, iy, tx, ty;
            @Override public boolean onTouch(View v, MotionEvent e) {
                WindowManager.LayoutParams p =
                    (WindowManager.LayoutParams) target.getLayoutParams();
                switch(e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        ix = p.x; iy = p.y; tx = e.getRawX(); ty = e.getRawY();
                        return false;
                    case MotionEvent.ACTION_MOVE:
                        p.x = (int)(ix + e.getRawX() - tx);
                        p.y = (int)(iy + e.getRawY() - ty);
                        wm.updateViewLayout(target, p);
                        return true;
                }
                return false;
            }
        };
    }

    private Notification buildNotif() {
        String ch = "rw";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                .createNotificationChannel(new NotificationChannel(
                    ch, "RootWare", NotificationManager.IMPORTANCE_LOW));
        return new Notification.Builder(this, ch)
            .setContentTitle("root.exe").setContentText("активен")
            .setSmallIcon(android.R.drawable.ic_menu_view).build();
    }
}
