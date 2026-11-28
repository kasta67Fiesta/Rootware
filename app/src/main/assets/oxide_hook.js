'use strict';

// ═══════════════════════════════════════════════════════════════════════
// RootWare — Oxide Survival Island (HyperHug/BR24)
// oxide_hook.js — v2, новый дамп
//
// Верифицированные RVA из нового dump.cs:
//   PlayerManager.GiX()          Vector3  @ 0x7A85500  getPosition
//   PlayerManager.Gip()          string   @ 0x7A8B620  getName
//   PlayerManager.Giv()          bool     @ 0x7A85C38  isAlive?
//   PlayerManager.GvO()          bool     @ 0x7A86FF0  isLocalPlayer (CompilerGenerated)
//   PlayerManager.GFM(f,DmgType,PM) void  @ 0x7A8F070  takeDamage
//   MouseLook.Update()           void     @ 0x79696C8
//   MouseLook.VYW(Vector2)       void     @ 0x7966D80  setAngles
//   FPCameraController.LateUpdate() void  @ 0x7960CEC
//   RaycastManager.VHt()         Ray      @ 0x7A0AFBC  getRay
//   TimeOfDay.Update()           void     @ 0x797F7E8
//   TimeOfDay.VrN(float)         void     @ 0x797FC08  setHour
//   LootOpenerBase.OnEnable()    void     @ 0x7D72764
//   LootOpenerBase.AVM()         void     @ 0x7D72350  collectAll
//
// Античит HH (HyperHug):
//   - SyncVar hhId @ 0x418 в PlayerManager — ID от HH сервиса
//   - /anticheat/stats HTTP endpoint — репортит нарушения
//   - violationLevel @ 0x21C, speedhackPauseTime @ 0x220
//   - lastTickPosition @ 0x228, lastSavedPosition @ 0x234
//   - flyhackDistanceVertical @ 0x254, flyhackInAirSeconds @ 0x258
//   - suspectedControl @ 0x269
//   Обход: патчим violation поля + блокируем /anticheat/stats HTTP
// ═══════════════════════════════════════════════════════════════════════

var CFG = {
    aimbot:  { enabled: false, fov: 60.0, smooth: 0.12, bone: 1, silent: false },
    esp:     { players: true, boxes: true, loot: true, bags: true, airdrops: true,
               distance: 300.0, health: true, names: true },
    freecam: { enabled: false, speed: 5.0 },
    misc:    { fastLoot: true, nightMode: false, skipAds: true, magicBullets: false,
               noRecoil: false },
    antiac:  { bypassHH: true }
};

// ── Оффсеты (новый дамп) ─────────────────────────────────────────────
var OFF = {
    // PlayerManager
    pm_mouseLook:        0xB0,
    pm_raycastManager:   0xC8,
    pm_inventory:        0xD8,
    pm_vitals:           0x108,
    pm_characterModel:   0x190,
    pm_animator:         0x1F0,
    pm_isLocalPlayer:    0x1E8,  // <SgN>k__BackingField bool
    pm_isDead:           0x1E9,  // <Sgt>k__BackingField bool
    pm_playerName:       0x280,  // protected string SgR

    // HH anticheat fields в PlayerManager
    pm_violationLevel:        0x21C,  // float
    pm_speedhackPauseTime:    0x220,  // float
    pm_speedhackDistance:     0x224,  // float
    pm_lastTickPosition:      0x228,  // Vector3
    pm_lastSavedPosition:     0x234,  // Vector3
    pm_flyhackPauseTime:      0x250,  // float
    pm_flyhackDistVertical:   0x254,  // float
    pm_flyhackInAirSeconds:   0x258,  // float
    pm_flyhackDistHoriz:      0x25C,  // float
    pm_suspectedControl:      0x269,  // bool
    pm_hhId:                  0x418,  // string — HH AC id

    // GenericVitals
    vitals_maxHealth:    0x88,
    vitals_currentHP:    0xB8,  // SFm float

    // MouseLook (новый дамп)
    ml_lookRoot:         0x28,  // Transform m_LookRoot
    ml_sensitivity:      0x34,  // float m_Sensitivity
    ml_lookAngles:       0x4C,  // Vector2 SqM (yaw/pitch)

    // RaycastManager
    rm_camera:           0x30,  // Camera m_WorldCamera

    // TimeOfDay
    tod_stopTime:        0x38,  // bool m_StopTime
    tod_currentHour:     0x3C,  // int m_CurrentHour

    // Unity Component
    component_transform: 0x10,
};

// ── RVA таблица (новый дамп) ─────────────────────────────────────────
var RVA = {
    pm_getPosition:  0x7A85500,  // public Vector3 GiX()
    pm_getName:      0x7A8B620,  // public string Gip()
    pm_isLocal:      0x7A86FF0,  // public bool GvO()
    pm_takeDamage:   0x7A8F070,  // public void GFM(float, DamageType, PM)

    ml_update:       0x79696C8,  // private void Update()
    ml_setAngles:    0x7966D80,  // public void VYW(Vector2)

    cam_lateUpdate:  0x7960CEC,  // private void LateUpdate()

    rm_getRay:       0x7A0AFBC,  // private Ray VHt()

    tod_update:      0x797F7E8,  // private void Update()
    tod_setHour:     0x797FC08,  // public void VrN(float)

    loot_onEnable:   0x7D72764,  // protected virtual void OnEnable()
    loot_collectAll: 0x7D72350,  // private void AVM()
};

// ── Утилиты ──────────────────────────────────────────────────────────
var _base = null;
function getBase() {
    if (_base) return _base;
    var m = Process.findModuleByName('libil2cpp.so');
    if (m) _base = m.base;
    return _base;
}

function rva(addr) {
    var b = getBase();
    return b ? b.add(addr) : null;
}

function readIl2String(ptr) {
    if (!ptr || ptr.isNull()) return '';
    try {
        var len = ptr.add(0x10).readInt();
        if (len <= 0 || len > 512) return '';
        return ptr.add(0x14).readUtf16String(len);
    } catch(e) { return ''; }
}

function readVec3(ptr) {
    try {
        return { x: ptr.readFloat(), y: ptr.add(4).readFloat(), z: ptr.add(8).readFloat() };
    } catch(e) { return {x:0,y:0,z:0}; }
}

function vec3Dist(a, b) {
    var dx=a.x-b.x, dy=a.y-b.y, dz=a.z-b.z;
    return Math.sqrt(dx*dx+dy*dy+dz*dz);
}

// [F3] float → uint32 IEEE 754 для ARM64 FP регистра
function floatBits(f) {
    var buf = Memory.alloc(4);
    buf.writeFloat(f);
    return buf.readU32();
}

// ── Чтение игровых данных ─────────────────────────────────────────────
function getPlayerName(pm) {
    try { return readIl2String(pm.add(OFF.pm_playerName).readPointer()); }
    catch(e) { return '?'; }
}

function isLocalPlayer(pm) {
    try { return pm.add(OFF.pm_isLocalPlayer).readU8() !== 0; }
    catch(e) { return false; }
}

function isDead(pm) {
    try { return pm.add(OFF.pm_isDead).readU8() !== 0; }
    catch(e) { return true; }
}

var _getPosFn = null;
function getPlayerPos(pm) {
    if (!_getPosFn) {
        var p = rva(RVA.pm_getPosition);
        if (!p) return {x:0,y:0,z:0};
        // Vector3 return на ARM64: ret-buffer как первый аргумент
        _getPosFn = new NativeFunction(p, 'void', ['pointer','pointer']);
    }
    try {
        var buf = Memory.alloc(12);
        _getPosFn(buf, pm);
        return readVec3(buf);
    } catch(e) { return {x:0,y:0,z:0}; }
}

function getHealth(pm) {
    try {
        var v = pm.add(OFF.pm_vitals).readPointer();
        return (v && !v.isNull()) ? v.add(OFF.vitals_currentHP).readFloat() : 0;
    } catch(e) { return 0; }
}

function getMaxHealth(pm) {
    try {
        var v = pm.add(OFF.pm_vitals).readPointer();
        return (v && !v.isNull()) ? v.add(OFF.vitals_maxHealth).readFloat() : 100;
    } catch(e) { return 100; }
}

// ── [HH-bypass] Обнуляем violation-поля локального игрока ────────────
// HH сервер синхронизирует violationLevel через сеть, но клиент
// использует локальные поля для триггера speedhack/flyhack паузы.
// Также сбрасываем suspectedControl.
function clearViolations(pm) {
    try {
        pm.add(OFF.pm_violationLevel).writeFloat(0.0);
        pm.add(OFF.pm_speedhackPauseTime).writeFloat(0.0);
        pm.add(OFF.pm_speedhackDistance).writeFloat(0.0);
        pm.add(OFF.pm_flyhackPauseTime).writeFloat(0.0);
        pm.add(OFF.pm_flyhackDistVertical).writeFloat(0.0);
        pm.add(OFF.pm_flyhackInAirSeconds).writeFloat(0.0);
        pm.add(OFF.pm_flyhackDistHoriz).writeFloat(0.0);
        pm.add(OFF.pm_suspectedControl).writeU8(0);
        // Синхронизируем lastTickPosition = lastSavedPosition = текущая позиция
        // чтобы дельта = 0 при серверной проверке скоростей
        var pos = getPlayerPos(pm);
        pm.add(OFF.pm_lastTickPosition).writeFloat(pos.x);
        pm.add(OFF.pm_lastTickPosition + 4).writeFloat(pos.y);
        pm.add(OFF.pm_lastTickPosition + 8).writeFloat(pos.z);
        pm.add(OFF.pm_lastSavedPosition).writeFloat(pos.x);
        pm.add(OFF.pm_lastSavedPosition + 4).writeFloat(pos.y);
        pm.add(OFF.pm_lastSavedPosition + 8).writeFloat(pos.z);
    } catch(e) {}
}

// ── WorldToScreen ─────────────────────────────────────────────────────
var _w2sFn = null;
var _screenW = 0, _screenH = 0;

function findW2S() {
    if (_w2sFn) return _w2sFn;
    var mod = Process.findModuleByName('libil2cpp.so');
    if (!mod) return null;
    var exps = mod.enumerateExports();
    for (var i = 0; i < exps.length; i++) {
        var e = exps[i];
        if (e.name && e.name.indexOf('WorldToScreenPoint') >= 0 &&
            e.name.indexOf('Camera') >= 0) {
            _w2sFn = new NativeFunction(e.address, 'void', ['pointer','pointer','int','pointer']);
            break;
        }
    }
    if (!_screenW) {
        for (var i = 0; i < exps.length; i++) {
            var e = exps[i];
            if (!_screenW && e.name && e.name.indexOf('Screen') >= 0 && e.name.indexOf('get_width') >= 0)
                try { _screenW = new NativeFunction(e.address, 'int', [])(); } catch(x) {}
            if (!_screenH && e.name && e.name.indexOf('Screen') >= 0 && e.name.indexOf('get_height') >= 0)
                try { _screenH = new NativeFunction(e.address, 'int', [])(); } catch(x) {}
        }
    }
    return _w2sFn;
}

function worldToScreen(cam, pos) {
    var fn = findW2S();
    if (!fn || !cam || cam.isNull()) return null;
    try {
        var ib = Memory.alloc(12), ob = Memory.alloc(12);
        ib.writeFloat(pos.x); ib.add(4).writeFloat(pos.y); ib.add(8).writeFloat(pos.z);
        fn(cam, ib, 0, ob);
        var sz = ob.add(8).readFloat();
        if (sz < 0) return null;
        var w = _screenW || 1080, h = _screenH || 1920;
        return { x: ob.readFloat() / w, y: 1.0 - ob.add(4).readFloat() / h };
    } catch(e) { return null; }
}

// ── Список игроков ────────────────────────────────────────────────────
var _playerList = null;

function findPlayerList() {
    if (_playerList) return _playerList;
    try {
        var domain   = new NativeFunction(Module.findExportByName('libil2cpp.so','il2cpp_domain_get'),'pointer',[])();
        var sizePtr  = Memory.alloc(8);
        var asmsFn   = new NativeFunction(Module.findExportByName('libil2cpp.so','il2cpp_domain_get_assemblies'),'pointer',['pointer','pointer']);
        var imgFn    = new NativeFunction(Module.findExportByName('libil2cpp.so','il2cpp_assembly_get_image'),'pointer',['pointer']);
        var imgName  = new NativeFunction(Module.findExportByName('libil2cpp.so','il2cpp_image_get_name'),'pointer',['pointer']);
        var classFn  = new NativeFunction(Module.findExportByName('libil2cpp.so','il2cpp_class_from_name'),'pointer',['pointer','pointer','pointer']);
        var staticFn = new NativeFunction(Module.findExportByName('libil2cpp.so','il2cpp_class_get_static_field_data'),'pointer',['pointer']);

        var asms  = asmsFn(domain, sizePtr);
        var count = sizePtr.readUInt();
        var gameImg = null;

        for (var i = 0; i < count; i++) {
            var asm = asms.add(i * Process.pointerSize).readPointer();
            var img = imgFn(asm);
            if (!img || img.isNull()) continue;
            try {
                var np = imgName(img);
                if (!np || np.isNull()) continue;
                var n = np.readUtf8String();
                if (n && n.indexOf('Assembly-CSharp') >= 0 && n.indexOf('firstpass') < 0) {
                    gameImg = img; break;
                }
            } catch(e) {}
        }
        if (!gameImg) return null;

        var ns  = Memory.allocUtf8String('');
        var cls = Memory.allocUtf8String('PlayerManager');
        var pmClass = classFn(gameImg, ns, cls);
        if (!pmClass || pmClass.isNull()) return null;

        var sd = staticFn(pmClass);
        if (!sd || sd.isNull()) return null;
        // static List<PlayerManager> clientPlayerList @ static offset 0x10
        _playerList = sd.add(0x10).readPointer();
        return _playerList;
    } catch(e) { return null; }
}

function getPlayers() {
    var list = findPlayerList();
    if (!list || list.isNull()) return [];
    try {
        var items = list.add(0x10).readPointer();
        var size  = list.add(0x18).readInt();
        if (!items || items.isNull() || size <= 0 || size > 200) return [];
        var out = [];
        for (var i = 0; i < size; i++) {
            var pm = items.add(0x20 + i * Process.pointerSize).readPointer();
            if (pm && !pm.isNull()) out.push(pm);
        }
        return out;
    } catch(e) { return []; }
}

// ── Game state ────────────────────────────────────────────────────────
var GS = { players: [], localPM: null, localPos: {x:0,y:0,z:0} };

function getCam() {
    var pm = GS.localPM;
    if (!pm || pm.isNull()) return null;
    try {
        var rm = pm.add(OFF.pm_raycastManager).readPointer();
        return (rm && !rm.isNull()) ? rm.add(OFF.rm_camera).readPointer() : null;
    } catch(e) { return null; }
}

function scanEntities() {
    var pms = getPlayers();
    var players = [], localPM = null;
    var cam = getCam();

    for (var i = 0; i < pms.length; i++) {
        var pm = pms[i];
        try {
            var local = isLocalPlayer(pm);
            var dead  = isDead(pm);
            var pos   = getPlayerPos(pm);
            var head  = { x: pos.x, y: pos.y + 1.75, z: pos.z };
            var sc    = cam ? worldToScreen(cam, pos) : null;
            var sch   = cam ? worldToScreen(cam, head) : null;

            if (local) {
                localPM = pm;
                // HH bypass: сбрасываем violation поля каждый скан
                if (CFG.antiac.bypassHH) clearViolations(pm);
            }

            players.push({
                obj: pm, name: getPlayerName(pm),
                pos: pos, headPos: head,
                hp: getHealth(pm), maxHp: getMaxHealth(pm),
                isLocal: local, isDead: dead,
                sx: sc  ? sc.x  : -1, sy: sc  ? sc.y  : -1,
                hx: sch ? sch.x : -1, hy: sch ? sch.y : -1,
            });
        } catch(e) {}
    }

    GS.players = players;
    if (localPM) {
        GS.localPM  = localPM;
        GS.localPos = getPlayerPos(localPM);
    }
    send({ type: 'entities', data: serializeEntities() });
}

function serializeEntities() {
    return {
        players: GS.players.map(function(p) {
            return {
                name: p.name, hp: p.hp, maxHp: p.maxHp,
                dist: vec3Dist(GS.localPos, p.pos),
                isLocal: p.isLocal, isDead: p.isDead,
                sx: p.sx, sy: p.sy, hx: p.hx, hy: p.hy,
                wx: p.pos.x, wy: p.pos.y, wz: p.pos.z,
                boneHead: { x: p.headPos.x, y: p.headPos.y, z: p.headPos.z },
            };
        }),
        loot: [], bags: [], airdrops: [],
    };
}

// ── Aimbot ────────────────────────────────────────────────────────────
var _aimbotHooked = false;

function hookAimbot() {
    if (_aimbotHooked) return;
    var ptr = rva(RVA.ml_update);
    if (!ptr) return;

    Interceptor.attach(ptr, {
        onEnter: function(args) {
            if (!CFG.aimbot.enabled) return;
            var ml  = args[0];
            var tgt = bestTarget();
            if (!tgt) return;
            var tp  = tgt.headPos;
            var lp  = GS.localPos;
            var yaw   =  Math.atan2(tp.x - lp.x, tp.z - lp.z) * 180 / Math.PI;
            var pitch = -Math.atan2(tp.y - lp.y, Math.sqrt(Math.pow(tp.x-lp.x,2)+Math.pow(tp.z-lp.z,2))) * 180 / Math.PI;
            try {
                var cy = ml.add(OFF.ml_lookAngles).readFloat();
                var cp = ml.add(OFF.ml_lookAngles + 4).readFloat();
                var s  = CFG.aimbot.smooth;
                ml.add(OFF.ml_lookAngles).writeFloat(cy + (yaw - cy) * s);
                ml.add(OFF.ml_lookAngles + 4).writeFloat(cp + (pitch - cp) * s);
            } catch(e) {}
        }
    });
    _aimbotHooked = true;
}

function bestTarget() {
    var best = null, bestScore = Infinity;
    for (var i = 0; i < GS.players.length; i++) {
        var p = GS.players[i];
        if (p.isLocal || p.isDead) continue;
        var dist = vec3Dist(GS.localPos, p.pos);
        if (dist > CFG.esp.distance) continue;
        var angle = (p.sx >= 0) ? Math.sqrt(Math.pow(p.sx-.5,2)+Math.pow(p.sy-.5,2)) : dist*.001;
        var fovN  = CFG.aimbot.fov / 180.0;
        if (p.sx >= 0 && angle > fovN) continue;
        var score = angle + dist * .0001;
        if (score < bestScore) { bestScore = score; best = p; }
    }
    return best;
}

// ── Silent Aim ────────────────────────────────────────────────────────
var _silentHooked = false, _redirectPos = null;

function hookSilentAim() {
    if (_silentHooked) return;
    var getRayPtr = rva(RVA.rm_getRay);
    if (!getRayPtr) return;

    Interceptor.attach(getRayPtr, {
        onLeave: function() {
            if (!CFG.aimbot.silent || !CFG.aimbot.enabled) return;
            var t = bestTarget();
            _redirectPos = t ? (CFG.aimbot.bone === 1 ? t.headPos : t.pos) : null;
        }
    });

    // Physics.Raycast через поиск экспорта
    var mod = Process.findModuleByName('libil2cpp.so');
    if (mod) {
        var exps = mod.enumerateExports();
        for (var i = 0; i < exps.length; i++) {
            var e = exps[i];
            if (e.name && e.name.indexOf('Physics') >= 0 &&
                e.name.indexOf('Raycast') >= 0 &&
                e.name.indexOf('All') < 0 && e.name.indexOf('Non') < 0) {
                Interceptor.attach(e.address, {
                    onEnter: function(args) {
                        if (!CFG.aimbot.silent || !_redirectPos) return;
                        var t = _redirectPos, o = GS.localPos;
                        var dx = t.x-o.x, dy = t.y-o.y, dz = t.z-o.z;
                        var len = Math.sqrt(dx*dx+dy*dy+dz*dz);
                        if (len > 0) {
                            args[0].add(12).writeFloat(dx/len);
                            args[0].add(16).writeFloat(dy/len);
                            args[0].add(20).writeFloat(dz/len);
                        }
                        _redirectPos = null;
                    }
                });
                break;
            }
        }
    }
    _silentHooked = true;
}

// ── Magic Bullets ─────────────────────────────────────────────────────
function hookMagicBullets() {
    var ptr = rva(RVA.pm_takeDamage);
    if (!ptr) return;
    Interceptor.attach(ptr, {
        onEnter: function(args) {
            if (!CFG.misc.magicBullets) return;
            var local = GS.localPM;
            if (local && args[0].equals(local)) return;
            this.context.s0 = floatBits(99999.0);
        }
    });
}

// ── Fast Loot ─────────────────────────────────────────────────────────
function hookFastLoot() {
    var onEnablePtr   = rva(RVA.loot_onEnable);
    var collectAllPtr = rva(RVA.loot_collectAll);
    if (!onEnablePtr || !collectAllPtr) return;
    var collectFn = new NativeFunction(collectAllPtr, 'void', ['pointer']);
    Interceptor.attach(onEnablePtr, {
        onEnter: function(args) {
            if (!CFG.misc.fastLoot) return;
            try { collectFn(args[0]); } catch(e) {}
        }
    });
}

// ── Night Mode ────────────────────────────────────────────────────────
function hookNightMode() {
    var ptr = rva(RVA.tod_update);
    if (!ptr) return;
    Interceptor.attach(ptr, {
        onEnter: function(args) {
            if (!CFG.misc.nightMode) return;
            var tod = args[0];
            try {
                tod.add(OFF.tod_stopTime).writeU8(1);
                tod.add(OFF.tod_currentHour).writeInt(0);
            } catch(e) {}
        }
    });
}

// ── Free Camera ───────────────────────────────────────────────────────
var _freecamPos = {x:0,y:0,z:0};
var _getTransformFn = null, _setPosFn = null;

function hookFreeCam() {
    var ptr = rva(RVA.cam_lateUpdate);
    if (!ptr) return;
    Interceptor.replace(ptr, new NativeCallback(function(self) {
        // когда freecam выключен — LateUpdate не вызываем (камера фиксируется)
        // можно улучшить до trampoline если нужно плавное включение
    }, 'void', ['pointer']));
}

function applyFreecamPos() {
    if (!CFG.freecam.enabled) return;
    var cam = getCam();
    if (!cam || cam.isNull()) return;
    if (!_getTransformFn) {
        var mod = Process.findModuleByName('libil2cpp.so');
        if (!mod) return;
        var exps = mod.enumerateExports();
        for (var i = 0; i < exps.length; i++) {
            var e = exps[i];
            if (!_getTransformFn && e.name && e.name.indexOf('Component') >= 0 && e.name.indexOf('get_transform') >= 0)
                _getTransformFn = new NativeFunction(e.address,'pointer',['pointer']);
            if (!_setPosFn && e.name && e.name.indexOf('Transform') >= 0 && e.name.indexOf('set_position') >= 0)
                _setPosFn = new NativeFunction(e.address,'void',['pointer','pointer']);
        }
    }
    if (!_getTransformFn || !_setPosFn) return;
    try {
        var tr  = _getTransformFn(cam);
        var buf = Memory.alloc(12);
        buf.writeFloat(_freecamPos.x);
        buf.add(4).writeFloat(_freecamPos.y);
        buf.add(8).writeFloat(_freecamPos.z);
        _setPosFn(tr, buf);
    } catch(e) {}
}

// ── No Recoil — хукаем MouseLook.VYW (setAngles) ─────────────────────
var _lastPitch = 0;
function hookNoRecoil() {
    var ptr = rva(RVA.ml_setAngles);
    if (!ptr) return;
    Interceptor.attach(ptr, {
        onEnter: function(args) {
            if (!CFG.misc.noRecoil) return;
            // args[1] = Vector2 (передаётся по значению на ARM64 -> в s0/s1 или x1)
            // Vector2 по значению в x1: x=low32, y=high32
            // Фиксируем pitch (y компонент) на последнем значении
            try {
                var v2ptr = args[1];  // при struct-by-value в ARM64 ABI: x1 = ptr к struct
                var pitch = v2ptr.add(4).readFloat();
                if (Math.abs(pitch - _lastPitch) > 2.0) {
                    // резкое изменение pitch = recoil — восстанавливаем
                    v2ptr.add(4).writeFloat(_lastPitch);
                } else {
                    _lastPitch = pitch;
                }
            } catch(e) {}
        }
    });
}

// ── [HH bypass] HTTP блокировка /anticheat/stats ──────────────────────
function hookHHNetwork() {
    Java.perform(function() {
        // OkHttp3 — основной HTTP клиент Unity/игр
        try {
            var OkHttpClient = Java.use('okhttp3.OkHttpClient');
            var Request      = Java.use('okhttp3.Request');
            var Response     = Java.use('okhttp3.Response');
            var Call         = Java.use('okhttp3.RealCall');

            Call.execute.implementation = function() {
                try {
                    var url = this.request().url().toString();
                    if (url.indexOf('/anticheat/stats') >= 0 ||
                        url.indexOf('/anticheat/') >= 0) {
                        // Возвращаем фейковый 200 OK пустым телом
                        var RealCall = Java.use('okhttp3.RealCall');
                        // Строим пустой успешный ответ
                        var ResponseBuilder = Java.use('okhttp3.Response$Builder');
                        var Protocol = Java.use('okhttp3.Protocol');
                        var rb = ResponseBuilder.$new();
                        rb.code(200);
                        rb.message('OK');
                        rb.protocol(Protocol.HTTP_1_1.value);
                        rb.request(this.request());
                        var MediaType = Java.use('okhttp3.MediaType');
                        var RbBody    = Java.use('okhttp3.ResponseBody');
                        var mt = MediaType.parse('application/json');
                        rb.body(RbBody.create(mt, '{}'));
                        return rb.build();
                    }
                } catch(ex) {}
                return this.execute();
            };
        } catch(e) {}

        // HttpURLConnection fallback
        try {
            var Conn = Java.use('java.net.HttpURLConnection');
            Conn.getResponseCode.implementation = function() {
                try {
                    var url = this.getURL().toString();
                    if (url.indexOf('/anticheat') >= 0) return 200;
                } catch(ex) {}
                return this.getResponseCode();
            };
        } catch(e) {}

        // Блокируем hhAnticheatButton handler
        try {
            var Presenter = Java.use('com.hyperhug.games.oxide.features.hhanticheat.HhAnticheatPopupPresenter');
            Presenter.Initialize.implementation = function() {};
        } catch(e) {}
    });
}

// ── Skip Ads ──────────────────────────────────────────────────────────
function hookSkipAds() {
    Java.perform(function() {
        ['com.applovin.mediation.ads.MaxInterstitialAd',
         'com.applovin.mediation.ads.MaxRewardedAd'].forEach(function(cls) {
            try {
                var C = Java.use(cls);
                if (C.showAd) C.showAd.overload().implementation = function() {};
                if (C.loadAd) C.loadAd.overload().implementation = function() {};
            } catch(e) {}
        });
        try {
            var Unity = Java.use('com.unity3d.ads.UnityAds');
            Unity.show.overload('android.app.Activity','java.lang.String',
                'com.unity3d.ads.IUnityAdsShowListener').implementation = function() {};
        } catch(e) {}
    });
}

// ── Anti root-detect ──────────────────────────────────────────────────
function hookAntiDetect() {
    Java.perform(function() {
        try {
            var RT = Java.use('java.lang.Runtime');
            RT.exec.overload('java.lang.String').implementation = function(cmd) {
                if (cmd && (cmd === 'su' || cmd.indexOf('which su') >= 0))
                    throw Java.use('java.io.IOException').$new('not found');
                return this.exec(cmd);
            };
        } catch(e) {}

        try {
            var PM = Java.use('android.app.ApplicationPackageManager');
            PM.getPackageInfo.overload('java.lang.String','int').implementation = function(pkg, flags) {
                return this.getPackageInfo(pkg, flags & ~0x40);
            };
        } catch(e) {}

        try {
            var FIS = Java.use('java.io.FileInputStream');
            FIS.$init.overload('java.lang.String').implementation = function(path) {
                if (path && path.indexOf('/proc/') >= 0 && path.indexOf('maps') >= 0)
                    return this.$init('/dev/null');
                return this.$init(path);
            };
        } catch(e) {}

        // Блокируем проверку integrity через Google Play (SafetyNet / Play Integrity)
        try {
            var IntegrityManager = Java.use('com.google.android.play.core.integrity.IntegrityManager');
            IntegrityManager.requestIntegrityToken.implementation = function(req) {
                // Возвращаем null-like pending result — игра не получит ответ
                return null;
            };
        } catch(e) {}
    });
}

// ── Recv конфига ──────────────────────────────────────────────────────
recv('config_update', function(msg) {
    if (!msg.payload) return;
    var p = msg.payload;
    if (p.aimbot)  Object.assign(CFG.aimbot,  p.aimbot);
    if (p.esp)     Object.assign(CFG.esp,      p.esp);
    if (p.freecam) Object.assign(CFG.freecam,  p.freecam);
    if (p.misc)    Object.assign(CFG.misc,     p.misc);
    if (p.antiac)  Object.assign(CFG.antiac,   p.antiac);
});

recv('freecam_move', function(msg) {
    if (!msg.payload) return;
    _freecamPos.x += (msg.payload.x || 0) * CFG.freecam.speed;
    _freecamPos.y += (msg.payload.y || 0) * CFG.freecam.speed;
    _freecamPos.z += (msg.payload.z || 0) * CFG.freecam.speed;
    applyFreecamPos();
});

// ── Init ──────────────────────────────────────────────────────────────
Java.perform(function() {
    hookAntiDetect();
    hookHHNetwork();
    hookSkipAds();

    var timer = setInterval(function() {
        if (!getBase()) return;
        clearInterval(timer);

        hookAimbot();
        hookSilentAim();
        hookMagicBullets();
        hookFastLoot();
        hookNightMode();
        hookFreeCam();
        hookNoRecoil();

        setInterval(scanEntities, 100);
        send({ type: 'ready' });
    }, 500);
});

// ── Дополнение: новые поля конфига из MenuView ────────────────────────
// adsOnly, movingLead, skeletons, airdrops, silentAim — обновляем recv
// (дополняет основной recv 'config_update' который уже есть в файле)

recv('config_update_v2', function(msg) {
    if (!msg.payload) return;
    var p = msg.payload;
    // aimbot
    if (p.aimbot) {
        if (p.aimbot.adsOnly    !== undefined) CFG.aimbot.adsOnly    = p.aimbot.adsOnly;
        if (p.aimbot.movingLead !== undefined) CFG.aimbot.movingLead = p.aimbot.movingLead;
    }
    // esp
    if (p.esp) {
        if (p.esp.skeletons !== undefined) CFG.esp.skeletons = p.esp.skeletons;
        if (p.esp.airdrops  !== undefined) CFG.esp.airdrops  = p.esp.airdrops;
    }
});
