package com.rootware.cheat.overlay;

import android.content.Context;
import android.graphics.*;
import android.view.*;

/**
 * MenuView — ImGui-стайл меню поверх игры.
 *
 * Рисуется через Canvas на прозрачном View.
 * Три вкладки: Aim | Visuals | Misc
 * В Misc — кнопка "Выйти" (скрывает оверлей).
 *
 * Взаимодействие: onTouchEvent обрабатывает:
 *   - нажатие на вкладки
 *   - нажатие на чекбоксы
 *   - drag по слайдерам
 *   - нажатие на "Выйти"
 *   - drag самого меню за заголовок
 */
public class MenuView extends View {

    // ── Callback ──────────────────────────────────────────────────────
    public interface OnExitListener { void onExit(); }
    private OnExitListener exitListener;
    public void setOnExitListener(OnExitListener l) { exitListener = l; }

    // ── Состояние ─────────────────────────────────────────────────────
    public static class State {
        // Aim
        public boolean showFOV      = true;
        public boolean adsOnly      = true;
        public boolean movingLead   = true;
        public boolean memAimbot    = false;
        public int     aimFov       = 120;   // 0-360
        public int     aimSmooth    = 80;    // 0-200
        public int     leadDelay    = 0;     // 0-500
        public int     aimBone      = 0;     // 0=Head,1=Neck,2=Chest,3=Pelvis

        // Visuals
        public boolean espPlayers   = true;
        public boolean espBoxes     = true;
        public boolean espHealth    = true;
        public boolean espNames     = true;
        public boolean espSkeletons = false;
        public boolean espLoot      = true;
        public boolean espAirdrops  = false;
        public int     espDistance  = 300;   // 50-600

        // Misc
        public boolean fastLoot     = true;
        public boolean nightMode    = false;
        public boolean freecam      = false;
        public boolean noRecoil     = false;
        public boolean magicBullets = false;
        public boolean bypassHH     = true;
        public boolean skipAds      = true;
        public boolean silentAim    = false;
    }

    public State state = new State();

    // Callback когда что-то изменилось → OverlayService пушит в Frida
    public interface OnStateChanged { void onChange(State s); }
    private OnStateChanged stateListener;
    public void setOnStateChanged(OnStateChanged l) { stateListener = l; }

    private void notifyChange() {
        if (stateListener != null) stateListener.onChange(state);
    }

    // ── Layout ────────────────────────────────────────────────────────
    private float menuX = 40, menuY = 120;  // позиция меню на экране (dp → px в init)
    private float menuW, menuH;

    private static final int TAB_AIM     = 0;
    private static final int TAB_VISUALS = 1;
    private static final int TAB_MISC    = 2;
    private int activeTab = TAB_AIM;

    private static final String[] BONES = {"Head", "Neck", "Chest", "Pelvis"};

    // ── Paints ────────────────────────────────────────────────────────
    private final Paint bgPaint      = new Paint();
    private final Paint titleBgPaint = new Paint();
    private final Paint borderPaint  = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint    = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dimPaint     = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accentPaint  = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sliderBgP    = new Paint();
    private final Paint sliderFillP  = new Paint();
    private final Paint sliderThumbP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint checkBgP     = new Paint();
    private final Paint checkBorderP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint checkMarkP   = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint divPaint     = new Paint();
    private final Paint tabActiveBg  = new Paint();
    private final Paint exitBgP      = new Paint();
    private final Paint exitTextP    = new Paint(Paint.ANTI_ALIAS_FLAG);

    // ── Размеры (dp) ──────────────────────────────────────────────────
    private float d;  // density

    private float W;         // ширина меню px
    private float TITLE_H;
    private float TAB_H;
    private float ROW_H;
    private float PAD;
    private float CB_SIZE;
    private float SL_H;      // slider height
    private float BORDER_R;  // border radius

    // ── Drag ──────────────────────────────────────────────────────────
    private boolean draggingMenu = false;
    private float   dragOffX, dragOffY;

    // Slider drag
    private int   draggingSlider = -1;  // 0=fov,1=smooth,2=lead,3=dist
    private float sliderStartX;
    private RectF[] sliderRects;  // hit areas для слайдеров текущей вкладки

    // ── Item hit rects ────────────────────────────────────────────────
    // Перестраиваются при каждом draw — храним для onTouch
    private final java.util.List<HitItem> hits = new java.util.ArrayList<>();

    private static class HitItem {
        enum Type { TAB, CHECKBOX, SLIDER, BONE_CYCLE, EXIT, DRAG_HEADER }
        Type type; RectF rect; int idx;
        HitItem(Type t, RectF r, int i) { type=t; rect=r; idx=i; }
    }

    // ── Init ──────────────────────────────────────────────────────────
    public MenuView(Context ctx) {
        super(ctx);
        d = ctx.getResources().getDisplayMetrics().density;

        W        = dp(260);
        TITLE_H  = dp(28);
        TAB_H    = dp(26);
        ROW_H    = dp(26);
        PAD      = dp(10);
        CB_SIZE  = dp(14);
        SL_H     = dp(6);
        BORDER_R = dp(3);

        bgPaint.setColor(0xED0a0f1a);
        titleBgPaint.setColor(0xFF0f1f3a);
        borderPaint.setColor(0xFF1e3a5f);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(1f);

        textPaint.setColor(0xFFc8d8f0);
        textPaint.setTextSize(dp(11));
        dimPaint.setColor(0xFF668899);
        dimPaint.setTextSize(dp(11));
        accentPaint.setColor(0xFF4a9eff);
        accentPaint.setTextSize(dp(11));
        accentPaint.setTypeface(Typeface.MONOSPACE);

        sliderBgP.setColor(0xFF0f1a2a);
        sliderFillP.setColor(0xFF1e6abf);
        sliderThumbP.setColor(0xFF4a9eff);

        checkBgP.setColor(0xFF0a0f1a);
        checkBorderP.setColor(0xFF4a9eff);
        checkBorderP.setStyle(Paint.Style.STROKE);
        checkBorderP.setStrokeWidth(1.5f);
        checkMarkP.setColor(0xFF4adfff);
        checkMarkP.setTextSize(dp(10));
        checkMarkP.setTextAlign(Paint.Align.CENTER);
        checkMarkP.setTypeface(Typeface.MONOSPACE);

        divPaint.setColor(0xFF1a2a3a);

        tabActiveBg.setColor(0xFF1a2f4a);

        exitBgP.setColor(0xFF3a0a0a);
        exitTextP.setColor(0xFFff5a5a);
        exitTextP.setTextSize(dp(11));
        exitTextP.setTextAlign(Paint.Align.CENTER);
        exitTextP.setTypeface(Typeface.MONOSPACE);

        // Шрифт моноспейс для всего
        Typeface mono = Typeface.MONOSPACE;
        textPaint.setTypeface(mono);
        dimPaint.setTypeface(mono);

        setLayerType(LAYER_TYPE_SOFTWARE, null);
    }

    private float dp(float v) { return v * d; }

    // ── Draw ──────────────────────────────────────────────────────────
    @Override
    protected void onDraw(Canvas c) {
        hits.clear();

        float x = menuX, y = menuY;

        // Рассчитываем высоту контента
        float contentH = calculateContentHeight();
        menuH = TITLE_H + TAB_H + contentH;
        menuW = W;

        RectF menuRect = new RectF(x, y, x + menuW, y + menuH);

        // Фон
        c.drawRoundRect(menuRect, BORDER_R, BORDER_R, bgPaint);
        c.drawRoundRect(menuRect, BORDER_R, BORDER_R, borderPaint);

        // Titlebar
        RectF titleRect = new RectF(x, y, x + menuW, y + TITLE_H);
        c.drawRoundRect(new RectF(x, y, x + menuW, y + TITLE_H + BORDER_R),
                        BORDER_R, BORDER_R, titleBgPaint);
        c.drawLine(x, y + TITLE_H, x + menuW, y + TITLE_H, borderPaint);
        // ▼ root.exe
        c.drawText("▼", x + PAD, y + TITLE_H/2f + dp(4), accentPaint);
        Paint titleP = new Paint(textPaint);
        titleP.setColor(0xFFFFFFFF);
        titleP.setFakeBoldText(true);
        c.drawText("root.exe", x + PAD + dp(14), y + TITLE_H/2f + dp(4), titleP);
        hits.add(new HitItem(HitItem.Type.DRAG_HEADER, titleRect, 0));

        // Tabs
        float tx = x, ty = y + TITLE_H;
        String[] tabNames = {"Aim", "Visuals", "Misc"};
        float tabW = menuW / 3f;
        for (int i = 0; i < 3; i++) {
            RectF tr = new RectF(tx + i*tabW, ty, tx + (i+1)*tabW, ty + TAB_H);
            if (i == activeTab) c.drawRect(tr, tabActiveBg);
            Paint tp = i == activeTab ? titleP : dimPaint;
            tp = new Paint(i == activeTab ? textPaint : dimPaint);
            if (i == activeTab) tp.setColor(0xFFFFFFFF);
            tp.setTextAlign(Paint.Align.CENTER);
            c.drawText(tabNames[i], tr.centerX(), ty + TAB_H/2f + dp(4), tp);
            if (i < 2) c.drawLine(tx+(i+1)*tabW, ty, tx+(i+1)*tabW, ty+TAB_H, borderPaint);
            hits.add(new HitItem(HitItem.Type.TAB, tr, i));
        }
        c.drawLine(x, ty + TAB_H, x + menuW, ty + TAB_H, borderPaint);

        // Content
        float cy = ty + TAB_H + PAD;
        switch (activeTab) {
            case TAB_AIM:     cy = drawAimTab(c, x, cy);     break;
            case TAB_VISUALS: cy = drawVisualsTab(c, x, cy); break;
            case TAB_MISC:    cy = drawMiscTab(c, x, cy);    break;
        }
    }

    // ── Tab: Aim ──────────────────────────────────────────────────────
    private float drawAimTab(Canvas c, float x, float cy) {
        cy = drawCheckRow(c, x, cy, "Memory Aimbot", state.memAimbot, 0);
        cy = drawCheckRow(c, x, cy, "Show Aim FOV",  state.showFOV,   1);
        cy = drawCheckRow(c, x, cy, "ADS only",      state.adsOnly,   2);
        cy = drawCheckRow(c, x, cy, "Moving Lead",   state.movingLead,3);
        cy = drawDivider(c, x, cy);
        cy = drawSlider(c, x, cy, "Aim FOV",       state.aimFov,    0, 360, 0);
        cy = drawSlider(c, x, cy, "Aim Smooth ms", state.aimSmooth, 0, 200, 1);
        cy = drawSlider(c, x, cy, "Lead delay ms", state.leadDelay, 0, 500, 2);
        cy = drawDivider(c, x, cy);
        cy = drawBoneCycle(c, x, cy);
        return cy;
    }

    // ── Tab: Visuals ──────────────────────────────────────────────────
    private float drawVisualsTab(Canvas c, float x, float cy) {
        cy = drawCheckRow(c, x, cy, "ESP Players",  state.espPlayers,   10);
        cy = drawCheckRow(c, x, cy, "Boxes",        state.espBoxes,     11);
        cy = drawCheckRow(c, x, cy, "Health bar",   state.espHealth,    12);
        cy = drawCheckRow(c, x, cy, "Names",        state.espNames,     13);
        cy = drawCheckRow(c, x, cy, "Skeletons",    state.espSkeletons, 14);
        cy = drawCheckRow(c, x, cy, "Loot ESP",     state.espLoot,      15);
        cy = drawCheckRow(c, x, cy, "Airdrops",     state.espAirdrops,  16);
        cy = drawDivider(c, x, cy);
        cy = drawSlider(c, x, cy, "Max distance", state.espDistance, 50, 600, 3);
        return cy;
    }

    // ── Tab: Misc ─────────────────────────────────────────────────────
    private float drawMiscTab(Canvas c, float x, float cy) {
        cy = drawCheckRow(c, x, cy, "Fast loot",     state.fastLoot,     20);
        cy = drawCheckRow(c, x, cy, "Night mode",    state.nightMode,    21);
        cy = drawCheckRow(c, x, cy, "Freecam",       state.freecam,      22);
        cy = drawCheckRow(c, x, cy, "No recoil",     state.noRecoil,     23);
        cy = drawCheckRow(c, x, cy, "Magic bullets", state.magicBullets, 24);
        cy = drawCheckRow(c, x, cy, "Bypass HH AC",  state.bypassHH,     25);
        cy = drawCheckRow(c, x, cy, "Skip ads",      state.skipAds,      26);
        cy = drawCheckRow(c, x, cy, "Silent aim",    state.silentAim,    27);
        cy = drawDivider(c, x, cy);

        // Кнопка Выйти
        float btnH = dp(26);
        RectF exitRect = new RectF(x + PAD, cy, x + menuW - PAD, cy + btnH);
        c.drawRoundRect(exitRect, BORDER_R, BORDER_R, exitBgP);
        Paint exitBorder = new Paint(borderPaint);
        exitBorder.setColor(0xFF7a1a1a);
        c.drawRoundRect(exitRect, BORDER_R, BORDER_R, exitBorder);
        c.drawText("Выйти", exitRect.centerX(), cy + btnH/2f + dp(4), exitTextP);
        hits.add(new HitItem(HitItem.Type.EXIT, exitRect, 0));
        cy += btnH + PAD;

        return cy;
    }

    // ── Draw helpers ──────────────────────────────────────────────────
    private float drawCheckRow(Canvas c, float x, float cy, String label, boolean checked, int idx) {
        float cx = x + PAD;

        // Checkbox
        RectF cbRect = new RectF(cx, cy + (ROW_H - CB_SIZE)/2f,
                                  cx + CB_SIZE, cy + (ROW_H + CB_SIZE)/2f);
        c.drawRoundRect(cbRect, dp(2), dp(2), checkBgP);
        c.drawRoundRect(cbRect, dp(2), dp(2), checkBorderP);
        if (checked) {
            c.drawText("✓", cbRect.centerX(), cbRect.centerY() + dp(4), checkMarkP);
        }
        hits.add(new HitItem(HitItem.Type.CHECKBOX,
            new RectF(x + PAD, cy, x + menuW - PAD, cy + ROW_H), idx));

        // Label
        Paint lp = checked ? textPaint : dimPaint;
        c.drawText(label, cx + CB_SIZE + dp(8), cy + ROW_H/2f + dp(4), lp);

        return cy + ROW_H;
    }

    private float drawSlider(Canvas c, float x, float cy,
                             String label, int val, int min, int max, int sliderIdx) {
        float sliderLeft  = x + PAD;
        float sliderRight = x + menuW - PAD - dp(70);
        float valBoxW     = dp(28);
        float sliderY     = cy + ROW_H/2f;

        // Track
        RectF track = new RectF(sliderLeft, sliderY - SL_H/2f,
                                sliderRight, sliderY + SL_H/2f);
        c.drawRoundRect(track, SL_H/2f, SL_H/2f, sliderBgP);

        // Fill
        float pct = (float)(val - min) / (max - min);
        RectF fill = new RectF(sliderLeft, sliderY - SL_H/2f,
                               sliderLeft + (sliderRight - sliderLeft) * pct,
                               sliderY + SL_H/2f);
        if (fill.right > fill.left) c.drawRoundRect(fill, SL_H/2f, SL_H/2f, sliderFillP);

        // Thumb
        float tx = sliderLeft + (sliderRight - sliderLeft) * pct;
        RectF thumb = new RectF(tx - dp(4), sliderY - dp(7), tx + dp(4), sliderY + dp(7));
        c.drawRoundRect(thumb, dp(2), dp(2), sliderThumbP);

        // Value box
        float vx = sliderRight + dp(4);
        RectF valBox = new RectF(vx, cy + (ROW_H - dp(16))/2f, vx + valBoxW, cy + (ROW_H + dp(16))/2f);
        Paint vbg = new Paint(); vbg.setColor(0xFF0f1a2a);
        c.drawRoundRect(valBox, dp(2), dp(2), vbg);
        Paint vborder = new Paint(borderPaint);
        c.drawRoundRect(valBox, dp(2), dp(2), vborder);
        Paint vp = new Paint(textPaint);
        vp.setTextAlign(Paint.Align.CENTER);
        vp.setColor(0xFFFFFFFF);
        c.drawText(String.valueOf(val), valBox.centerX(), valBox.centerY() + dp(4), vp);

        // Label
        float lx = vx + valBoxW + dp(4);
        Paint labelP = new Paint(dimPaint);
        labelP.setTextSize(dp(10));
        c.drawText(label, lx, sliderY + dp(4), labelP);

        // Hit rect
        hits.add(new HitItem(HitItem.Type.SLIDER,
            new RectF(sliderLeft, cy, sliderRight, cy + ROW_H), sliderIdx));

        return cy + ROW_H;
    }

    private float drawBoneCycle(Canvas c, float x, float cy) {
        Paint labelP = new Paint(dimPaint); labelP.setTextSize(dp(10));
        c.drawText("Aim Bone", x + PAD, cy + ROW_H/2f + dp(4), labelP);

        float bx = x + menuW/2f;
        RectF bRect = new RectF(bx, cy + dp(4), x + menuW - PAD, cy + ROW_H - dp(4));
        Paint bbg = new Paint(); bbg.setColor(0xFF0f1a2a);
        c.drawRoundRect(bRect, dp(2), dp(2), bbg);
        c.drawRoundRect(bRect, dp(2), dp(2), borderPaint);

        Paint bp = new Paint(textPaint); bp.setTextAlign(Paint.Align.LEFT);
        c.drawText(BONES[state.aimBone], bx + dp(6), cy + ROW_H/2f + dp(4), bp);
        Paint arrP = new Paint(accentPaint); arrP.setTextAlign(Paint.Align.RIGHT);
        c.drawText("▼", bRect.right - dp(4), cy + ROW_H/2f + dp(4), arrP);

        hits.add(new HitItem(HitItem.Type.BONE_CYCLE, bRect, 0));
        return cy + ROW_H;
    }

    private float drawDivider(Canvas c, float x, float cy) {
        c.drawLine(x + PAD, cy + dp(4), x + menuW - PAD, cy + dp(4), divPaint);
        return cy + dp(10);
    }

    private float calculateContentHeight() {
        switch (activeTab) {
            case TAB_AIM:
                return 4*ROW_H + dp(10) + 3*ROW_H + dp(10) + ROW_H + PAD*2;
            case TAB_VISUALS:
                return 7*ROW_H + dp(10) + ROW_H + PAD*2;
            case TAB_MISC:
                return 8*ROW_H + dp(10) + dp(26) + PAD*3;
            default: return dp(200);
        }
    }

    // ── Touch ─────────────────────────────────────────────────────────
    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        float ex = ev.getX(), ey = ev.getY();

        switch (ev.getAction()) {
            case MotionEvent.ACTION_DOWN:
                // Проверяем drag заголовка
                for (HitItem h : hits) {
                    if (h.type == HitItem.Type.DRAG_HEADER && h.rect.contains(ex, ey)) {
                        draggingMenu = true;
                        dragOffX = ex - menuX;
                        dragOffY = ey - menuY;
                        return true;
                    }
                }
                // Слайдер
                for (HitItem h : hits) {
                    if (h.type == HitItem.Type.SLIDER && h.rect.contains(ex, ey)) {
                        draggingSlider = h.idx;
                        updateSlider(h, ex);
                        return true;
                    }
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (draggingMenu) {
                    menuX = ex - dragOffX;
                    menuY = ey - dragOffY;
                    // Ограничиваем экраном
                    menuX = Math.max(0, Math.min(getWidth() - menuW, menuX));
                    menuY = Math.max(0, Math.min(getHeight() - menuH, menuY));
                    invalidate();
                    return true;
                }
                if (draggingSlider >= 0) {
                    for (HitItem h : hits) {
                        if (h.type == HitItem.Type.SLIDER && h.idx == draggingSlider) {
                            updateSlider(h, ex);
                            break;
                        }
                    }
                    return true;
                }
                return true;

            case MotionEvent.ACTION_UP:
                draggingMenu   = false;
                draggingSlider = -1;

                // Клики
                for (HitItem h : hits) {
                    if (!h.rect.contains(ex, ey)) continue;
                    switch (h.type) {
                        case TAB:
                            activeTab = h.idx;
                            invalidate();
                            break;
                        case CHECKBOX:
                            toggleCheckbox(h.idx);
                            invalidate();
                            notifyChange();
                            break;
                        case BONE_CYCLE:
                            state.aimBone = (state.aimBone + 1) % BONES.length;
                            invalidate();
                            notifyChange();
                            break;
                        case EXIT:
                            if (exitListener != null) exitListener.onExit();
                            break;
                    }
                    break;
                }
                return true;
        }
        return true;
    }

    private void updateSlider(HitItem h, float ex) {
        float pct = Math.max(0f, Math.min(1f, (ex - h.rect.left) / h.rect.width()));
        switch (h.idx) {
            case 0: state.aimFov      = Math.round(pct * 360);        break;
            case 1: state.aimSmooth   = Math.round(pct * 200);        break;
            case 2: state.leadDelay   = Math.round(pct * 500);        break;
            case 3: state.espDistance = Math.round(50 + pct * 550);   break;
        }
        invalidate();
        notifyChange();
    }

    private void toggleCheckbox(int idx) {
        switch (idx) {
            case 0:  state.memAimbot    = !state.memAimbot;    break;
            case 1:  state.showFOV      = !state.showFOV;      break;
            case 2:  state.adsOnly      = !state.adsOnly;      break;
            case 3:  state.movingLead   = !state.movingLead;   break;
            case 10: state.espPlayers   = !state.espPlayers;   break;
            case 11: state.espBoxes     = !state.espBoxes;     break;
            case 12: state.espHealth    = !state.espHealth;    break;
            case 13: state.espNames     = !state.espNames;     break;
            case 14: state.espSkeletons = !state.espSkeletons; break;
            case 15: state.espLoot      = !state.espLoot;      break;
            case 16: state.espAirdrops  = !state.espAirdrops;  break;
            case 20: state.fastLoot     = !state.fastLoot;     break;
            case 21: state.nightMode    = !state.nightMode;    break;
            case 22: state.freecam      = !state.freecam;      break;
            case 23: state.noRecoil     = !state.noRecoil;     break;
            case 24: state.magicBullets = !state.magicBullets; break;
            case 25: state.bypassHH     = !state.bypassHH;     break;
            case 26: state.skipAds      = !state.skipAds;      break;
            case 27: state.silentAim    = !state.silentAim;    break;
        }
    }
}
