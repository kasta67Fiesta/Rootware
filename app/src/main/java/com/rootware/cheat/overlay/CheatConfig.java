package com.rootware.cheat.overlay;

import org.json.*;

public class CheatConfig {

    public final AimbotConfig  aimbot  = new AimbotConfig();
    public final EspConfig     esp     = new EspConfig();
    public final FreecamConfig freecam = new FreecamConfig();
    public final MiscConfig    misc    = new MiscConfig();
    public final AntiacConfig  antiac  = new AntiacConfig();

    public static class AimbotConfig {
        public boolean enabled   = false;
        public float   fov       = 120f;
        public float   smooth    = 0.4f;
        public int     bone      = 0;
        public boolean silent    = false;
        public boolean adsOnly   = true;
        public boolean movingLead= true;
    }

    public static class EspConfig {
        public boolean players   = true;
        public boolean boxes     = true;
        public boolean health    = true;
        public boolean names     = true;
        public boolean skeletons = false;
        public boolean loot      = true;
        public boolean airdrops  = false;
        public float   distance  = 300f;
    }

    public static class FreecamConfig {
        public boolean enabled = false;
        public float   speed   = 5f;
    }

    public static class MiscConfig {
        public boolean fastLoot     = true;
        public boolean nightMode    = false;
        public boolean freecam      = false;
        public boolean noRecoil     = false;
        public boolean magicBullets = false;
        public boolean skipAds      = true;
        public boolean silentAim    = false;
    }

    public static class AntiacConfig {
        public boolean bypassHH = true;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject root = new JSONObject();

        JSONObject aim = new JSONObject();
        aim.put("enabled",    aimbot.enabled);
        aim.put("fov",        aimbot.fov);
        aim.put("smooth",     aimbot.smooth);
        aim.put("bone",       aimbot.bone);
        aim.put("silent",     aimbot.silent);
        aim.put("adsOnly",    aimbot.adsOnly);
        aim.put("movingLead", aimbot.movingLead);
        root.put("aimbot", aim);

        JSONObject e = new JSONObject();
        e.put("players",   esp.players);
        e.put("boxes",     esp.boxes);
        e.put("health",    esp.health);
        e.put("names",     esp.names);
        e.put("skeletons", esp.skeletons);
        e.put("loot",      esp.loot);
        e.put("airdrops",  esp.airdrops);
        e.put("distance",  esp.distance);
        root.put("esp", e);

        JSONObject fc = new JSONObject();
        fc.put("enabled", freecam.enabled);
        fc.put("speed",   freecam.speed);
        root.put("freecam", fc);

        JSONObject m = new JSONObject();
        m.put("fastLoot",     misc.fastLoot);
        m.put("nightMode",    misc.nightMode);
        m.put("freecam",      misc.freecam);
        m.put("noRecoil",     misc.noRecoil);
        m.put("magicBullets", misc.magicBullets);
        m.put("skipAds",      misc.skipAds);
        m.put("silentAim",    misc.silentAim);
        root.put("misc", m);

        JSONObject ac = new JSONObject();
        ac.put("bypassHH", antiac.bypassHH);
        root.put("antiac", ac);

        return root;
    }
}
