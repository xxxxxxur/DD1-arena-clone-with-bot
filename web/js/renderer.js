/**
 * Authentic Darkest Dungeon: The Butcher's Circus Arena Stage Renderer.
 * Pure visualization layer — zero game math/rules!
 * Faithfully reproduces the original game's frontend visual pipeline:
 *  - Exact formation & status bar geometry (arena.screen.raid.darkest, screen.raid.status_bars.darkest)
 *  - Real overlay PNGs: selected_1, target_1/target_h_1, plus/plus_h, turnticker, stress_pip_*, tray_*, poptext_*, movename_frame
 *  - Real bone-attached skill FX (fxskill / fxhead / fxchest) following live actor/target lunge & close-up transforms
 *  - Real persistent Spine fx/halo overhead loops (stun_loop, daze_loop, deaths_door, afflicted, heroic)
 *  - Toggleable Darkest Dungeon Combat Close-Up Spotlight Camera ("技能特写镜头")
 */
import { SpineAssetCache } from "./spine21.js?v=20";
import { createColorFilter } from "./spine_batch.js?v=20";
import { createPostProcessor } from "./postprocess.js?v=10";
import { createArena3DBackground } from "./arena_3d.js?v=3";

const DEFAULT_VFX = {
  postProcess: true,
  bloom: true,
  ca: true,
  grain: true,
  groundShadows: true,
  ambientParticles: true,
  combatParticles: true,
  bloodCoverage: 1.0,
  bloodParticleScale: 1.0,
};

function loadVfxSettings() {
  try {
    const raw = localStorage.getItem("bc_vfx_settings");
    if (raw) return { ...DEFAULT_VFX, ...JSON.parse(raw) };
  } catch {}
  return { ...DEFAULT_VFX };
}

const FILTER_ACTED = createColorFilter({ brightness: 0.76 });
const FILTER_HIT_FLASH = createColorFilter({ brightness: 1.85, sepia: 0.55, hueRotate: -30 });
const FILTER_DODGE_GHOST = createColorFilter({ brightness: 0.68, contrast: 1.08 });
const FILTER_SHOCKWAVE_CRIT = {
  matrix: new Float32Array([0.65, 0.05, 0.02, 0.20, 0.18, 0.02, 0.08, 0.04, 0.04]),
  offset: new Float32Array([0.28, 0.04, 0.02]),
};
// 3-Tone Deathblow Impact-Frame Palette:
// - Background & other characters: deep crimson RED
// - Foreground characters (attacker & victim): pure stark BLACK silhouettes
// - Blood: vivid crimson RED; Attack/Hit FX & impact shockwaves: blazing pure WHITE
const FILTER_DEATHBLOW_OTHER_RED = {
  matrix: new Float32Array([0.42, 0.03, 0.03, 0.28, 0.02, 0.02, 0.14, 0.01, 0.01]),
  offset: new Float32Array([0.16, 0.008, 0.010]),
};
const FILTER_DEATHBLOW_ATTACKER = {
  matrix: new Float32Array([0.04, 0, 0, 0, 0.04, 0, 0, 0, 0.04]),
  offset: new Float32Array([0.01, 0.008, 0.01]),
};
const FILTER_DEATHBLOW_WHITE = {
  matrix: new Float32Array([0.12, 0, 0, 0, 0.12, 0, 0, 0, 0.12]),
  offset: new Float32Array([0.92, 0.92, 0.94]),
};

const STAGE_W = 1920;
const STAGE_H = 720;
// Exact perspective dirt pit floor line in arena.entrance_room_wall_*.png (1920x720)
const GROUND_Y = 636;

// Exact 4v4 formation coordinates matching arena.screen.raid.darkest (spacing 168px)
const LEFT_RANK_X = { 4: 284, 3: 452, 2: 620, 1: 788 };
const RIGHT_RANK_X = { 1: 1132, 2: 1300, 3: 1468, 4: 1636 };

// Real Spine 2.1 hero rigs are ~310-415px tall -> 0.86 matches Darkest Dungeon proportions
const HERO_SCALE = 0.86;

const OVERLAY_ASSETS = {
  selected: "overlays/selected_1.png",
  selected_noaction: "overlays/selected_noaction_1.png",
  target: "overlays/target_1.png",
  target_h: "overlays/target_h_1.png",
  plus: "overlays/plus.png",
  plus_h: "overlays/plus_h.png",
  turnticker: "overlays/turnticker.png",
  movename_frame: "overlays/movename_frame.png",
  stress_empty: "overlays/stress_pip_empty.png",
  stress_full: "overlays/stress_pip_full.png",
  stress_over: "overlays/stress_pip_full_overstressed.png",
  // Tray 24x24 status icons
  tray_bleed: "overlays/tray_bleed.png",
  tray_poison: "overlays/tray_poison.png",
  tray_stun: "overlays/tray_stun.png",
  tray_daze: "overlays/tray_daze.png",
  tray_tag: "overlays/tray_tag.png",
  tray_stealth: "overlays/tray_stealth.png",
  tray_riposte: "overlays/tray_riposte.png",
  tray_guard: "overlays/tray_guard.png",
  tray_guard_break: "overlays/tray_guard_break.png",
  tray_deathsdoor: "overlays/tray_deathsdoor.png",
  tray_block: "overlays/tray_health_damage_block.png",
  tray_regen: "overlays/tray_dot_hp_heal.png",
  tray_horror: "overlays/tray_dot_stress.png",
  tray_afflicted: "overlays/tray_afflicted.png",
  tray_virtued: "overlays/tray_virtued.png",
  tray_buff: "overlays/tray_buff.png",
  tray_debuff: "overlays/tray_debuff.png",
  // Poptext icons
  pop_bleed: "overlays/poptext_bleed.png",
  pop_bleed_resist: "overlays/poptext_bleed_resist.png",
  pop_poison: "overlays/poptext_poison.png",
  pop_poison_resist: "overlays/poptext_poison_resist.png",
  pop_daze: "overlays/poptext_daze.png",
  pop_daze_resist: "overlays/poptext_daze_resist.png",
  pop_stun_resist: "overlays/poptext_stun_resist.png",
  pop_tagged: "overlays/poptext_tagged.png",
  pop_riposte: "overlays/poptext_riposte.png",
  pop_guard: "overlays/poptext_guard.png",
  pop_guard_break: "overlays/poptext_guard_break.png",
  pop_death_avoided: "overlays/poptext_death_avoided.png",
  pop_block: "overlays/poptext_health_damage_block.png",
  pop_buff: "overlays/poptext_buff.png",
  pop_debuff: "overlays/poptext_debuff.png",
  pop_move_resist: "overlays/poptext_move_resist.png",
  pop_regen: "overlays/poptext_hp_heal_dot_onset.png",
};

export class ArenaRenderer {
  constructor(canvas, audio) {
    this.canvas = canvas;
    this.postfx = createPostProcessor(canvas);
    if (this.postfx) {
      this.sceneCanvas = document.createElement("canvas");
      this.ctx = this.sceneCanvas.getContext("2d", { alpha: false });
    } else {
      this.sceneCanvas = canvas;
      this.ctx = canvas.getContext("2d");
    }
    this.audio = audio;
    this.spineCache = new SpineAssetCache();

    this.arenaTier = "darkest";
    this.bgImage = null;
    this.arena3d = createArena3DBackground();
    this._bgBlurredCanvas = null;
    this.bgBlurTime = 0;
    this.bgBlurDuration = 0;
    this.bgBlurAlpha = 0;
    this.introTimer = 0;
    this.introDuration = 2.4;
    this._introPlayedForMatch = false;
    this.deathblowFreezeTimer = 0;
    this.deathblowHighlightTimer = 0;
    this.deathblowVictimUid = null;
    this.deathblowAttackerUid = null;
    this.deathblowMix = 0;
    this.deathblowBgDim = 0;
    this.caSpikeTimer = 0;
    this.caSpikeDuration = 0;
    this.caSpikeStrength = 0;
    this._pendingTransformBurst = null;
    this._transformStartMs = 0;
    this.skillOutroFx = [];
    this.behindCallouts = [];
    this.barkBubbles = [];
    this.holdActivate = null;
    this._armedParticleTimer = 0;
    this._lastSkillDef = null;
    this.finisherBanner = null;
    this.finisherTableauFrozen = false;
    this._finisherVictimUid = null;
    this.heavyCritImpactTimer = 0;
    this.stressBwMix = 0;
    this.stressBwHolding = false;
    this.bwFadeMix = 0;
    this.bwFadeTarget = 0;
    this._printGrainPattern = this._buildPrintGrainPattern();
    this._edgeErosionPattern = this._buildEdgeErosionPattern();
    this.screenBloodWipe = null; // Full-screen crimson blood splatter hiding hero -> corpse swap
    this.corpseSwapSplats = [];  // Localized expanding blood-splatter bursts directly over unit on corpse swap
    this.blockShieldFx = [];     // Reptilian scale-shield shimmer on BLOCKED hits
    this.dodgeFx = [];           // Crisp phantom afterimage + wind-whoosh speed streaks on MISS/DODGE
    this.shockwaveGhosts = [];   // Expanding backward silhouette shockwaves on CRIT / DEATHBLOW
    this.debutSpotlight = { active: false, age: 0, duration: 4.8 };
    this.arenaCritters = [];     // Occasional scurrying dungeon rats & descending spiders
    this._critterSpawnTimer = 4.0 + Math.random() * 5.0;
    this.lastStandActive = false;
    this.lastStandBlackout = 0;
    this.lastStandBlend = 0;
    this._loneDdUid = null;
    this._loneDdBlend = 0;
    // Feathered black circus theater curtains (0 = closed, 1 = open)
    this.curtainMode = "open";
    this.curtainProgress = 1.0;
    this.curtainHold = 0;
    this.loadArenaBackground("darkest");

    // Preload real Darkest Dungeon overlay PNG textures
    this.overlays = {};
    this._preloadOverlays();

    // Toggleable Darkest Dungeon Combat Close-Up Camera & Visual Effects Settings
    this.closeupEnabled = localStorage.getItem("bc_closeup") !== "false";
    this.vfx = loadVfxSettings();

    // 3D Ambient Dust, Ground Smoke, Volumetric Light Motes, Combat Splatter/DoT Particles & Persistent Ground Decals
    this.dustParticles = [];
    this.groundSmoke = [];
    this.lightMotes = [];
    this.combatParticles = [];
    this.groundDecals = [];
    this._bloodScratch = { amount: 0, seed: 0, deathsDoorPulse: 0, rimStrength: 0, rimDirX: 1, rimDirY: -0.35, rimR: 1.0, rimG: 0.80, rimB: 0.46 };
    this._initAmbientParticles();

    // Global Spine FX
    this.torchSpine = null;
    this._torchMode = "neutral";
    this.coinflipSpine = null;
    this.coinflipTimer = 0;
    this.coinflipWinnerText = "";
    this._initGlobalFx();

    // Runtime unit visual states keyed by uid
    this.unitVisuals = new Map();
    this.latestObs = null;
    this.selectedActorUid = null;
    this.armedSkill = null;
    this.hoveredUid = null;
    this.hoveredIcon = null;
    this.iconHitboxes = [];
    this.inspectedEnemyUid = null;

    // Active bone-attached & world FX, poptexts, move banner, dramatic banner
    this.activeFx = [];
    this.poptexts = [];
    this.moveBanner = null; // { text, age, life }
    this.banner = null;

    // Camera & Close-Up Spotlight state
    this.camZoom = 1.0;
    this.camTargetZoom = 1.0;
    this.camTilt = 0.0;
    this.camTargetTilt = 0.0;
    this.camX = STAGE_W * 0.5;
    this.camY = STAGE_H * 0.5;
    this.camTargetX = STAGE_W * 0.5;
    this.camTargetY = STAGE_H * 0.5;
    this.shakeTime = 0;
    this.shakeMag = 0;
    this.flashColor = null;
    this.flashAlpha = 0;

    this.spotlightAlpha = 0;
    this.spotlightTargetAlpha = 0;
    this.spotlightUids = new Set();
    this.closeupActive = false;
    this.closeupAge = 0;
    this.closeupCrit = false;
    this.closeupDir = -1;
    this.closeupIsAttack = true;
    this.outroActive = false;
    this.outroAge = 0;
    this.outroStart = null;
    this.hitStopTimer = 0;
    this._preloadedRosterSig = "";

    this.playbackId = 0;
    this.playbackSpeed = 1.0;
    this.lang = "zh";

    // Cached offscreen gradients, filtered overlays & scratch arrays (zero per-frame GPU filter / GC churn)
    this._filteredOverlays = new Map();
    this._dissolveFilter = { matrix: new Float32Array(9), offset: new Float32Array(3) };
    this._dbLerpFilter = { matrix: new Float32Array(9), offset: new Float32Array(3) };
    this._fxLerpFilter = { matrix: new Float32Array(9), offset: new Float32Array(3) };
    this._shadowScratch = { skewX: 0, scaleY: 0.28, offsetX: 0, offsetY: 3, alpha: 0.72 };
    this._backUnits = [];
    this._frontUnits = [];
    this._frameNow = performance.now();
    this._initCachedGradients();

    // Cache canvas layout dimensions via ResizeObserver to avoid per-frame layout reads
    this._canvasW = this.canvas.clientWidth || STAGE_W;
    this._canvasH = this.canvas.clientHeight || STAGE_H;
    if (typeof ResizeObserver !== "undefined") {
      this._resizeObserver = new ResizeObserver((entries) => {
        for (const entry of entries) {
          const cr = entry.contentRect;
          if (cr.width > 0 && cr.height > 0) {
            this._canvasW = cr.width;
            this._canvasH = cr.height;
          }
        }
      });
      this._resizeObserver.observe(this.canvas);
    }

    this.active = false;
    this._lastTs = performance.now();
    this._raf = 0;
  }

  setActive(isActive) {
    const next = !!isActive;
    if (this.active === next) return;
    this.active = next;
    if (next) {
      const cw = this.canvas.clientWidth;
      const ch = this.canvas.clientHeight;
      if (cw > 0 && ch > 0) {
        this._canvasW = cw;
        this._canvasH = ch;
      }
      this._lastTs = performance.now();
      if (!this._raf) {
        this._raf = requestAnimationFrame((ts) => this._loop(ts));
      }
    } else if (this._raf) {
      cancelAnimationFrame(this._raf);
      this._raf = 0;
    }
  }

  _initCachedGradients() {
    const ctx = this.ctx;
    const bgGrad = ctx.createLinearGradient(0, 0, 0, STAGE_H);
    bgGrad.addColorStop(0, "#190c0e");
    bgGrad.addColorStop(0.7, "#261214");
    bgGrad.addColorStop(1, "#0d0708");
    this._bgFallbackGrad = bgGrad;

    const seamGrad = ctx.createLinearGradient(0, STAGE_H - 24, 0, STAGE_H);
    seamGrad.addColorStop(0, "rgba(8, 5, 6, 0.0)");
    seamGrad.addColorStop(1, "rgba(8, 5, 6, 0.72)");
    this._seamGrad = seamGrad;

    // Pre-render static full-stage vignette (0.5x offscreen canvas -> visually identical smooth radial gradient)
    const vigCanvas = document.createElement("canvas");
    vigCanvas.width = STAGE_W >> 1;
    vigCanvas.height = STAGE_H >> 1;
    const vctx = vigCanvas.getContext("2d");
    vctx.scale(0.5, 0.5);
    const vig = vctx.createRadialGradient(STAGE_W * 0.5, STAGE_H * 0.45, 480, STAGE_W * 0.5, STAGE_H * 0.5, 1120);
    vig.addColorStop(0, "rgba(0,0,0,0)");
    vig.addColorStop(1, "rgba(0,0,0,0.68)");
    vctx.fillStyle = vig;
    vctx.fillRect(0, 0, STAGE_W, STAGE_H);
    this._vignetteCanvas = vigCanvas;

    // Pre-render overhead torch radial glow at alpha=1 inside its 1320x1320 bounding box
    const glowCanvas = document.createElement("canvas");
    glowCanvas.width = 330;
    glowCanvas.height = 330;
    const gctx = glowCanvas.getContext("2d");
    gctx.scale(0.25, 0.25);
    const glow = gctx.createRadialGradient(660, 530, 20, 660, 660, 660);
    glow.addColorStop(0, "rgba(255, 155, 60, 1)");
    glow.addColorStop(1, "rgba(255, 80, 20, 0)");
    gctx.fillStyle = glow;
    gctx.fillRect(0, 0, 1320, 1320);
    this._torchGlowCanvas = glowCanvas;

    // Pre-render close-up spotlight rim glow at alpha=1 inside its 1240x1240 bounding box
    const rimCanvas = document.createElement("canvas");
    rimCanvas.width = 310;
    rimCanvas.height = 310;
    const rctx = rimCanvas.getContext("2d");
    rctx.scale(0.25, 0.25);
    const rim = rctx.createRadialGradient(620, 620, 60, 620, 620, 620);
    rim.addColorStop(0, "rgba(180, 48, 22, 1)");
    rim.addColorStop(1, "rgba(0, 0, 0, 0)");
    rctx.fillStyle = rim;
    rctx.fillRect(0, 0, 1240, 1240);
    this._spotlightRimCanvas = rimCanvas;

    // Pre-render soft ambient occlusion contact shadow beneath character feet
    const contactCanvas = document.createElement("canvas");
    contactCanvas.width = 160;
    contactCanvas.height = 48;
    const cctx = contactCanvas.getContext("2d");
    cctx.save();
    cctx.translate(80, 24);
    cctx.scale(1, 0.3);
    const cgrad = cctx.createRadialGradient(0, 0, 8, 0, 0, 76);
    cgrad.addColorStop(0, "rgba(4, 1, 2, 0.85)");
    cgrad.addColorStop(0.55, "rgba(4, 1, 2, 0.45)");
    cgrad.addColorStop(1, "rgba(4, 1, 2, 0)");
    cctx.fillStyle = cgrad;
    cctx.fillRect(-80, -80, 160, 160);
    cctx.restore();
    this._contactShadowCanvas = contactCanvas;

    // Pre-bake spray-painted ground blood stamps (while screen wipe keeps original makeSplatStamp!)
    const makeSprayBloodStamp = (baseRgb, darkRgb, seed) => {
      const c = document.createElement("canvas");
      c.width = 96;
      c.height = 96;
      const g = c.getContext("2d");
      let s = seed;
      const rnd = () => { s = (s * 16807) % 2147483647; return (s - 1) / 2147483646; };
      const gauss = () => (rnd() + rnd() + rnd() - 1.5) / 1.5;
      const cx = 48;
      const cy = 48;
      for (let i = 0; i < 4; i++) {
        const bx = cx + gauss() * 11;
        const by = cy + gauss() * 11;
        const rad = 22 + rnd() * 18;
        const grad = g.createRadialGradient(bx, by, 1, bx, by, rad);
        grad.addColorStop(0, `rgba(${darkRgb}, 0.42)`);
        grad.addColorStop(0.5, `rgba(${baseRgb}, 0.24)`);
        grad.addColorStop(1, `rgba(${baseRgb}, 0)`);
        g.fillStyle = grad;
        g.beginPath();
        g.arc(bx, by, rad, 0, Math.PI * 2);
        g.fill();
      }
      for (let i = 0; i < 165; i++) {
        const ang = rnd() * Math.PI * 2;
        const radial = Math.pow(rnd(), 0.72) * 42;
        const px = cx + Math.cos(ang) * radial + gauss() * 3.5;
        const py = cy + Math.sin(ang) * radial + gauss() * 3.5;
        const distNorm = Math.min(1, Math.hypot(px - cx, py - cy) / 44);
        const r = (1.35 + rnd() * 2.75) * (1.18 - distNorm * 0.48);
        const a = (0.36 + rnd() * 0.58) * (1.0 - distNorm * 0.48);
        g.fillStyle = `rgba(${rnd() < 0.38 ? darkRgb : baseRgb}, ${a.toFixed(2)})`;
        g.beginPath();
        g.arc(px, py, r, 0, Math.PI * 2);
        g.fill();
      }
      for (let i = 0; i < 26; i++) {
        const ang = rnd() * Math.PI * 2;
        const dist = Math.pow(rnd(), 1.05) * 29;
        const bx = cx + Math.cos(ang) * dist;
        const by = cy + Math.sin(ang) * dist;
        const rx = 2.8 + rnd() * 5.2;
        const ry = 2.2 + rnd() * 3.8;
        g.fillStyle = `rgba(${rnd() < 0.52 ? darkRgb : baseRgb}, ${(0.62 + rnd() * 0.34).toFixed(2)})`;
        g.beginPath();
        g.ellipse(bx, by, rx, ry, ang, 0, Math.PI * 2);
        g.fill();
      }
      return c;
    };

    // Original splatter stamp canvases (preserved for screen blood wipe & blight!)
    const makeSplatStamp = (baseRgb, darkRgb, seed) => {
      const c = document.createElement("canvas");
      c.width = 64;
      c.height = 64;
      const g = c.getContext("2d");
      let s = seed;
      const rnd = () => {
        s = (s * 16807) % 2147483647;
        return (s - 1) / 2147483646;
      };
      const blobs = 5 + Math.floor(rnd() * 4);
      for (let i = 0; i < blobs; i++) {
        const ang = (i / blobs) * Math.PI * 2 + rnd() * 0.7;
        const dist = rnd() * 10;
        const rx = 6 + rnd() * 10;
        const ry = 5 + rnd() * 9;
        const bx = 32 + Math.cos(ang) * dist;
        const by = 32 + Math.sin(ang) * dist;
        const grad = g.createRadialGradient(bx, by, 1, bx, by, Math.max(rx, ry));
        grad.addColorStop(0, `rgba(${darkRgb}, 0.92)`);
        grad.addColorStop(0.65, `rgba(${baseRgb}, 0.78)`);
        grad.addColorStop(1, `rgba(${baseRgb}, 0)`);
        g.fillStyle = grad;
        g.beginPath();
        g.ellipse(bx, by, rx, ry, rnd() * Math.PI, 0, Math.PI * 2);
        g.fill();
      }
      for (let i = 0; i < 8; i++) {
        const ang = rnd() * Math.PI * 2;
        const dist = 12 + rnd() * 16;
        const r = 1.2 + rnd() * 2.8;
        g.fillStyle = `rgba(${baseRgb}, ${(0.55 + rnd() * 0.35).toFixed(2)})`;
        g.beginPath();
        g.arc(32 + Math.cos(ang) * dist, 32 + Math.sin(ang) * dist, r, 0, Math.PI * 2);
        g.fill();
      }
      return c;
    };
    this._bloodStamps = [
      makeSprayBloodStamp("108, 10, 14", "42, 3, 6", 1337),
      makeSprayBloodStamp("132, 14, 18", "56, 4, 7", 4219),
      makeSprayBloodStamp("86, 7, 11", "32, 2, 5", 7919),
      makeSprayBloodStamp("148, 18, 22", "64, 6, 9", 9973),
    ];
    this._screenBloodStamps = [
      makeSplatStamp("86, 8, 12", "36, 3, 5", 1337),
      makeSplatStamp("104, 11, 15", "46, 4, 6", 4219),
      makeSplatStamp("68, 6, 9", "28, 2, 4", 7919),
      makeSplatStamp("112, 15, 17", "52, 5, 7", 9973),
    ];
    this._blightStamps = [
      makeSplatStamp("78, 154, 28", "34, 72, 12", 2713),
      makeSplatStamp("96, 174, 38", "40, 84, 16", 6151),
    ];

    // Pre-bake 6 directional spray-paint blood mist & stipple clusters per tone
    const makeBloodDropSet = (rgb, darkRgb, seedBase) => {
      const sprites = [];
      for (let v = 0; v < 6; v++) {
        const c = document.createElement("canvas");
        c.width = 48;
        c.height = 48;
        const g = c.getContext("2d");
        let s = seedBase + v * 1973;
        const rnd = () => { s = (s * 16807) % 2147483647; return (s - 1) / 2147483646; };
        const gauss = () => (rnd() + rnd() + rnd() - 1.5) / 1.5;
        const cx = 24;
        const cy = 24;
        g.save();
        g.translate(cx + 2, cy);
        g.scale(1.45, 0.72);
        const mistGrad = g.createRadialGradient(0, 0, 1, 0, 0, 14);
        mistGrad.addColorStop(0, `rgba(${darkRgb}, 0.42)`);
        mistGrad.addColorStop(0.55, `rgba(${rgb}, 0.24)`);
        mistGrad.addColorStop(1, `rgba(${rgb}, 0)`);
        g.fillStyle = mistGrad;
        g.beginPath();
        g.arc(0, 0, 14, 0, Math.PI * 2);
        g.fill();
        g.restore();

        const dotCount = 34 + (v % 3) * 8;
        for (let i = 0; i < dotCount; i++) {
          const along = gauss() * 18;
          const spreadScale = along > 0 ? 7.2 : 11.0;
          const perp = gauss() * spreadScale;
          const px = cx + 2 + along;
          const py = cy + perp;
          const distNorm = Math.min(1, Math.hypot(along / 19, perp / 12));
          const r = (1.35 + rnd() * 2.35) * (1.12 - distNorm * 0.42);
          const a = (0.42 + rnd() * 0.54) * (1.0 - distNorm * 0.45);
          g.fillStyle = `rgba(${rnd() < 0.36 ? darkRgb : rgb}, ${a.toFixed(2)})`;
          g.beginPath();
          g.arc(px, py, r, 0, Math.PI * 2);
          g.fill();
        }
        for (let b = 0; b < 7; b++) {
          const px = cx + 5 + gauss() * 7.5;
          const py = cy + gauss() * 5.2;
          const rx = 2.6 + rnd() * 3.4;
          const ry = 1.8 + rnd() * 2.5;
          g.fillStyle = `rgba(${b < 2 ? darkRgb : rgb}, ${(0.76 + rnd() * 0.22).toFixed(2)})`;
          g.beginPath();
          g.ellipse(px, py, rx, ry, (rnd() - 0.5) * 0.6, 0, Math.PI * 2);
          g.fill();
        }
        sprites.push(c);
      }
      return sprites;
    };
    this._bloodDropSets = [
      makeBloodDropSet("78, 7, 11", "34, 2, 4", 1013),
      makeBloodDropSet("124, 13, 17", "54, 4, 7", 2909),
      makeBloodDropSet("212, 20, 26", "124, 9, 13", 5417),
    ];
    this._bloodDropWhite = makeBloodDropSet("255, 255, 255", "225, 222, 235", 8123);

    // Pre-bake large billowing aerosol blood-mist clouds ("大的血雾")
    const makeBloodMistSet = (rgb, darkRgb, seedBase) => {
      const out = [];
      for (let v = 0; v < 3; v++) {
        const c = document.createElement("canvas");
        c.width = 72;
        c.height = 72;
        const g = c.getContext("2d");
        let s = seedBase + v * 2503;
        const rnd = () => { s = (s * 16807) % 2147483647; return (s - 1) / 2147483646; };
        const gauss = () => (rnd() + rnd() + rnd() - 1.5) / 1.5;
        for (let k = 0; k < 5; k++) {
          const bx = 36 + gauss() * 11;
          const by = 36 + gauss() * 11;
          const rad = 18 + rnd() * 15;
          const grad = g.createRadialGradient(bx, by, 1, bx, by, rad);
          grad.addColorStop(0, `rgba(${darkRgb}, 0.34)`);
          grad.addColorStop(0.55, `rgba(${rgb}, 0.20)`);
          grad.addColorStop(1, `rgba(${rgb}, 0)`);
          g.fillStyle = grad;
          g.beginPath();
          g.arc(bx, by, rad, 0, Math.PI * 2);
          g.fill();
        }
        // Subtle spray-grain stipple inside the mist cloud
        for (let d = 0; d < 65; d++) {
          const px = 36 + gauss() * 24;
          const py = 36 + gauss() * 24;
          const dn = Math.min(1, Math.hypot(px - 36, py - 36) / 32);
          g.fillStyle = `rgba(${d % 3 === 0 ? darkRgb : rgb}, ${((0.18 + rnd() * 0.28) * (1 - dn * 0.7)).toFixed(2)})`;
          g.beginPath();
          g.arc(px, py, 0.9 + rnd() * 2.1, 0, Math.PI * 2);
          g.fill();
        }
        out.push(c);
      }
      return out;
    };
    this._bloodMistSprites = [
      makeBloodMistSet("118, 12, 16", "52, 4, 7", 3109),
      makeBloodMistSet("188, 18, 24", "96, 8, 12", 6301),
    ];
    this._bloodMistWhite = makeBloodMistSet("255, 255, 255", "225, 222, 235", 9103);

    // Pre-bake cohesive heavy liquid blood teardrops ("血滴")
    const makeLiquidDropSet = (rgb, darkRgb, highlightRgb) => {
      const out = [];
      for (let v = 0; v < 3; v++) {
        const c = document.createElement("canvas");
        c.width = 32;
        c.height = 32;
        const g = c.getContext("2d");
        g.fillStyle = `rgb(${rgb})`;
        g.beginPath();
        if (v === 0) {
          g.moveTo(29, 16);
          g.bezierCurveTo(25, 8, 13, 10, 4, 16);
          g.bezierCurveTo(13, 22, 25, 24, 29, 16);
        } else if (v === 1) {
          g.moveTo(28, 15);
          g.bezierCurveTo(22, 7, 10, 12, 3, 17);
          g.bezierCurveTo(11, 21, 23, 25, 28, 15);
        } else {
          g.moveTo(27, 16);
          g.bezierCurveTo(23, 9, 14, 11, 6, 16);
          g.bezierCurveTo(14, 21, 23, 23, 27, 16);
        }
        g.closePath();
        g.fill();
        // Dark coagulated rim along bottom edge
        g.strokeStyle = `rgba(${darkRgb}, 0.72)`;
        g.lineWidth = 1.6;
        g.stroke();
        // Wet specular glint near leading bulb
        g.fillStyle = `rgba(${highlightRgb}, 0.42)`;
        g.beginPath();
        g.ellipse(22, 14, 3.2, 1.4, -0.25, 0, Math.PI * 2);
        g.fill();
        out.push(c);
      }
      return out;
    };
    this._bloodLiquidDrops = [
      makeLiquidDropSet("98, 9, 13", "36, 2, 5", "210, 75, 78"),
      makeLiquidDropSet("142, 14, 18", "56, 4, 7", "235, 95, 95"),
      makeLiquidDropSet("215, 22, 28", "112, 8, 12", "255, 165, 165"),
    ];
    this._bloodLiquidWhite = makeLiquidDropSet("255, 255, 255", "220, 220, 230", "255, 255, 255");

    this._corpseSprayStamps = this._screenBloodStamps;
    const bloodWipe = ctx.createLinearGradient(0, STAGE_H, STAGE_W, 0);
    bloodWipe.addColorStop(0, "#1b0407");
    bloodWipe.addColorStop(0.52, "#41090e");
    bloodWipe.addColorStop(1, "#220407");
    this._bloodWipeFill = bloodWipe;

    // Pre-bake soft irregular matte dust/ash flake sprites (looks like real gritty dust, NOT bright glowing dots!)
    const makeDustSprite = (rgb, seed) => {
      const c = document.createElement("canvas");
      c.width = 24;
      c.height = 24;
      const g = c.getContext("2d");
      let s = seed;
      const rnd = () => {
        s = (s * 16807) % 2147483647;
        return (s - 1) / 2147483646;
      };
      for (let i = 0; i < 4; i++) {
        const bx = 12 + (rnd() - 0.5) * 6;
        const by = 12 + (rnd() - 0.5) * 5;
        const rx = 3.5 + rnd() * 5.0;
        const ry = 2.0 + rnd() * 3.5;
        const grad = g.createRadialGradient(bx, by, 0.5, bx, by, Math.max(rx, ry));
        grad.addColorStop(0, `rgba(${rgb}, 0.55)`);
        grad.addColorStop(0.55, `rgba(${rgb}, 0.22)`);
        grad.addColorStop(1, `rgba(${rgb}, 0)`);
        g.fillStyle = grad;
        g.beginPath();
        g.ellipse(bx, by, rx, ry, rnd() * Math.PI, 0, Math.PI * 2);
        g.fill();
      }
      return c;
    };
    this._dustSprites = [
      makeDustSprite("152, 138, 122", 311),
      makeDustSprite("126, 114, 102", 733),
      makeDustSprite("168, 148, 126", 1291),
    ];

    // Pre-bake soft low-lying arena ground smoke / dirt-mist puff sprites
    const makeSmokePuff = (rgb, seed) => {
      const c = document.createElement("canvas");
      c.width = 200;
      c.height = 96;
      const g = c.getContext("2d");
      let s = seed;
      const rnd = () => {
        s = (s * 16807) % 2147483647;
        return (s - 1) / 2147483646;
      };
      for (let i = 0; i < 7; i++) {
        const bx = 55 + rnd() * 90;
        const by = 32 + rnd() * 36;
        const rx = 34 + rnd() * 36;
        const ry = 16 + rnd() * 18;
        const grad = g.createRadialGradient(bx, by, 4, bx, by, rx);
        grad.addColorStop(0, `rgba(${rgb}, 0.34)`);
        grad.addColorStop(0.55, `rgba(${rgb}, 0.14)`);
        grad.addColorStop(1, `rgba(${rgb}, 0)`);
        g.save();
        g.translate(bx, by);
        g.scale(1, ry / rx);
        g.fillStyle = grad;
        g.beginPath();
        g.arc(0, 0, rx, 0, Math.PI * 2);
        g.fill();
        g.restore();
      }
      return c;
    };
    this._smokePuffs = [
      makeSmokePuff("132, 116, 98", 5003),
      makeSmokePuff("96, 84, 74", 8231),
    ];
  }

  getVfxSettings() {
    return { ...this.vfx };
  }

  setVfxSetting(key, value) {
    if (!(key in DEFAULT_VFX)) return;
    if (typeof DEFAULT_VFX[key] === "number") {
      const n = Number(value);
      this.vfx[key] = Number.isFinite(n) ? Math.max(0, Math.min(2.5, n)) : DEFAULT_VFX[key];
    } else {
      this.vfx[key] = !!value;
    }
    try {
      localStorage.setItem("bc_vfx_settings", JSON.stringify(this.vfx));
    } catch {}
    if (key === "combatParticles" && !this.vfx.combatParticles) {
      this.combatParticles.length = 0;
    }
  }

  _initAmbientParticles() {
    this.dustParticles.length = 0;
    this.groundSmoke.length = 0;
    this.lightMotes.length = 0;
    // 64 soft matte dusty ash flakes across wide 3D depth z in [0.28, 2.20]
    // (tiny distant wall haze -> midground around fighters -> large out-of-focus close foreground flakes!)
    for (let i = 0; i < 64; i++) {
      // Stratified depth distribution for unmistakable 3D depth layering
      const band = i % 3;
      const z = band === 0
        ? (1.35 + Math.random() * 0.85) // Far background
        : band === 1
          ? (0.78 + Math.random() * 0.55) // Midground around fighters
          : (0.28 + Math.random() * 0.42); // Close foreground near lens!
      // Farther dust lands higher up near the back wall; closer dust lands lower toward front pit edge
      const floorY = GROUND_Y - 52 + ((2.20 - z) / 1.92) * 96;
      const startSettled = i % 4 === 0 && z > 0.62;
      this.dustParticles.push({
        x: Math.random() * STAGE_W,
        y: startSettled ? floorY : (45 + Math.random() * Math.max(80, floorY - 55)),
        z,
        floorY,
        vx: (3 + Math.random() * 14) * (Math.random() < 0.5 ? -1 : 1),
        vy: 3 + Math.random() * 9,
        size: 6.5 + Math.random() * 5.5,
        angle: Math.random() * Math.PI * 2,
        vAng: (Math.random() - 0.5) * 0.9,
        alpha: band === 2 ? (0.14 + Math.random() * 0.16) : (0.18 + Math.random() * 0.26),
        phase: Math.random() * Math.PI * 2,
        sprite: i % 3,
        state: startSettled ? "settled" : "air",
        settleTimer: startSettled ? (1.5 + Math.random() * 4.0) : 0,
      });
    }
    // 18 low-lying drifting arena floor smoke / dirt-mist clouds
    for (let i = 0; i < 18; i++) {
      const z = 0.72 + Math.random() * 0.65;
      this.groundSmoke.push({
        x: Math.random() * (STAGE_W + 400) - 200,
        y: GROUND_Y - 26 + (z - 0.72) * 72 + (Math.random() - 0.5) * 14,
        z,
        vx: (10 + Math.random() * 18) * (i % 3 === 0 ? -1 : 1),
        w: (240 + Math.random() * 220) / z,
        h: (74 + Math.random() * 54) / z,
        alpha: 0.16 + Math.random() * 0.18,
        phase: Math.random() * Math.PI * 2,
        puff: i % 2,
      });
    }
    // 14 subtle golden light motes drifting strictly inside the overhead light cones
    for (let i = 0; i < 14; i++) {
      const z = 0.62 + Math.random() * 0.78;
      this.lightMotes.push({
        x: STAGE_W * 0.5 + (Math.random() - 0.5) * 680,
        y: 30 + Math.random() * 560,
        z,
        vx: (Math.random() - 0.5) * 10,
        vy: 5 + Math.random() * 11,
        r: 1.6 + Math.random() * 2.2,
        phase: Math.random() * Math.PI * 2,
        speed: 1.4 + Math.random() * 1.8,
      });
    }
  }

  _getFilteredOverlay(key, filterStr) {
    const img = this._imgReady(key);
    if (!img) return null;
    const cacheKey = `${key}|${filterStr}`;
    let cached = this._filteredOverlays.get(cacheKey);
    if (cached) return cached;
    const c = document.createElement("canvas");
    c.width = img.naturalWidth;
    c.height = img.naturalHeight;
    const g = c.getContext("2d");
    g.filter = filterStr;
    g.drawImage(img, 0, 0);
    this._filteredOverlays.set(cacheKey, c);
    return c;
  }

  _preloadOverlays() {
    for (const [key, rel] of Object.entries(OVERLAY_ASSETS)) {
      const img = new Image();
      img.src = `/api/game_asset/${rel}`;
      this.overlays[key] = img;
    }
  }

  _imgReady(key) {
    const im = this.overlays[key];
    return im && im.complete && im.naturalWidth > 0 ? im : null;
  }

  async _initGlobalFx() {
    this.torchSpine = await this.spineCache.createGlobalFx("arena_torch");
    if (this.torchSpine) {
      this.torchSpine.setAnimation("neutral", true);
    }
    this._torchMode = "neutral";
  }

  setCloseupEnabled(enabled) {
    this.closeupEnabled = !!enabled;
    localStorage.setItem("bc_closeup", this.closeupEnabled ? "true" : "false");
    if (!this.closeupEnabled) {
      this._resetCamera();
    }
  }

  loadArenaBackground(tier) {
    if (tier === this.arenaTier && this.bgImage) return;
    this.arenaTier = tier || "darkest";
    const requestedTier = this.arenaTier;
    const img = new Image();
    img.src = `/api/arena_bg/${this.arenaTier}`;
    img.onload = () => {
      if (this.arenaTier === requestedTier) {
        this.bgImage = img;
        this.arena3d?.setImage(img);
        this._bakeBackgroundXBlur(img);
      }
    };
  }

  _triggerCaSpike(strength = 0.095, duration = 0.45) {
    this.caSpikeStrength = Math.max(this.caSpikeStrength, strength);
    this.caSpikeDuration = Math.max(this.caSpikeDuration, duration);
    this.caSpikeTimer = Math.max(this.caSpikeTimer, duration);
  }

  _beginDeathblowImpactFrame(actorVis, victimVis) {
    if (victimVis) this.deathblowVictimUid = victimVis.uid;
    if (actorVis) this.deathblowAttackerUid = actorVis.uid;
    this.deathblowHighlightTimer = Math.max(this.deathblowHighlightTimer, 2.2);
    this.deathblowFreezeTimer = Math.max(this.deathblowFreezeTimer, 0.65);
    this.deathblowMix = 1.0;
    this.deathblowBgDim = 0.88;
    if (this.closeupEnabled) {
      this.spotlightAlpha = Math.max(this.spotlightAlpha, 0.78);
      this.spotlightTargetAlpha = 0.80;
    }
    this._triggerCaSpike(0.16, 1.45);
  }

  async _playScreenBloodWipe(onCovered) {
    const playbackId = this.playbackId;
    const speed = this.playbackSpeed;
    const fadeIn = Math.max(0.09, 0.15 / speed);
    const hold = 0.09;
    const fadeOut = Math.max(0.30, 0.52 / speed);
    // Full-screen crimson blood splatter across the lens hiding the Hero -> Corpse swap!
    const splats = [];
    for (let i = 0; i < 20; i++) {
      splats.push({
        x: (i / 20) * STAGE_W + (Math.random() - 0.5) * 190,
        y: 60 + Math.random() * (STAGE_H - 120),
        size: 260 + Math.random() * 340,
        angle: Math.random() * Math.PI * 2,
        dripSpeed: 28 + Math.random() * 68,
        stamp: i % this._screenBloodStamps.length,
        alpha: 0.82 + Math.random() * 0.18,
      });
    }
    const wipe = { age: 0, fadeIn, hold, fadeOut, splats, covered: false };
    this.screenBloodWipe = wipe;
    await new Promise((resolve) => setTimeout(resolve, fadeIn * 1000));
    if (playbackId !== this.playbackId) return;

    // Commit at full opacity, even if a slow frame hasn't advanced the ramp yet.
    wipe.age = fadeIn;
    onCovered();
    wipe.covered = true;
    await new Promise((resolve) => setTimeout(resolve, Math.max(hold + 0.08, 0.24 / speed) * 1000));
  }

  _startBattleIntro() {
    this.introDuration = 2.4;
    this.introTimer = this.introDuration;
    this._introPlayedForMatch = true;
    // Start with feathered black curtains closed briefly to conceal Spine asset loading, then smoothly part open!
    this.curtainMode = "opening";
    this.curtainProgress = 0.0;
    this.curtainHold = 0.35;
    // Trigger unhurried theatrical 3-spotlight debut sweep as curtains part open!
    this.debutSpotlight = { active: true, age: 0, duration: 4.8 };
  }

  _closeCurtain() {
    if (this.curtainMode === "closing" || this.curtainMode === "closed") return;
    this.curtainMode = "closing";
    this.curtainHold = 0;
  }

  _kickUpDust(originX, power = 1.0) {
    if (!this.vfx.ambientParticles) return;
    for (let i = 0; i < this.dustParticles.length; i++) {
      const p = this.dustParticles[i];
      if (p.state !== "settled") continue;
      const dist = Math.abs(p.x - originX);
      if (dist < 280 * power) {
        p.state = "air";
        p.vy = -(35 + Math.random() * 75) * power;
        p.vx += (p.x >= originX ? 1 : -1) * (15 + Math.random() * 40) * power;
        p.settleTimer = 0;
      }
    }
  }

  /**
   * Pre-bake a 1D X-axis motion-blurred copy of the arena background once on load (zero per-frame blur cost!).
   * Blended smoothly with fade-in / fade-out whenever a skill or action moves forward/backward.
   */
  _bakeBackgroundXBlur(img) {
    const bw = STAGE_W >> 1;
    const bh = STAGE_H >> 1;
    const c = document.createElement("canvas");
    c.width = bw;
    c.height = bh;
    const g = c.getContext("2d", { alpha: false });
    // 13-tap weighted 1D horizontal Gaussian motion blur spanning ~±26px in stage space
    const offsets = [-13, -10.5, -8, -5.5, -3.5, -1.8, 0, 1.8, 3.5, 5.5, 8, 10.5, 13];
    const weights = [0.032, 0.052, 0.075, 0.098, 0.116, 0.127, 0.132, 0.127, 0.116, 0.098, 0.075, 0.052, 0.032];
    const wSum = weights.reduce((a, b) => a + b, 0);
    g.fillStyle = "#0a0506";
    g.fillRect(0, 0, bw, bh);
    // Draw base first, then accumulate shifted horizontal taps
    g.globalAlpha = 1.0;
    g.drawImage(img, 0, 0, bw, bh);
    for (let i = 0; i < offsets.length; i++) {
      g.globalAlpha = weights[i] / wSum;
      g.drawImage(img, offsets[i], 0, bw, bh);
    }
    g.globalAlpha = 1.0;
    this._bgBlurredCanvas = c;
  }

  _triggerBgMotionBlur(duration = 0.58) {
    const scaledDur = duration / Math.max(0.5, this.playbackSpeed || 1.0);
    // If already fading in or holding, extend smoothly without resetting fade-in
    if (this.bgBlurDuration > 0 && this.bgBlurTime < this.bgBlurDuration) {
      const remaining = this.bgBlurDuration - this.bgBlurTime;
      if (remaining < scaledDur * 0.7) {
        this.bgBlurDuration = this.bgBlurTime + scaledDur * 0.7;
      }
      return;
    }
    this.bgBlurTime = 0;
    this.bgBlurDuration = scaledDur;
  }

  setLanguage(lang) {
    this.lang = lang;
  }

  setPlaybackSpeed(spd) {
    this.playbackSpeed = Math.max(0.5, Math.min(4.0, spd));
  }

  syncObservation(obs) {
    this.latestObs = obs;
    if (!obs) return;
    // Keep the frozen winning-Deathblow diorama intact behind the Match Results Poster
    // (do not delete/corpse-swap the killed victim or reset animations when obs.finished arrives!)
    if (this.finisherTableauFrozen && obs.finished) {
      return;
    }
    // If a new live match starts without an explicit reset(), ensure finisher freeze is cleared!
    if (!obs.finished && this.finisherTableauFrozen) {
      this.finisherTableauFrozen = false;
      this.finisherBanner = null;
      this._finisherVictimUid = null;
      this.bwFadeMix = 0;
      this.bwFadeTarget = 0;
    }
    if (!this._introPlayedForMatch && !obs.finished) {
      this._startBattleIntro();
    }

    // Last-Stand Dramatic Backlight Mode: triggers once either side is down to their final surviving hero!
    if (!obs.finished) {
      const myAlive = (obs.my_units || []).filter((u) => u.alive && !u.is_corpse).length;
      const enAlive = (obs.enemy_units || []).filter((u) => u.alive && !u.is_corpse).length;
      if ((myAlive === 1 || enAlive === 1) && !this.lastStandActive) {
        this.lastStandActive = true;
        this.lastStandBlackout = 1.45; // Slower dramatic blackout cut before rear-center spotlight reveals!
        this.lastStandBlend = 0.0;
      }
    }

    if (this.torchSpine) {
      const wantTorch = obs.finished ? "neutral" : obs.is_my_turn ? "player_turn" : "enemy_turn";
      if (this._torchMode !== wantTorch) {
        this._torchMode = wantTorch;
        this.torchSpine.setAnimation(wantTorch, true);
      }
    }

    const seen = new Set();
    const syncList = (units, isEnemy) => {
      for (const u of units) {
        seen.add(u.uid);
        const formX = u.alive
          ? (isEnemy ? RIGHT_RANK_X[u.rank] || 1400 : LEFT_RANK_X[u.rank] || 500)
          : (isEnemy ? 1860 : 60);

        let vis = this.unitVisuals.get(u.uid);
        if (!vis) {
          vis = {
            uid: u.uid,
            unit: u,
            isEnemy,
            x: formX,
            y: GROUND_Y,
            formationX: formX,
            targetX: formX,
            targetY: GROUND_Y,
            scaleMul: 1.0,
            targetScaleMul: 1.0,
            lungeOffsetX: 0,
            liveHp: u.hp,
            displayHp: u.hp,
            hpBufferHold: 0,
            liveStress: u.stress,
            spine: null,
            animName: "",
            overrideTimer: 0,
            hitFlash: 0,
            deathDissolve: -1,
            alpha: u.alive ? 1 : 0,
            loadingAnim: null,
            // Persistent overhead Spine halo (stun_loop / daze_loop / deaths_door)
            haloSpine: null,
            haloAnim: "",
            haloLoading: false,
            // Persistent Spine-bound bloodstain level (0..1) & continuous DoT particle emitters
            bloodLevel: 0,
            bloodSeed: (Array.from(String(u.uid)).reduce((h, ch) => ((h * 31 + ch.charCodeAt(0)) & 0xffff), 17) % 997) * 0.137,
            _bleedEmitAcc: 0,
            _blightEmitAcc: 0,
          };
          this.unitVisuals.set(u.uid, vis);
        }
        if (vis.unit.hero_id !== u.hero_id || vis.unit.variant !== u.variant || vis.unit.is_beast !== u.is_beast) {
          vis.animName = "";
          vis.loadingAnim = null;
          vis.overrideTimer = 0;
          vis.spine = null;
        }
        vis.unit = u;
        vis.liveHp = u.hp;
        vis.liveStress = u.stress;
        if (Math.abs(vis.displayHp - u.hp) > u.max_hp) vis.displayHp = u.hp;
        vis.isEnemy = isEnemy;
        vis.formationX = formX;
        if (!this.closeupActive || !this.spotlightUids.has(u.uid)) {
          vis.targetX = formX;
          vis.targetY = GROUND_Y;
          vis.targetScaleMul = 1.0;
        }

        const desiredBase = u.is_corpse ? "dead" : "combat";
        if (vis.overrideTimer <= 0 && vis.animName !== desiredBase) {
          this._loadUnitAnim(vis, desiredBase, true);
        }

        // Sync persistent overhead Spine halo (Stunned -> stun_loop, Dazed -> daze_loop, Death's Door -> deaths_door)
        this._syncUnitHalo(vis);
      }
    };

    syncList(obs.my_units || [], false);
    syncList(obs.enemy_units || [], true);

    for (const uid of Array.from(this.unitVisuals.keys())) {
      if (!seen.has(uid)) this.unitVisuals.delete(uid);
    }
  }

  async _syncUnitHalo(vis) {
    const u = vis.unit;
    let wantHalo = "";
    if (u.alive && !u.is_corpse) {
      if (u.stunned) wantHalo = "stun_loop";
      else if (u.dazed) wantHalo = "daze_loop";
      else if (u.at_deaths_door) wantHalo = "deaths_door";
    }

    if (!wantHalo) {
      vis.haloAnim = "";
      return;
    }
    if (vis.haloAnim === wantHalo && vis.haloSpine) return;
    vis.haloAnim = wantHalo;
    if (!vis.haloSpine && !vis.haloLoading) {
      vis.haloLoading = true;
      const inst = await this.spineCache.createGlobalFx("halo");
      vis.haloLoading = false;
      if (inst) {
        vis.haloSpine = inst;
        if (vis.haloAnim) vis.haloSpine.setAnimation(vis.haloAnim, true);
      }
    } else if (vis.haloSpine) {
      vis.haloSpine.setAnimation(wantHalo, true);
    }
  }

  /**
   * Background-preload all combat Spine skeletons & FX for all 8 heroes so every skill click
   * swaps attacker/target poses & FX SYNCHRONOUSLY at 0ms with zero network stall!
   */
  preloadCombatAssets(obs, heroesCatalog) {
    if (!obs || !heroesCatalog) return;
    const allUnits = [...(obs.my_units || []), ...(obs.enemy_units || [])];
    const sig = allUnits.map((u) => `${u.hero_id}:${u.variant}:${(u.equipped_skills || []).join(",")}`).join("|");
    if (sig === this._preloadedRosterSig) return;
    this._preloadedRosterSig = sig;

    for (const fx of ["blood_splatter", "death_medium", "death_corpse_medium", "halo", "stress_cloud", "mark_target"]) {
      this.spineCache.createGlobalFx(fx).catch(() => {});
    }
    for (const u of allUnits) {
      const hdef = heroesCatalog[u.hero_id];
      const anims = new Set(["combat", "defend", "dead", "afflicted", "heroic"]);
      const fxs = new Set();
      if (hdef && hdef.skills) {
        for (const sid of u.equipped_skills || []) {
          const sd = hdef.skills.find((s) => s.id === sid);
          if (!sd) continue;
          if (sd.anim) anims.add(sd.anim);
          if (sd.fx) fxs.add(sd.fx);
          if (sd.targfx && sd.targfx !== "mark_target") fxs.add(sd.targfx);
        }
      }
      if (u.hero_id === "highwayman") {
        anims.add("attack_slice");
        fxs.add("opened_vein");
      } else if (u.hero_id === "man_at_arms") {
        anims.add("attack_shield");
        fxs.add("riposte");
      }
      for (const a of anims) {
        this.spineCache.createHeroAnim(u.hero_id, a, u.variant).catch(() => {});
      }
      for (const fx of fxs) {
        this.spineCache.createHeroFx(u.hero_id, fx).catch(() => {});
      }
    }
  }

  _loadUnitAnim(vis, animName, loop = true, track = animName) {
    const u = vis.unit;
    if (u.hero_id === "abomination") {
      track += u.is_beast ? "_beast" : "_human";
    }
    const reqKey = `${u.hero_id}:${u.variant}:${animName}:${track}`;
    if (loop && vis.loadingAnim === reqKey) return;
    vis.loadingAnim = reqKey;

    // 0ms SYNCHRONOUS fast path when preloaded in cache!
    const syncInst = this.spineCache.createHeroAnimSync(u.hero_id, animName, u.variant);
    if (syncInst) {
      syncInst.setAnimation(syncInst.animations[track] ? track : animName, loop);
      vis.spine = syncInst;
      vis.animName = animName;
      return;
    }

    this.spineCache.createHeroAnim(u.hero_id, animName, u.variant).then((inst) => {
      if (vis.loadingAnim !== reqKey || !inst) return;
      inst.setAnimation(inst.animations[track] ? track : animName, loop);
      vis.spine = inst;
      vis.animName = animName;
    });
  }

  /**
   * Compute live world coordinates (x, y, scale, flipX) for an anchor on a unit.
   * Uses the hero's REAL Spine bone coordinates (fxskill / fxchest / fxhead)!
   */
  _resolveUnitAnchor(vis, anchor = "feet", extraOffsetY = 0) {
    const baseX = vis.x + vis.lungeOffsetX;
    const baseY = vis.y;
    const sc = HERO_SCALE * vis.scaleMul;
    const dir = vis.isEnemy ? -1 : 1;

    if (anchor === "feet" || anchor === "fxskill") {
      return { x: baseX, y: baseY + extraOffsetY * sc, scale: sc, flipX: vis.isEnemy };
    }

    const boneName = anchor === "head" || anchor === "fxhead" ? "fxhead" : "fxchest";
    const bonePos = vis.spine?.getBonePos(boneName);
    if (bonePos) {
      return {
        x: baseX + bonePos.x * sc * dir,
        y: baseY + (bonePos.y + extraOffsetY) * sc,
        scale: sc,
        flipX: vis.isEnemy,
      };
    }

    const fallbackY = boneName === "fxhead" ? -260 : -178;
    return {
      x: baseX,
      y: baseY + (fallbackY + extraOffsetY) * sc,
      scale: sc,
      flipX: vis.isEnemy,
    };
  }

  _beginSkillCloseup(actorVis, targets, isAttack) {
    if (!this.closeupEnabled) return;
    this.introTimer = 0;
    this.debutSpotlight.active = false;
    const wasActive = this.closeupActive;
    this.outroActive = false;
    this.outroStart = null;
    this.closeupActive = true;
    this.closeupAge = 0;
    this.closeupCrit = false;
    this.closeupIsAttack = !!isAttack;
    this.closeupDir = actorVis ? (actorVis.isEnemy ? 1 : -1) : -1;
    this.spotlightUids.clear();
    if (actorVis) this.spotlightUids.add(actorVis.uid);
    for (const tv of targets) this.spotlightUids.add(tv.uid);

    // Authentic Darkest Dungeon Camera Presentation (melee.times / ranged.times):
    // Non-spotlight units remain visible in the background, just dimmed/desaturated (NOT hidden).
    this.spotlightTargetAlpha = 0.48;
    if (!wasActive) {
      this.spotlightAlpha = 0.34;
      this.camZoom = 1.16;
      this.camX = STAGE_W * 0.5;
      this.camY = STAGE_H * 0.525;
      this.camTilt = this.closeupDir * 0.018;
    }
    this.camTargetZoom = 1.24;
    this.camTargetX = STAGE_W * 0.5;
    this.camTargetY = STAGE_H * 0.53;
    this.camTargetTilt = this.closeupDir * (isAttack ? 0.055 : 0.026);

    const snapUnit = (vis, finalX, finalY, finalScale, snapKickX = 0) => {
      vis.targetX = finalX;
      vis.targetY = finalY;
      vis.targetScaleMul = finalScale;
      if (!wasActive) {
        // Snap immediately to foreground duel position with a crisp 38px kinetic entry kick!
        vis.x = finalX + snapKickX;
        vis.y = finalY;
        vis.scaleMul = finalScale * 0.94;
      }
    };

    const isSelfOnly = targets.length === 1 && actorVis && targets[0].uid === actorVis.uid;
    if (isSelfOnly && actorVis) {
      snapUnit(actorVis, STAGE_W * 0.5, GROUND_Y + 18, 1.32, 0);
      return;
    }

    if (actorVis) {
      const attackerSide = actorVis.isEnemy ? 1 : -1;
      // Attacker snaps slightly behind center-duel and lunges forward into the blow
      snapUnit(actorVis, STAGE_W * 0.5 + attackerSide * 218, GROUND_Y + 18, 1.30, attackerSide * 42);
    }

    const otherTargets = targets.filter((tv) => !actorVis || tv.uid !== actorVis.uid);
    if (otherTargets.length === 1) {
      const tv = otherTargets[0];
      const targetSide = actorVis ? (actorVis.isEnemy ? -1 : 1) : (tv.isEnemy ? 1 : -1);
      // Target snaps into duel frame and slides back on impact recoil
      snapUnit(tv, STAGE_W * 0.5 + targetSide * (isAttack ? 215 : 230), GROUND_Y + 18, 1.26, -targetSide * 32);
    } else if (otherTargets.length > 1) {
      const targetSide = actorVis ? (actorVis.isEnemy ? -1 : 1) : 1;
      const spacing = 148;
      otherTargets.forEach((tv, idx) => {
        snapUnit(tv, STAGE_W * 0.5 + targetSide * (140 + idx * spacing), GROUND_Y + 16, 1.18, -targetSide * 26);
      });
    }
  }

  /**
   * Authentic Darkest Dungeon Riposte close-up continuation (melee.times / ranged.times: `lambda: riposte .time 0.6`):
   * Riposte fires seamlessly INSIDE the active close-up without zooming out and back in!
   * Non-participating AoE targets return to formation, while the riposter & attacker stay locked in the duel frame
   * and the camera tilt smoothly sweeps to the riposter's direction.
   */
  _continueRiposteCloseup(riposterVis, targetVis) {
    if (!this.closeupEnabled) return;
    if (!this.closeupActive) {
      this._beginSkillCloseup(riposterVis, targetVis ? [targetVis] : [], true);
      return;
    }

    const nextIds = new Set();
    if (riposterVis) nextIds.add(riposterVis.uid);
    if (targetVis) nextIds.add(targetVis.uid);

    // Return any non-participating AoE units smoothly to their formation positions
    for (const uid of this.spotlightUids) {
      if (!nextIds.has(uid)) {
        const other = this.unitVisuals.get(uid);
        if (other) {
          other.targetX = other.formationX;
          other.targetY = GROUND_Y;
          other.targetScaleMul = 1.0;
        }
      }
    }

    this.outroActive = false;
    this.outroStart = null;
    this.closeupActive = true;
    // Start past the 0.085s snap-in window so camera tilt & unit positions transition continuously without jarring jumps
    this.closeupAge = 0.12;
    this.closeupCrit = false;
    this.closeupIsAttack = true;
    this.closeupDir = riposterVis ? (riposterVis.isEnemy ? 1 : -1) : -1;
    this.spotlightUids = nextIds;
    this.spotlightTargetAlpha = Math.max(this.spotlightTargetAlpha, 0.50);
    this.camTargetZoom = Math.max(this.camZoom, 1.26);
    this.camTargetX = STAGE_W * 0.5;
    this.camTargetY = STAGE_H * 0.53;
    this.camTargetTilt = this.closeupDir * 0.055;

    if (riposterVis) {
      const attackerSide = riposterVis.isEnemy ? 1 : -1;
      riposterVis.targetX = STAGE_W * 0.5 + attackerSide * 218;
      riposterVis.targetY = GROUND_Y + 18;
      riposterVis.targetScaleMul = 1.30;
    }
    if (targetVis && (!riposterVis || targetVis.uid !== riposterVis.uid)) {
      const targetSide = riposterVis ? (riposterVis.isEnemy ? -1 : 1) : (targetVis.isEnemy ? 1 : -1);
      targetVis.targetX = STAGE_W * 0.5 + targetSide * 215;
      targetVis.targetY = GROUND_Y + 18;
      targetVis.targetScaleMul = 1.26;
    }
  }

  resetPlayback() {
    this.playbackId = (this.playbackId || 0) + 1;
    this._resetCamera();
    this.unitVisuals.clear();
    this.activeFx.length = this.poptexts.length = 0;
    this.combatParticles.length = this.groundDecals.length = 0;
    this.shockwaveGhosts.length = this.arenaCritters.length = 0;
    this.debutSpotlight.active = false;
    this.bgBlurTime = this.bgBlurDuration = this.bgBlurAlpha = 0;
    this.introTimer = 0;
    this._introPlayedForMatch = false;
    this.deathblowFreezeTimer = 0;
    this.deathblowHighlightTimer = 0;
    this.deathblowVictimUid = null;
    this.deathblowAttackerUid = null;
    this.deathblowMix = 0;
    this.deathblowBgDim = 0;
    this.caSpikeTimer = 0;
    this.caSpikeDuration = 0;
    this.caSpikeStrength = 0;
    this._pendingTransformBurst = null;
    this._transformStartMs = 0;
    this.skillOutroFx = [];
    this.behindCallouts = [];
    this.barkBubbles = [];
    this.holdActivate = null;
    this._armedParticleTimer = 0;
    this._lastSkillDef = null;
    this.finisherBanner = null;
    this.finisherTableauFrozen = false;
    this._finisherVictimUid = null;
    this.heavyCritImpactTimer = 0;
    this.stressBwMix = 0;
    this.stressBwHolding = false;
    this.bwFadeMix = 0;
    this.bwFadeTarget = 0;
    this._printGrainPattern = this._buildPrintGrainPattern();
    this._edgeErosionPattern = this._buildEdgeErosionPattern();
    this.screenBloodWipe = null; // Full-screen crimson blood splatter hiding hero -> corpse swap
    this.corpseSwapSplats = [];  // Localized expanding blood-splatter bursts directly over unit on corpse swap
    this.blockShieldFx = [];     // Reptilian scale-shield shimmer on BLOCKED hits
    this.dodgeFx = [];           // Crisp phantom afterimage + wind-whoosh speed streaks on MISS/DODGE
    this.shockwaveGhosts = [];   // Expanding backward silhouette shockwaves on CRIT / DEATHBLOW
    this.debutSpotlight = { active: false, age: 0, duration: 4.8 };
    this.arenaCritters = [];     // Occasional scurrying dungeon rats & descending spiders
    this._critterSpawnTimer = 4.0 + Math.random() * 5.0;
    this.lastStandActive = false;
    this.lastStandBlackout = 0;
    this.lastStandBlend = 0;
    this._loneDdUid = null;
    this._loneDdBlend = 0;
    // Feathered black circus theater curtains (0 = closed, 1 = open)
    this.curtainMode = "open";
    this.curtainProgress = 1.0;
    this.curtainHold = 0;
    this.coinflipSpine = this.banner = this.moveBanner = this.latestObs = null;
    this._previewCast = null;
  }

  /**
   * Instant 0ms visual & audio feedback the moment the user clicks a target or self-skill
   * (before the WebSocket roundtrip returns from the Java backend).
   */
  previewSkillCast(actorUid, skillDef, targetUids = []) {
    if (!skillDef) return;
    const actorVis = this.unitVisuals.get(actorUid);
    // Do not jump into a premature skill close-up when the actor has start-of-turn
    // DoTs (Bleed/Blight/Horror/Regen) or a Resolve trait that will tick BEFORE SKILL_USE.
    if (actorVis?.unit && ((actorVis.unit.dots && actorVis.unit.dots.length > 0) || actorVis.unit.trait_id)) {
      this._previewCast = null;
      return;
    }
    const targets = (targetUids || []).map((id) => this.unitVisuals.get(id)).filter(Boolean);
    const isAttack = skillDef.target_team === "enemy";
    this._beginSkillCloseup(actorVis, targets, isAttack);
    const sName = this.lang === "zh" ? skillDef.name_zh : skillDef.name_en;
    const isTransform = !!(skillDef.is_transform || skillDef.id === "transform");
    this.moveBanner = { text: sName, age: 0, life: isTransform ? 1.45 : 1.45 };
    if (actorVis) {
      actorVis.overrideTimer = (isTransform ? 1.35 : 1.05) / this.playbackSpeed;
      actorVis.lungeOffsetX = actorVis.isEnemy ? -52 : 52;
      this._loadUnitAnim(actorVis, skillDef.anim || "combat", false);
      if (this.closeupEnabled) this.camTargetZoom = isTransform ? 1.32 : 1.25;
      if (skillDef.self_move || skillDef.push || skillDef.pull || skillDef.shuffle_target) {
        this._triggerBgMotionBlur(0.62);
      }
      if (isTransform) {
        this._transformStartMs = performance.now();
        // Delay chromatic aberration & shock impact until the morph frame (~0.52s into shortened closeup)
        this._pendingTransformBurst = {
          uid: actorVis.uid,
          timer: 0.52 / this.playbackSpeed,
          fired: false,
        };
      }
      if (skillDef.fx) {
        this._spawnAttachedHeroFx(actorVis.unit.hero_id, skillDef.fx, actorVis.uid, "fxskill", 0);
      }
      this.audio?.playHeroSkill(actorVis.unit.hero_id, skillDef.sfx_hint, skillDef.id);
    }
    this._previewCast = {
      actorUid,
      skillId: skillDef.id,
      targetUids: (targetUids || []).slice(),
      ts: performance.now(),
    };
  }

  async playEvents(events) {
    if (!events || !events.length) return { hadResolveCheck: false, hadHeartAttack: false };
    const playbackId = this.playbackId;
    const wait = (ms) => new Promise((r) => setTimeout(r, ms / this.playbackSpeed));

    const BOUNDARY_TYPES = new Set([
      "MATCH_START",
      "COINFLIP",
      "ROUND_START",
      "TURN_START",
      "SKILL_USE",
      "RIPOSTE",
      "BARK",
      "AFFLICTION_ACT",
      "PASS",
      "STUN_SKIP",
      "TRANSFORM",
      "MATCH_END",
      "SURRENDER",
    ]);
    const KILL_TYPES = new Set([
      "DEATHBLOW",
      "CORPSE_SPAWNED",
      "CORPSE_CLEARED",
      "CORPSE_DESTROYED",
      "CORPSE_DECAYED",
    ]);
    const DEFERRED_TYPES = new Set([
      "RESOLVE_CHECK",
      "HEART_ATTACK",
    ]);

    let hadResolveCheck = false;
    let hadHeartAttack = false;

    // Detect match-ending decisive Deathblow ("胜负手致死"): tag the final DEATHBLOW before MATCH_END
    let lastDbEv = null;
    let matchEndEv = null;
    for (let k = 0; k < events.length; k++) {
      if (events[k].type === "DEATHBLOW") lastDbEv = events[k];
      else if (events[k].type === "MATCH_END") matchEndEv = events[k];
    }
    if (lastDbEv && matchEndEv) {
      lastDbEv._isMatchFinisher = true;
      matchEndEv._afterFinisherDeathblow = true;
    }

    const corpseSpawnUids = new Set(events.filter((ev) => ev.type === "CORPSE_SPAWNED").map((ev) => ev.data?.unit_uid));
    const playKillEvent = (ev) => this._playSingleEvent(ev, corpseSpawnUids.has(ev.data?.unit_uid));

    let i = 0;
    const pendingStressGain = new Set();
    const pendingStressHeal = new Set();
    const pendingDeferred = [];

    while (i < events.length) {
      if (playbackId !== this.playbackId) return { hadResolveCheck, hadHeartAttack };
      const ev = events[i];

      if (BOUNDARY_TYPES.has(ev.type)) {
        // Look ahead for GUARD_INTERCEPT, MOVE, MISS, and DEATHBLOW
        if (ev.type === "SKILL_USE" || ev.type === "RIPOSTE") {
          const redirects = new Map();
          const missedUids = new Set();
          let hasMove = false;
          let deathblowUid = null;
          for (let j = i + 1; j < events.length && !BOUNDARY_TYPES.has(events[j].type); j++) {
            const nxt = events[j];
            if (nxt.type === "GUARD_INTERCEPT" && nxt.data?.protected_uid && nxt.data?.guardian_uid) {
              redirects.set(nxt.data.protected_uid, nxt.data.guardian_uid);
            } else if (nxt.type === "MOVE") {
              hasMove = true;
            } else if (nxt.type === "MISS" && nxt.data?.target_uid) {
              missedUids.add(nxt.data.target_uid);
            } else if (nxt.type === "DEATHBLOW" && nxt.data?.unit_uid) {
              deathblowUid = nxt.data.unit_uid;
            }
          }
          if (redirects.size > 0) ev._guardRedirects = redirects;
          if (missedUids.size > 0) ev._missedUids = missedUids;
          if (hasMove) ev._hasMove = true;
          if (deathblowUid) ev._deathblowUid = deathblowUid;
        }
        await this._playSingleEvent(ev);
        i += 1;
        // Collect ALL resolution events belonging to this action/turn wave up to the next boundary
        // so AoE attacks display ALL 4 damages, ALL 4 stresses, debuffs & halos simultaneously,
        // while RESOLVE_CHECK / HEART_ATTACK are deferred strictly until after the action completes!
        const impactBatch = [];
        const killEvents = [];
        const deferredEvents = [];
        while (i < events.length && !BOUNDARY_TYPES.has(events[i].type)) {
          const cur = events[i];
          if (DEFERRED_TYPES.has(cur.type)) deferredEvents.push(cur);
          else if (KILL_TYPES.has(cur.type)) killEvents.push(cur);
          else impactBatch.push(cur);
          i += 1;
        }
        // If start-of-turn effects (DoT ticks, Horror, Regen, Barks, etc.) occur before SKILL_USE,
        // ensure they play in normal camera view and clear any premature preview so SKILL_USE plays once cleanly.
        if (ev.type === "TURN_START" && (impactBatch.length || killEvents.length || deferredEvents.length)) {
          this._previewCast = null;
          if (this.closeupActive && playbackId === this.playbackId) {
            this._resetCamera();
          }
        }
        let waveStress = null;
        if (impactBatch.length) {
          waveStress = await this._playResolutionBatch(impactBatch, playbackId);
        }
        for (const kev of killEvents) {
          if (playbackId !== this.playbackId) return { hadResolveCheck, hadHeartAttack };
          await playKillEvent(kev);
        }

        // Once the match-ending Deathblow freezes the diorama, skip post-action stress halos /
        // resolve checks / camera resets and proceed straight to MATCH_END -> Results Poster!
        if (this.finisherTableauFrozen) {
          pendingStressGain.clear();
          pendingStressHeal.clear();
          pendingDeferred.length = 0;
          continue;
        }

        if (waveStress) {
          for (const uid of waveStress.gainUids) pendingStressGain.add(uid);
          for (const uid of waveStress.healUids) pendingStressHeal.add(uid);
        }
        if (deferredEvents.length) {
          pendingDeferred.push(...deferredEvents);
        }

        // Authentic DD: if a RIPOSTE immediately follows (lambda: riposte .time 0.6 inside melee.times/ranged.times),
        // stay inside the SAME close-up camera and defer post-action stress halos / resolve checks until after riposte!
        const nextIsRiposte = i < events.length && events[i].type === "RIPOSTE";
        if (nextIsRiposte) {
          await wait(160);
          continue;
        }

        const hasStressHalos = pendingStressGain.size > 0 || pendingStressHeal.size > 0;
        if (hasStressHalos || pendingDeferred.length) {
          // Finish the action animation & return from close-up BEFORE playing post-action stress halos & Affliction!
          if (this.closeupActive) {
            await wait(360);
            if (playbackId === this.playbackId) this._resetCamera();
            await wait(240);
          }
          if (hasStressHalos && playbackId === this.playbackId) {
            await wait(260);
            if (playbackId !== this.playbackId) return { hadResolveCheck, hadHeartAttack };
            this._playPostActionStressHalos(pendingStressGain, pendingStressHeal);
            pendingStressGain.clear();
            pendingStressHeal.clear();
            await wait(340);
          }
          const toRun = pendingDeferred.splice(0, pendingDeferred.length);
          for (const dev of toRun) {
            if (playbackId !== this.playbackId) return { hadResolveCheck, hadHeartAttack };
            if (dev.type === "RESOLVE_CHECK") hadResolveCheck = true;
            if (dev.type === "HEART_ATTACK") hadHeartAttack = true;
            await this._playSingleEvent(dev);
          }
        }
      } else {
        // Standalone events not preceded by a boundary
        const impactBatch = [];
        const killEvents = [];
        const deferredEvents = [];
        while (i < events.length && !BOUNDARY_TYPES.has(events[i].type)) {
          const cur = events[i];
          if (DEFERRED_TYPES.has(cur.type)) deferredEvents.push(cur);
          else if (KILL_TYPES.has(cur.type)) killEvents.push(cur);
          else impactBatch.push(cur);
          i += 1;
        }
        const waveStress = impactBatch.length ? await this._playResolutionBatch(impactBatch, playbackId) : null;
        for (const kev of killEvents) {
          if (playbackId !== this.playbackId) return { hadResolveCheck, hadHeartAttack };
          await playKillEvent(kev);
        }

        // Once the match-ending Deathblow freezes the diorama, skip post-action stress halos /
        // resolve checks / camera resets and proceed straight to MATCH_END -> Results Poster!
        if (this.finisherTableauFrozen) {
          pendingStressGain.clear();
          pendingStressHeal.clear();
          pendingDeferred.length = 0;
          continue;
        }
        if (waveStress && (waveStress.gainUids.size > 0 || waveStress.healUids.size > 0) && playbackId === this.playbackId) {
          this._playPostActionStressHalos(waveStress.gainUids, waveStress.healUids);
          await wait(340);
        }
        for (const dev of deferredEvents) {
          if (playbackId !== this.playbackId) return { hadResolveCheck, hadHeartAttack };
          if (dev.type === "RESOLVE_CHECK") hadResolveCheck = true;
          if (dev.type === "HEART_ATTACK") hadHeartAttack = true;
          await this._playSingleEvent(dev);
        }
      }
    }

    if (this.finisherBanner?.active) {
      // Keep the winning Deathblow close-up frame & B&W tableau intact behind the results modal
      return { hadResolveCheck, hadHeartAttack };
    }
    if (this.closeupActive) {
      await wait(380);
    }
    if (playbackId === this.playbackId) this._resetCamera();
    return { hadResolveCheck, hadHeartAttack };
  }

  /**
   * Plays all resolution events from a single skill (including multi-target AoE hits/misses/heals/statuses)
   * simultaneously so AoE attacks feel unified and punchy just like the original Darkest Dungeon!
   */
  async _playResolutionBatch(batch, playbackId) {
    if (!batch.length || playbackId !== this.playbackId) return;
    const wait = (ms) => new Promise((r) => setTimeout(r, ms / this.playbackSpeed));

    let anyCrit = false;
    let anyHitOrMiss = false;
    let anyDeathsDoor = false;
    let hitAudioCount = 0;
    let critAudioPlayed = false;
    let missAudioPlayed = false;
    let healAudioPlayed = false;
    let stressAudioPlayed = false;
    let statusAudioPlayed = false;
    let moveAudioPlayed = false;
    const stressHaloUnits = new Set();
    const stressHealHaloUnits = new Set();

    // Track per-unit poptext vertical stacking so simultaneous dmg + bleed + stress never overlap!
    const unitPopStack = new Map();
    const nextStackOffset = (uid) => {
      const c = unitPopStack.get(uid) || 0;
      unitPopStack.set(uid, c + 1);
      return c * 34;
    };

    for (const ev of batch) {
      const t = ev.type;
      const d = ev.data || {};

      if (t === "HIT") {
        anyHitOrMiss = true;
        const tv = this.unitVisuals.get(d.target_uid);
        const av = this.unitVisuals.get(d.actor_uid);
        const heroId = d.hero_id || av?.unit?.hero_id || this.lastSkillCtx?.hero_id || "";
        const sfxHint = d.sfx_hint ?? this.lastSkillCtx?.sfx_hint ?? "";
        const skillId = d.skill_id || this.lastSkillCtx?.skill_id || "";
        const isAllyAttacker = av ? !av.isEnemy : (this.latestObs ? d.actor_team === this.latestObs.viewer_team : true);

        if (tv) {
          const chest = this._resolveUnitAnchor(tv, "fxchest");
          const dy = nextStackOffset(tv.uid);
          tv.hitFlash = 0.34;
          tv.lungeOffsetX = tv.isEnemy ? 50 : -50;
          if (!tv.unit.is_corpse) {
            tv.overrideTimer = 0.68 / this.playbackSpeed;
            this._loadUnitAnim(tv, "defend", false);
          }

          // Play punchy impact audio (cap to 2 weapon hits + 1 crit sting per AoE wave!)
          const playCritNow = !!d.crit && !critAudioPlayed;
          if (hitAudioCount < 2 || playCritNow) {
            this.audio?.playSkillHit(heroId, sfxHint, skillId, playCritNow, isAllyAttacker, !!d.marked);
            hitAudioCount += 1;
            if (playCritNow) critAudioPlayed = true;
          }

          if (d.hp !== undefined && d.hp !== null) {
            if (d.hp !== tv.liveHp) tv.hpBufferHold = 0.24;
            tv.liveHp = d.hp;
          }

          if (d.dmg > 0) {
            this._spawnAttachedGlobalFx("blood_splatter", tv.uid, "fxchest", 0, 0.88);
            this._kickUpDust(tv.x, d.crit ? 1.45 : 0.9);
            if (this.vfx.combatParticles) {
              this._addUnitBloodstain(tv, d.dmg, !!d.crit);
              this._spawnImpactSplatter(av, tv, d.dmg, !!d.crit);
            }
            if (d.crit) {
              anyCrit = true;
              this.closeupCrit = true;
              this.hitStopTimer = Math.max(this.hitStopTimer, 0.068);
              this._triggerShake(0.42, 22);
              this._triggerFlash("rgba(235, 70, 20, 0.36)");
              if (this.vfx.combatParticles) {
                this._spawnShockwaveGhost(av, tv, false);
              }
              if (d.dmg > 30) {
                // High-contrast black-and-red-on-white impact frame + radial chromatic aberration!
                this.heavyCritImpactTimer = Math.max(this.heavyCritImpactTimer, 0.22);
                this.hitStopTimer = Math.max(this.hitStopTimer, 0.15);
                this._triggerCaSpike(0.145, 0.36);
              }
              if (this.closeupEnabled) {
                // Iconic DD CRIT zoom punch!
                this.camZoom = Math.max(this.camZoom, 1.26);
                this.camTargetZoom = 1.35;
                this.spotlightTargetAlpha = 0.62;
                this.camTilt *= 1.5;
                this.camTargetTilt *= 1.65;
              }
              this._spawnPoptext(
                this.lang === "zh" ? `暴击！ ${d.dmg}` : `CRIT! ${d.dmg}`,
                chest.x,
                chest.y - 88 - dy,
                "#ffcf48",
                "#5c0000",
                46,
                1.4,
                null
              );
            } else {
              this.hitStopTimer = Math.max(this.hitStopTimer, 0.025);
              this._triggerShake(0.18, 9);
              this._spawnPoptext(`${d.dmg}`, chest.x, chest.y - 72 - dy, "#ff4d3d", "#2a0000", 38, 1.18, null);
            }
          }
        }
      } else if (t === "MISS") {
        anyHitOrMiss = true;
        const tv = this.unitVisuals.get(d.target_uid);
        const av = this.unitVisuals.get(d.actor_uid);
        if (!missAudioPlayed) {
          const heroId = d.hero_id || av?.unit?.hero_id || this.lastSkillCtx?.hero_id || "";
          this.audio?.playSkillMiss(heroId, d.sfx_hint ?? this.lastSkillCtx?.sfx_hint ?? "", d.skill_id || this.lastSkillCtx?.skill_id || "");
          missAudioPlayed = true;
        }
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          const dir = tv.isEnemy ? 1 : -1;
          const prevX = tv.x + tv.lungeOffsetX;
          tv.lungeOffsetX = dir * 54;
          // Authentic DD: Dodge uses the defend pose + crisp evasion afterimage & wind-whoosh speed lines (no hit FX/blood!)
          if (!tv.unit.is_corpse) {
            tv.overrideTimer = 0.68 / this.playbackSpeed;
            this._loadUnitAnim(tv, "defend", false);
          }
          this.dodgeFx.push({ uid: tv.uid, startX: prevX, startY: tv.y, dir, age: 0, life: 0.48 });
          this._kickUpDust(tv.x, 0.75);
          this._spawnPoptext(this.lang === "zh" ? "闪避！" : "DODGE!", head.x, head.y - 25 - dy, "#d4dce6", "#111", 34, 1.15);
        }
      } else if (t === "BLOCKED") {
        anyHitOrMiss = true;
        const tv = this.unitVisuals.get(d.target_uid);
        const av = this.lastSkillCtx?.actor_uid ? this.unitVisuals.get(this.lastSkillCtx.actor_uid) : null;
        if (!statusAudioPlayed) {
          this.audio?.playStatus("block");
          statusAudioPlayed = true;
        }
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          // Blocked attacks still play the impact recoil animation + scaly Aegis shimmer & metallic shard particles!
          tv.lungeOffsetX = tv.isEnemy ? 34 : -34;
          if (!tv.unit.is_corpse) {
            tv.overrideTimer = 0.62 / this.playbackSpeed;
            this._loadUnitAnim(tv, "defend", false);
          }
          this.blockShieldFx.push({ uid: tv.uid, age: 0, life: 0.58 });
          if (this.vfx.combatParticles) {
            this._spawnBlockParticles(av, tv);
          }
          this._spawnPoptext(this.lang === "zh" ? "格挡！" : "BLOCKED!", head.x, head.y - 25 - dy, "#8fd6ff", "#092538", 34, 1.2, "pop_block");
          this._spawnBehindUnitCallout(tv, "BLOCK!", "block");
        }
      } else if (t === "HEAL") {
        const tv = this.unitVisuals.get(d.unit_uid);
        if (tv) {
          if (d.hp !== undefined && d.hp !== null) {
            if (d.hp !== tv.liveHp) tv.hpBufferHold = 0.22;
            tv.liveHp = d.hp;
          }
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          if (!healAudioPlayed) {
            this.audio?.playHeal(!tv.isEnemy, !!d.crit);
            healAudioPlayed = true;
          }
          this._spawnPoptext(`+${d.amount}`, head.x, head.y - 20 - dy, "#5cf282", "#063612", 36, 1.2);
        }
      } else if (t === "STRESS") {
        const tv = this.unitVisuals.get(d.unit_uid);
        if (tv) {
          if (d.stress !== undefined && d.stress !== null) {
            tv.liveStress = d.stress;
          }
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          if (!stressAudioPlayed) {
            this.audio?.playStress();
            stressAudioPlayed = true;
          }
          // Queue stress gain halo to display cleanly AFTER the action finishes!
          if ((d.amount || 0) > 0) {
            stressHaloUnits.add(tv.uid);
          }
          this._spawnPoptext(`+${d.amount}`, head.x, head.y - 50 - dy, "#e8e8e8", "#000000", 30, 1.22, "tray_horror");
        }
      } else if (t === "STRESS_HEAL") {
        const tv = this.unitVisuals.get(d.unit_uid);
        if (tv && d.amount > 0) {
          if (d.stress !== undefined && d.stress !== null) {
            tv.liveStress = d.stress;
          }
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          this.audio?.playStressHeal();
          // Queue stress relief halo to display cleanly AFTER the action finishes!
          stressHealHaloUnits.add(tv.uid);
          this._spawnPoptext(`-${d.amount}`, head.x, head.y - 50 - dy, "#9cf0ff", "#082936", 30, 1.18, "tray_virtued");
        }
      } else if (t === "DOT_TICK") {
        const tv = this.unitVisuals.get(d.unit_uid);
        if (tv) {
          if (d.hp !== undefined && d.hp !== null) {
            if (d.hp !== tv.liveHp) tv.hpBufferHold = 0.24;
            tv.liveHp = d.hp;
          }
          const chest = this._resolveUnitAnchor(tv, "fxchest");
          const dy = nextStackOffset(tv.uid);
          const isBleed = d.kind === "bleed";
          const col = isBleed ? "#d91e2b" : "#80e038";
          const lbl = d.no_deathblow
            ? (this.lang === "zh" ? "持续伤害(无致死)" : "DoT (No Deathblow)")
            : `-${d.amount}`;
          this._spawnPoptext(lbl, chest.x, chest.y - 55 - dy, col, "#140404", 28, 1.1, isBleed ? "pop_bleed" : "pop_poison");
          if (this.vfx.combatParticles && (d.amount || 0) > 0) {
            if (isBleed) this._addUnitBloodstain(tv, d.amount, false);
            this._spawnDotBurst(tv, isBleed ? "bleed" : "blight", Math.min(10, 4 + Math.floor((d.amount || 1) * 0.8)));
          }
        }
      } else if (t === "MOVE") {
        this._triggerBgMotionBlur(0.56);
        if (!moveAudioPlayed) {
          this.audio?.playMove();
          moveAudioPlayed = true;
        }
      } else if (t === "DEBUFF_APPLIED") {
        const tv = this.unitVisuals.get(d.unit_uid);
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          this._spawnPoptext(this.lang === "zh" ? "减益！" : "DEBUFF!", head.x, head.y - 56 - dy, "#f09048", "#240c04", 24, 1.1, "pop_debuff");
        }
      } else if (t === "BUFF_APPLIED") {
        const tv = this.unitVisuals.get(d.unit_uid);
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          this._spawnPoptext(this.lang === "zh" ? "增益！" : "BUFF!", head.x, head.y - 56 - dy, "#7ed8ff", "#071c28", 24, 1.1, "pop_buff");
        }
      } else if (t === "STATUS_APPLIED") {
        const tv = this.unitVisuals.get(d.unit_uid);
        if (!statusAudioPlayed) {
          this.audio?.playStatus(d.status);
          statusAudioPlayed = true;
        }
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          const map = {
            stun: [this.lang === "zh" ? "眩晕！" : "STUNNED!", "#ffe066", "tray_stun"],
            daze: [this.lang === "zh" ? "晕眩！" : "DAZED!", "#f0cf5a", "pop_daze"],
            bleed: [this.lang === "zh" ? `流血 ${d.amount}/回` : `BLEED ${d.amount}`, "#e63946", "pop_bleed"],
            blight: [this.lang === "zh" ? `腐蚀 ${d.amount}/回` : `BLIGHT ${d.amount}`, "#8ce038", "pop_poison"],
            mark: [this.lang === "zh" ? "标记！" : "MARKED!", "#ff5959", "pop_tagged"],
            stealth: [this.lang === "zh" ? "潜行" : "STEALTH", "#c299ff", "tray_stealth"],
            riposte: [this.lang === "zh" ? "反击姿态" : "RIPOSTE", "#ffd480", "pop_riposte"],
            aegis: [this.lang === "zh" ? `格挡 +${d.amount}` : `BLOCK +${d.amount}`, "#70d6ff", "pop_block"],
            regen: [this.lang === "zh" ? `再生 +${d.amount}` : `REGEN +${d.amount}`, "#70f59b", "pop_regen"],
          };
          const spec = map[d.status];
          if (spec) this._spawnPoptext(spec[0], head.x, head.y - 60 - dy, spec[1], "#120a04", 26, 1.2, spec[2]);
          if (d.status === "stun") {
            this._spawnAttachedGlobalFx("halo", tv.uid, "fxhead", -24, 0.9, "stunned");
            this._spawnBehindUnitCallout(tv, "STUN!", "stun");
          }
          if (d.status === "mark") {
            this._spawnBehindUnitCallout(tv, "MARKED!", "marked");
          }
          if (d.status === "daze") this._spawnAttachedGlobalFx("halo", tv.uid, "fxhead", -24, 0.9, "dazed");
        }
      } else if (t === "GUARD_SET") {
        const tv = this.unitVisuals.get(d.protected_uid);
        this.audio?.playStatus("guard");
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          this._spawnPoptext(this.lang === "zh" ? "守护！" : "GUARDED!", head.x, head.y - 52 - dy, "#80d4ff", "#092030", 26, 1.15, "pop_guard");
        }
      } else if (t === "GUARD_BROKEN") {
        const tv = this.unitVisuals.get(d.guardian_uid);
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          this._spawnPoptext(this.lang === "zh" ? "破除守护！" : "GUARD BROKEN!", head.x, head.y - 52 - dy, "#ff9966", "#2a0c04", 26, 1.15, "pop_guard_break");
        }
      } else if (t === "RESIST") {
        const tv = this.unitVisuals.get(d.unit_uid);
        if (!statusAudioPlayed) {
          this.audio?.playStatus("resist");
          statusAudioPlayed = true;
        }
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          const iconMap = {
            bleed: "pop_bleed_resist",
            blight: "pop_poison_resist",
            stun: "pop_stun_resist",
            daze: "pop_daze_resist",
            move: "pop_move_resist",
            debuff: "pop_debuff",
          };
          const lbl = d.kind === "daze"
            ? (this.lang === "zh" ? "抵抗晕眩" : "DAZE RESIST")
            : (this.lang === "zh" ? "抵抗" : "RESIST");
          this._spawnPoptext(lbl, head.x, head.y - 55 - dy, "#d4b483", "#1b1109", 24, 1.05, iconMap[d.kind] || null);
        }
      } else if (t === "DEATHS_DOOR") {
        anyDeathsDoor = true;
        const tv = this.unitVisuals.get(d.unit_uid);
        this.audio?.playDeathsDoor();
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          this._triggerShake(0.30, 14);
          this._triggerFlash("rgba(150, 0, 0, 0.36)");
          this._spawnPoptext(this.lang === "zh" ? "濒临死门！" : "DEATH'S DOOR!", head.x, head.y - 62 - dy, "#ff2a2a", "#000", 36, 1.45, "tray_deathsdoor");
        }
      } else if (t === "DEATHS_DOOR_RESIST") {
        const tv = this.unitVisuals.get(d.unit_uid);
        this.audio?.playStatus("resist");
        if (tv) {
          const head = this._resolveUnitAnchor(tv, "fxhead");
          const dy = nextStackOffset(tv.uid);
          this._spawnPoptext(this.lang === "zh" ? "抵抗死门！" : "DEATH'S DOOR!", head.x, head.y - 55 - dy, "#f5d77a", "#3d0000", 34, 1.3, "pop_death_avoided");
        }
      }
    }

    // One unified impact beat for the whole AoE / single-target wave!
    const beatMs = anyCrit ? 480 : anyDeathsDoor ? 420 : anyHitOrMiss ? 330 : 220;
    await wait(beatMs);
    return { gainUids: stressHaloUnits, healUids: stressHealHaloUnits };
  }

  _playPostActionStressHalos(gainUids, healUids) {
    for (const uid of gainUids) {
      const tv = this.unitVisuals.get(uid);
      if (!tv || !tv.unit.alive || tv.unit.is_corpse) continue;
      this._spawnAttachedGlobalFx("halo", uid, "fxhead", -24, 0.94, "afflicted");
      this._spawnAttachedGlobalFx("stress_cloud", uid, "fxhead", -16, 0.74, "stress_cloud");
    }
    for (const uid of healUids) {
      const tv = this.unitVisuals.get(uid);
      if (!tv || !tv.unit.alive || tv.unit.is_corpse) continue;
      this._spawnAttachedGlobalFx("halo", uid, "fxhead", -24, 0.94, "heroic");
    }
  }

  async _playSingleEvent(ev, willSpawnCorpse = false) {
    const playbackId = this.playbackId;
    const t = ev.type;
    const d = ev.data || {};
    const wait = (ms) => new Promise((r) => setTimeout(r, ms / this.playbackSpeed));

    if (t === "MATCH_START") {
      if (!this._introPlayedForMatch) {
        this._startBattleIntro();
      }
      return;
    }

    if (t === "COINFLIP") {
      // Let the opening curtains & 3-spotlight debut ceremony finish completely,
      // then hold an extra beat in normal combat lighting before revealing the coin flip!
      while (this.curtainMode === "opening" || this.debutSpotlight.active) {
        if (playbackId !== this.playbackId) return;
        await new Promise((r) => setTimeout(r, 50));
      }
      if (playbackId !== this.playbackId) return;
      await new Promise((r) => setTimeout(r, 1100));
      if (playbackId !== this.playbackId) return;
      const cf = await this.spineCache.createGlobalFx("coinflip");
      if (playbackId !== this.playbackId) return;
      const isMe = this.latestObs && d.winner === this.latestObs.viewer_team;
      if (cf) {
        cf.setAnimation(isMe ? "coinflip_first" : "coinflip_second", false);
        this.coinflipSpine = cf;
        this.coinflipTimer = Math.max(2.2, cf.duration);
      }
      this.coinflipWinnerText =
        this.lang === "zh"
          ? isMe ? "掷币胜利 — 你方先攻！" : "掷币落败 — 敌方先攻！"
          : isMe ? "COIN FLIP WON — YOUR FIRST TURN!" : "COIN FLIP LOST — OPPONENT ACTS FIRST!";
      this.audio?.playCoinflip();
      await wait(1650);
      return;
    }

    if (t === "ROUND_START") {
      const firstMe = this.latestObs && d.first_team === this.latestObs.viewer_team;
      this.banner = {
        title: this.lang === "zh" ? `第 ${d.round} 回合` : `ROUND ${d.round}`,
        subtitle:
          this.lang === "zh"
            ? firstMe ? "你方先手" : "敌方先手"
            : firstMe ? "YOUR INITIATIVE" : "ENEMY INITIATIVE",
        color: "#e8c47a",
        age: 0,
        life: 1.15,
      };
      this.audio?.playRoundStart();
      await wait(360);
      return;
    }

    if (t === "SKILL_USE") {
      const actorVis = this.unitVisuals.get(d.actor_uid);
      const redirects = ev._guardRedirects;
      const rawTargetUids = d.target_uids || [];
      const actualTargetUids = redirects
        ? rawTargetUids.map((id) => redirects.get(id) || id)
        : rawTargetUids;
      const seenTargets = new Set();
      const targets = [];
      for (const id of actualTargetUids) {
        if (seenTargets.has(id)) continue;
        seenTargets.add(id);
        const tv = this.unitVisuals.get(id);
        if (tv) targets.push(tv);
      }
      this.lastSkillCtx = { hero_id: d.hero_id, sfx_hint: d.sfx_hint, skill_id: d.skill_id, actor_uid: d.actor_uid };

      // Check if previewSkillCast() already started this exact cast 0-800ms ago so we don't double-play audio/FX!
      const preview = this._previewCast;
      const alreadyPreviewed =
        preview &&
        preview.actorUid === d.actor_uid &&
        preview.skillId === d.skill_id &&
        performance.now() - preview.ts < 800;
      const samePreviewTargets =
        alreadyPreviewed &&
        Array.isArray(preview.targetUids) &&
        preview.targetUids.length === actualTargetUids.length &&
        preview.targetUids.every((uid, idx) => uid === actualTargetUids[idx]);
      this._previewCast = null;

      if (!(alreadyPreviewed && this.closeupActive && samePreviewTargets)) {
        this._beginSkillCloseup(actorVis, targets, d.is_attack !== false);
      }

      // Authentic Darkest Dungeon Move Name Banner (overlays/movename_frame.png)
      const isTransform = d.skill_id === "transform" || !!d.is_transform;
      this._lastSkillCast = {
        actorUid: d.actor_uid,
        targetUids: actualTargetUids.slice(),
        skillDef: d,
        heroId: d.hero_id || actorVis?.unit?.hero_id || "",
      };
      const sName = this.lang === "zh" ? d.name_zh : d.name_en;
      this.moveBanner = { text: sName, age: 0, life: isTransform ? 1.45 : 1.4 };

      if (ev._hasMove || d.self_move || d.push || d.pull) {
        this._triggerBgMotionBlur(0.62);
      }
      if (isTransform && !alreadyPreviewed) {
        this._transformStartMs = performance.now();
        // Delay chromatic aberration & shock impact until the morph moment in the shortened closeup
        this._pendingTransformBurst = {
          uid: actorVis?.uid || d.actor_uid,
          timer: 0.52 / this.playbackSpeed,
          fired: false,
        };
      }
      if (ev._deathblowUid) {
        const dbVictim = this.unitVisuals.get(ev._deathblowUid);
        this._beginDeathblowImpactFrame(actorVis, dbVictim);
      }

      // ZERO pre-cast dead delay! Animation, FX, and Sound trigger instantaneously!
      if (actorVis && !alreadyPreviewed) {
        this.audio?.playHeroSkill(d.hero_id, d.sfx_hint, d.skill_id);
        actorVis.overrideTimer = (isTransform ? 1.35 : 1.0) / this.playbackSpeed;
        actorVis.lungeOffsetX = actorVis.isEnemy ? -52 : 52;
        this._loadUnitAnim(actorVis, d.anim || "combat", false);
        if (this.closeupEnabled) this.camTargetZoom = isTransform ? 1.32 : 1.25;
        if (d.fx) {
          this._spawnAttachedHeroFx(d.hero_id, d.fx, actorVis.uid, "fxskill", 0);
        }
      }

      // Target Skill FX: attached to target's exact Spine bone (skip targets that dodged!)
      if (d.targfx) {
        const anchor = d.target_anchor === "head" ? "fxhead" : d.target_anchor === "chest" ? "fxchest" : "feet";
        for (const tv of targets) {
          if (ev._missedUids && ev._missedUids.has(tv.uid)) continue;
          if (d.targfx === "mark_target") {
            this._spawnAttachedGlobalFx(d.targfx, tv.uid, "fxhead", -30, 0.9);
          } else {
            this._spawnAttachedHeroFx(d.hero_id, d.targfx, tv.uid, anchor, 0);
          }
        }
      }
      // Instant impact on player click (0ms wait when already previewed, minimal 45ms for AI turns)!
      if (!alreadyPreviewed) await wait(45);
      return;
    }

    if (t === "RIPOSTE") {
      const vis = this.unitVisuals.get(d.actor_uid);
      const tv = this.unitVisuals.get(d.target_uid);
      this.lastSkillCtx = { hero_id: d.hero_id || vis?.unit?.hero_id || "", sfx_hint: "", skill_id: "riposte", actor_uid: d.actor_uid };
      if (vis) {
        this._continueRiposteCloseup(vis, tv);
        if (ev._deathblowUid) {
          this._beginDeathblowImpactFrame(vis, this.unitVisuals.get(ev._deathblowUid) || tv);
        }
        this.moveBanner = { text: this.lang === "zh" ? "反击！" : "RIPOSTE!", age: 0, life: 1.0 };
        this._spawnBehindUnitCallout(vis, "RIPOSTE!", "riposte");
        this.audio?.playStatus("riposte");
        vis.lungeOffsetX = vis.isEnemy ? -55 : 55;
        vis.overrideTimer = 0.85 / this.playbackSpeed;
        const riposteArt = {
          highwayman: { anim: "attack_slice", fx: "opened_vein" },
          man_at_arms: { anim: "attack_shield", fx: "riposte" },
          abomination: { anim: "attack_barf", fx: null },
        };
        const art = riposteArt[vis.unit.hero_id] || { anim: "attack_slice", fx: null };
        this._loadUnitAnim(vis, art.anim, false);
        if (art.fx) {
          this._spawnAttachedHeroFx(vis.unit.hero_id, art.fx, vis.uid, "fxskill", 0);
        }
      }
      await wait(45);
      return;
    }

    if (t === "BARK") {
      const tv = this.unitVisuals.get(d.unit_uid);
      const txt = this.lang === "zh" ? (d.text_zh || d.text_en) : (d.text_en || d.text_zh);
      if (tv && txt) {
        this._spawnBarkBubble(tv, txt, !!d.is_afflicted);
        if (d.act_kind && d.act_kind !== "reactive_stress") {
          await wait(320);
        }
      }
      return;
    }

    if (t === "AFFLICTION_ACT") {
      const av = this.unitVisuals.get(d.actor_uid);
      const tv = this.unitVisuals.get(d.target_uid);
      if (d.kind === "attack_ally" && av && tv) {
        const allyAtkAnim = {
          crusader: "attack_sword",
          highwayman: "attack_slice",
          man_at_arms: "attack_mace",
          hellion: "attack_melee",
          leper: "attack_chop",
          flagellant: "attack_punish",
          bounty_hunter: "attack_melee",
          houndmaster: "attack_melee",
          abomination: av.unit.is_beast ? "attack_rake" : "attack_melee",
          grave_robber: "attack_lunge",
          jester: "attack_slice",
          occultist: "attack_stab",
          plague_doctor: "attack_dagger",
          vestal: "attack_mace",
          arbalest: "attack_crossbow",
          musketeer: "attack_pistol",
          antiquarian: "attack_dagger",
          shieldbreaker: "attack_pierce",
        }[av.unit.hero_id] || "combat";
        av.overrideTimer = 0.72 / this.playbackSpeed;
        av.lungeOffsetX = (tv.x >= av.x ? 1 : -1) * 42;
        this._loadUnitAnim(av, allyAtkAnim, false);
        tv.overrideTimer = 0.68 / this.playbackSpeed;
        this._loadUnitAnim(tv, "defend", false);
        this.audio?.playHeroSkill(av.unit.hero_id, "", "affliction_ally");
        await wait(140);
      } else if (d.kind === "attack_self" && av) {
        av.overrideTimer = 0.68 / this.playbackSpeed;
        this._loadUnitAnim(av, "defend", false);
        await wait(120);
      }
      return;
    }

    if (t === "MOVE") {
      this._triggerBgMotionBlur(0.56);
      this.audio?.playMove();
      return;
    }

    if (t === "PASS") {
      this.audio?.playPass();
      return;
    }

    if (t === "STUN_SKIP") {
      const tv = this.unitVisuals.get(d.actor_uid);
      this.audio?.playPass();
      if (tv) {
        const head = this._resolveUnitAnchor(tv, "fxhead");
        this._spawnPoptext(this.lang === "zh" ? "眩晕跳过！" : "STUNNED!", head.x, head.y - 50, "#ffe066", "#2b1c00", 32, 1.2, "tray_stun");
      }
      await wait(420);
      return;
    }

    if (t === "RESOLVE_CHECK") {
      const tv = this.unitVisuals.get(d.unit_uid);
      if (tv && this.closeupEnabled) {
        this._beginSkillCloseup(tv, [tv], false);
      }
      const title = this.lang === "zh" ? d.name_zh : d.name_en;
      const bark = this.lang === "zh" ? d.bark_zh : d.bark_en;
      this.banner = {
        title: title.toUpperCase(),
        subtitle: bark,
        color: d.is_virtue ? "#ffe478" : "#ff4040",
        age: 0,
        life: 2.0,
      };
      this._triggerShake(0.4, 15);
      this._triggerFlash(d.is_virtue ? "rgba(255, 220, 120, 0.35)" : "rgba(180, 0, 0, 0.38)");
      if (!d.is_virtue) {
        // Affliction close-up: keep full color at start and smoothly transition into B&W + CA during the anim,
        // then recover back to full color over 2.5s after the animation finishes!
        this.stressBwHolding = true;
        this._triggerCaSpike(0.115, 1.35);
      }
      this.audio?.playResolveCheck(!!d.is_virtue);
      if (tv) {
        tv.overrideTimer = 1.5 / this.playbackSpeed;
        this._loadUnitAnim(tv, d.is_virtue ? "heroic" : "afflicted", false);
        this._spawnAttachedGlobalFx("halo", tv.uid, "fxhead", -55, 1.0, d.is_virtue ? "heroic" : "afflicted");
      }
      await wait(1100);
      if (!d.is_virtue) {
        this.stressBwHolding = false;
      }
      return;
    }

    if (t === "HEART_ATTACK") {
      const tv = this.unitVisuals.get(d.unit_uid);
      if (tv && this.closeupEnabled) {
        this._beginSkillCloseup(tv, [tv], false);
      }
      this._triggerShake(0.48, 20);
      this._triggerFlash("rgba(200, 0, 0, 0.45)");
      // Heart Attack close-up: plunge screen into B&W + chromatic aberration, then recover over 2.5s after anim
      this.stressBwMix = 1.0;
      this.stressBwHolding = true;
      this._triggerCaSpike(0.13, 1.15);
      this.audio?.playHeartAttack();
      if (tv) {
        if (tv.liveHp > 0) {
          tv.hpBufferHold = 0.28;
          tv.liveHp = 0;
        }
        tv.liveStress = d.at_deaths_door ? 200 : 170;
        const head = this._resolveUnitAnchor(tv, "fxhead");
        this._spawnPoptext(
          this.lang === "zh" ? "心脏骤停！" : "HEART ATTACK!",
          head.x,
          head.y - 72,
          "#ff2424",
          "#000000",
          44,
          1.6,
          "tray_deathsdoor"
        );
        // 200-stress Heart Attack MUST play hurt/defend recoil pose, NEVER the affliction animation!
        tv.overrideTimer = 1.1 / this.playbackSpeed;
        this._loadUnitAnim(tv, "defend", false);
      }
      await wait(900);
      this.stressBwHolding = false;
      return;
    }

    if (t === "TRANSFORM") {
      const av = this.unitVisuals.get(d.actor_uid || d.unit_uid);
      if (av) {
        if (typeof d.is_beast === "boolean") {
          av.unit.is_beast = d.is_beast;
        }
        av.overrideTimer = Math.max(av.overrideTimer || 0, 1.25 / this.playbackSpeed);
      }
      // If transform wasn't already scheduled by SKILL_USE/preview, schedule delayed climax burst
      if (!this._pendingTransformBurst) {
        this._transformStartMs = performance.now();
        this._pendingTransformBurst = {
          uid: av?.uid || d.actor_uid || d.unit_uid,
          timer: 0.52 / this.playbackSpeed,
          fired: false,
        };
      }
      // Hold the close-up just long enough for the shortened transform climax, then transition cleanly to new form
      const elapsed = this._transformStartMs > 0 ? (performance.now() - this._transformStartMs) * this.playbackSpeed : 0;
      const holdMs = Math.max(250, 1150 - elapsed);
      await wait(holdMs);
      return;
    }

    if (t === "DEATHBLOW") {
      // Extended Dramatic Deathblow Execution:
      // 1) Plunge arena stands into shadow, stark high-contrast B&W + vivid Crimson freeze
      // 2) Highlight the struck victim + erupt massive highlighted scarlet blood burst that lingers & slowly fades
      // 3) Gradual dramatic cut back to color with crimson skull FX, heavy shake & DEATHBLOW! poptext
      const tv = this.unitVisuals.get(d.unit_uid);
      const av = this.lastSkillCtx?.actor_uid ? this.unitVisuals.get(this.lastSkillCtx.actor_uid) : null;
      if (tv && this.closeupEnabled) {
        if (!this.closeupActive) {
          this._beginSkillCloseup(av || tv, [tv], true);
        } else {
          this.spotlightUids.clear();
          if (av) this.spotlightUids.add(av.uid);
          this.spotlightUids.add(tv.uid);
        }
        this.spotlightAlpha = 0.74;
        this.spotlightTargetAlpha = 0.76;
        this.camZoom = Math.max(this.camZoom, 1.32);
        this.camTargetZoom = 1.40;
      }
      this.audio?.playDeathblow(tv ? !tv.isEnemy : false);
      if (tv) {
        tv.overrideTimer = 1.85 / this.playbackSpeed;
        this._loadUnitAnim(tv, "defend", false);
        this.deathblowVictimUid = tv.uid;
        if (av) this.deathblowAttackerUid = av.uid;
        this.deathblowHighlightTimer = 1.85;
        // Erupt crimson Deathblow mist with white-hot droplets and a directional back-spray burst!
        if (this.vfx.combatParticles) {
          this._addUnitBloodstain(tv, Math.max(25, tv.unit.max_hp || 40), true);
          this._spawnDeathblowBloodBurst(av, tv);
          this._spawnShockwaveGhost(av, tv, true);
        }
      }

      // Extended extreme radial CA + 3-Tone Impact Frame (Red bg/others, Black attacker, White victim/FX/highlights)!
      this.hitStopTimer = Math.max(this.hitStopTimer, 0.42);
      this.deathblowFreezeTimer = Math.max(this.deathblowFreezeTimer, 0.58);
      this.deathblowHighlightTimer = Math.max(this.deathblowHighlightTimer, 1.85);
      this.deathblowMix = 1.0;
      this.deathblowBgDim = 0.88;
      this._triggerCaSpike(0.17, 1.45);
      await wait(520);
      if (playbackId !== this.playbackId) return;

      // Erupt crimson skull & DEATHBLOW! poptext, then splatter screen blood to hide Hero -> Corpse transition!
      this.deathblowFreezeTimer = 0;
      this._triggerShake(0.68, 25);
      this._triggerFlash("rgba(205, 10, 12, 0.45)");
      if (tv) {
        this._kickUpDust(tv.x, 1.85);
        this._spawnAttachedGlobalFx("death_medium", tv.uid, "fxchest", 0, 1.32, "death");
        const head = this._resolveUnitAnchor(tv, "fxhead");
        this._spawnPoptext(
          this.lang === "zh" ? "致命一击！" : "DEATHBLOW!",
          head.x,
          head.y - 76,
          "#ff2626",
          "#000000",
          52,
          2.2,
          null
        );
      }
      if (ev._isMatchFinisher) {
        // Match-ending decisive Deathblow:
        // Capture the peak impact moment (~280ms after impact release) while blood spray, hit/skill FX,
        // and both heroes' strike/recoil poses are still blazing — then FREEZE the entire diorama!
        this._finisherVictimUid = d.unit_uid;
        if (tv) tv.overrideTimer = 999;
        if (av) av.overrideTimer = 999;
        await wait(280);
        if (playbackId !== this.playbackId) return;

        this.finisherTableauFrozen = true;
        this.deathblowHighlightTimer = Math.min(this.deathblowHighlightTimer, 0.52);
        this.spotlightAlpha = 0.78;
        this.spotlightTargetAlpha = 0.78;
        if (tv) {
          tv.alpha = 1.0;
          tv.deathDissolve = -1;
        }
        // Fade from intense Deathblow palette back to normal colors (darkened background)
        await wait(560);
        if (playbackId !== this.playbackId) return;
        this.finisherBanner = {
          active: true,
          age: 0,
          text: "DEATH BLOW!",
        };
        this._triggerShake(0.26, 10);
        return;
      }

      await wait(680);
      if (playbackId !== this.playbackId) return;

      // A real corpse swap owns its wipe. Deaths without a corpse hide the outgoing hero here.
      if (tv && !willSpawnCorpse) {
        if (d.crit || d.is_crit || d.corpse_prevented || d.no_corpse || this.closeupCrit) {
          this._spawnBloodMistCloud(tv.x, tv.y - 135 * HERO_SCALE, (tv.scaleMul || 1.0) * 1.18);
          tv.deathDissolve = 0.01;
        }
        await this._playScreenBloodWipe(() => {
          tv.deathDissolve = 1.0;
          tv.alpha = 0;
        });
      }
      return;
    }

    if (t === "CORPSE_SPAWNED") {
      // Do not replace the winning Deathblow victim with a corpse while the finisher diorama is frozen!
      if (this.finisherTableauFrozen || (this._finisherVictimUid && d.unit_uid === this._finisherVictimUid)) {
        return;
      }
      // Real Darkest Dungeon corpse arrival: dark smoke & dust cloud (fx/death_corpse_medium)
      // + hero's unique dead skeleton (crusader.sprite.dead.skel -> helmet/sword in dirt)!
      const tv = this.unitVisuals.get(d.unit_uid);
      if (!tv) return;
      const { hero_id: heroId, variant } = tv.unit;
      // Keep the defeated pose until the replacement rig is ready; never reveal an async asset swap.
      tv.overrideTimer = Infinity;
      const corpse = this.spineCache.createHeroAnimSync(heroId, "dead", variant)
        ?? await this.spineCache.createHeroAnim(heroId, "dead", variant);
      if (playbackId !== this.playbackId) return;
      if (corpse) corpse.setAnimation("dead", true);
      await this._playScreenBloodWipe(() => {
        tv.spine = corpse;
        tv.animName = corpse ? "dead" : "";
        tv.loadingAnim = null;
        tv.unit = { ...tv.unit, is_corpse: true };
        tv.deathDissolve = -1;
        tv.alpha = 1.0;
        tv.overrideTimer = 0;
        tv.haloAnim = "";
        this._spawnBloodMistCloud(tv.x, tv.y - 125 * HERO_SCALE, (tv.scaleMul || 1.0) * 0.85);
        this._spawnAttachedGlobalFx("death_corpse_medium", tv.uid, "fxchest", 20, 1.05, "death");
      });
      return;
    }

    if (t === "CORPSE_CLEARED" || t === "CORPSE_DESTROYED" || t === "CORPSE_DECAYED") {
      if (this.finisherTableauFrozen || (this._finisherVictimUid && d.unit_uid === this._finisherVictimUid)) {
        return;
      }
      const tv = this.unitVisuals.get(d.unit_uid);
      if (tv) {
        // Large-area billowing crimson blood mist completely shrouds the obliterated corpse's disappearance
        this._spawnBloodMistCloud(
          tv.x,
          tv.y - 115 * HERO_SCALE,
          (tv.scaleMul || 1.0) * (t === "CORPSE_DECAYED" ? 0.90 : 1.15)
        );
        this._spawnAttachedGlobalFx("death_corpse_medium", tv.uid, "fxchest", 20, 1.05, "death");
        tv.deathDissolve = 0.35;
      }
      await wait(260);
      return;
    }

    if (t === "MATCH_END" || t === "SURRENDER") {
      if (t === "MATCH_END" && ev._afterFinisherDeathblow && this.finisherBanner?.active) {
        // Hold the behind-hero "DEATH BLOW!" tableau, then smoothly fade to black-and-white
        // before main.js reveals the match results & statistics modal!
        await wait(1450);
        if (playbackId !== this.playbackId) return;
        this.audio?.playMatchEnd();
        this.bwFadeTarget = 1.0;
        await wait(1250);
        return;
      }
      this._closeCurtain();
      this.audio?.playMatchEnd();
      await wait(950);
    }
  }

  _resetCamera() {
    if (this._lastSkillCast) {
      this._spawnPostSkillOutro(this._lastSkillCast);
      this._lastSkillCast = null;
    }
    const wasInCloseup = this.closeupActive || this.spotlightAlpha > 0.02 || Math.abs(this.camZoom - 1.0) > 0.01;
    this.closeupActive = false;
    this.camTargetZoom = 1.0;
    this.camTargetTilt = 0.0;
    this.camTargetX = STAGE_W * 0.5;
    this.camTargetY = STAGE_H * 0.5;
    this.spotlightTargetAlpha = 0;
    if (wasInCloseup) {
      this.outroActive = true;
      this.outroAge = 0;
      this.outroStart = {
        zoom: this.camZoom,
        tilt: this.camTilt,
        x: this.camX,
        y: this.camY,
        spot: this.spotlightAlpha,
      };
      for (const vis of this.unitVisuals.values()) {
        vis.outroStartX = vis.x;
        vis.outroStartY = vis.y;
        vis.outroStartScale = vis.scaleMul;
      }
    } else {
      this.outroActive = false;
      this.outroStart = null;
      this.spotlightUids.clear();
    }
    for (const vis of this.unitVisuals.values()) {
      vis.targetX = vis.formationX;
      vis.targetY = GROUND_Y;
      vis.targetScaleMul = 1.0;
    }
  }

  _spawnAttachedHeroFx(heroId, fxName, attachUid, anchor = "fxskill", extraOffsetY = 0) {
    const pid = this.playbackId;
    const pushFx = (inst) => {
      if (!inst || pid !== this.playbackId) return;
      inst.setAnimation(Object.keys(inst.animations)[0] || fxName, false);
      this.activeFx.push({
        spine: inst,
        attachUid,
        anchor,
        extraOffsetY,
        scaleFactor: 1.0,
        ttl: Math.max(0.6, inst.duration + 0.1),
      });
    };
    const sync = this.spineCache.createHeroFxSync(heroId, fxName);
    if (sync) {
      pushFx(sync);
      return;
    }
    this.spineCache.createHeroFx(heroId, fxName).then(pushFx);
  }

  _spawnAttachedGlobalFx(fxName, attachUid, anchor = "fxchest", extraOffsetY = 0, scaleFactor = 0.9, trackName = null) {
    const pid = this.playbackId;
    const pushFx = (inst) => {
      if (!inst || pid !== this.playbackId) return;
      const chosen = trackName && inst.animations[trackName] ? trackName : (Object.keys(inst.animations)[0] || "animation");
      inst.setAnimation(chosen, false);
      this.activeFx.push({
        spine: inst,
        attachUid,
        anchor,
        extraOffsetY,
        scaleFactor,
        isStressFx: fxName === "halo" || fxName === "stress_cloud",
        ttl: Math.max(0.6, inst.duration + 0.1),
      });
    };
    const sync = this.spineCache.createGlobalFxSync(fxName);
    if (sync) {
      pushFx(sync);
      return;
    }
    this.spineCache.createGlobalFx(fxName).then(pushFx);
  }

  _spawnPoptext(text, x, y, color, stroke, size = 32, life = 1.2, iconKey = null) {
    this.poptexts.push({ text, x, y, color, stroke, size, age: 0, life, iconKey });
  }

  _spawnBarkBubble(vis, text, isAfflicted = true) {
    if (!vis || !text) return;
    // Replace any active bark on the same unit so they don't overlap
    this.barkBubbles = this.barkBubbles.filter((b) => b.uid !== vis.uid);
    this.barkBubbles.push({
      uid: vis.uid,
      text,
      isAfflicted,
      age: 0,
      life: 2.35,
    });
  }

  _drawBarkBubbles(ctx) {
    for (let i = 0; i < this.barkBubbles.length; i++) {
      const b = this.barkBubbles[i];
      const vis = this.unitVisuals.get(b.uid);
      if (!vis || !vis.unit.alive) continue;
      const head = this._resolveUnitAnchor(vis, "fxhead");
      const fadeIn = Math.min(1, b.age / 0.14);
      const fadeOut = Math.max(0, 1 - Math.max(0, (b.age - b.life * 0.75) / (b.life * 0.25)));
      const a = fadeIn * fadeOut;
      if (a <= 0.01) continue;

      ctx.save();
      ctx.globalAlpha = a;
      ctx.font = `700 18px "Dunkel", "Cinzel", "Georgia", "Microsoft YaHei", serif`;
      const maxW = 260;
      const padX = 14;
      const padY = 9;
      const words = b.text.length > 26 && b.text.includes(" ") ? b.text.split(" ") : Array.from(b.text);
      const lines = [];
      let cur = "";
      for (const w of words) {
        const sep = b.text.includes(" ") ? (cur ? " " : "") : "";
        const test = cur + sep + w;
        if (ctx.measureText(test).width > maxW && cur) {
          lines.push(cur);
          cur = w;
        } else {
          cur = test;
        }
      }
      if (cur) lines.push(cur);

      let boxW = 0;
      for (const ln of lines) boxW = Math.max(boxW, ctx.measureText(ln).width);
      boxW = Math.max(96, boxW + padX * 2);
      const lineH = 22;
      const boxH = lines.length * lineH + padY * 2;
      const bx = Math.max(24, Math.min(STAGE_W - boxW - 24, head.x - boxW * 0.5));
      const by = Math.max(16, head.y - 68 - boxH - Math.min(10, b.age * 8));

      // Gothic dark parchment speech box
      ctx.fillStyle = b.isAfflicted ? "rgba(22, 6, 8, 0.92)" : "rgba(24, 20, 12, 0.92)";
      ctx.strokeStyle = b.isAfflicted ? "#c9382e" : "#e5be5a";
      ctx.lineWidth = 2;
      ctx.beginPath();
      ctx.roundRect(bx, by, boxW, boxH, 6);
      ctx.fill();
      ctx.stroke();

      // Speech pointer triangle
      const tipX = Math.max(bx + 16, Math.min(bx + boxW - 16, head.x));
      ctx.beginPath();
      ctx.moveTo(tipX - 7, by + boxH);
      ctx.lineTo(tipX, by + boxH + 9);
      ctx.lineTo(tipX + 7, by + boxH);
      ctx.closePath();
      ctx.fill();
      ctx.stroke();

      ctx.fillStyle = b.isAfflicted ? "#ffd6cf" : "#fff1c2";
      ctx.textAlign = "center";
      ctx.textBaseline = "middle";
      for (let li = 0; li < lines.length; li++) {
        ctx.fillText(lines[li], bx + boxW * 0.5, by + padY + lineH * (li + 0.5));
      }
      ctx.restore();
    }
  }

  _drawHoldActivateRing(ctx) {
    const h = this.holdActivate;
    if (!h || !h.uid) return;
    const vis = this.unitVisuals.get(h.uid);
    if (!vis || !vis.unit.alive || vis.unit.is_corpse) return;
    const p = Math.max(0, Math.min(1, h.progress || 0));
    const cx = vis.x + vis.lungeOffsetX;
    const cy = vis.y - 115;
    const r = 42;

    ctx.save();
    // Outer track
    ctx.beginPath();
    ctx.arc(cx, cy, r, 0, Math.PI * 2);
    ctx.strokeStyle = "rgba(255, 224, 130, 0.25)";
    ctx.lineWidth = 6;
    ctx.stroke();

    // Active 0.4s fill arc
    ctx.beginPath();
    ctx.arc(cx, cy, r, -Math.PI * 0.5, -Math.PI * 0.5 + Math.PI * 2 * p);
    ctx.strokeStyle = p >= 0.98 ? "#ffffff" : "#ffd25a";
    ctx.lineWidth = 6;
    ctx.lineCap = "round";
    ctx.stroke();

    // Label
    ctx.font = `700 14px "Dunkel", "Cinzel", "Microsoft YaHei", serif`;
    ctx.textAlign = "center";
    ctx.textBaseline = "middle";
    ctx.fillStyle = "#ffe9a6";
    ctx.strokeStyle = "rgba(0, 0, 0, 0.9)";
    ctx.lineWidth = 4;
    const lbl = this.lang === "zh" ? "激活回合" : "ACTIVATE";
    ctx.strokeText(lbl, cx, cy);
    ctx.fillText(lbl, cx, cy);
    ctx.restore();
  }

  _triggerShake(duration, mag) {
    this.shakeTime = Math.max(this.shakeTime, duration);
    this.shakeMag = Math.max(this.shakeMag, mag);
  }

  _triggerFlash(color) {
    this.flashColor = color;
    this.flashAlpha = 1.0;
  }

  _getStageViewport(cw, ch) {
    // Uniform 1:1 aspect-preserving scaling anchored to the bottom transition bar
    // so the perspective arena floor ALWAYS meets the HUD seamlessly with ZERO stretching!
    const scale = Math.min(cw / STAGE_W, ch / STAGE_H);
    const ox = (cw - STAGE_W * scale) * 0.5;
    const oy = ch - STAGE_H * scale;
    return { scale, ox, oy };
  }

  screenToStage(clientX, clientY) {
    const rect = this.canvas.getBoundingClientRect();
    const { scale, ox, oy } = this._getStageViewport(Math.max(1, rect.width), Math.max(1, rect.height));
    const sx = (clientX - rect.left - ox) / Math.max(0.001, scale);
    const sy = (clientY - rect.top - oy) / Math.max(0.001, scale);
    return { x: sx, y: sy };
  }

  pickTrayIconAt(clientX, clientY) {
    if (this.closeupActive || !this.iconHitboxes.length) return null;
    const { x, y } = this.screenToStage(clientX, clientY);
    for (let i = this.iconHitboxes.length - 1; i >= 0; i--) {
      const hb = this.iconHitboxes[i];
      if (x >= hb.x - 2 && x <= hb.x + hb.w + 2 && y >= hb.y - 2 && y <= hb.y + hb.h + 2) {
        return hb;
      }
    }
    return null;
  }

  pickUnitAt(clientX, clientY) {
    const { x, y } = this.screenToStage(clientX, clientY);
    let best = null;
    let bestDist = 82;
    for (const vis of this.unitVisuals.values()) {
      if (!vis.unit.alive) continue;
      if (y < GROUND_Y - 380 || y > GROUND_Y + 85) continue;
      const dx = Math.abs(x - vis.x);
      if (dx < bestDist) {
        bestDist = dx;
        best = vis.unit;
      }
    }
    return best;
  }

  _loop(ts) {
    if (!this.active) {
      this._raf = 0;
      return;
    }
    const rawDt = Math.min(0.05, (ts - this._lastTs) / 1000);
    this._lastTs = ts;
    this._update(rawDt);
    this._draw();
    this._raf = requestAnimationFrame((t) => this._loop(t));
  }

  _update(dt) {
    // Update battle intro camera sweep timer
    if (this.introTimer > 0) {
      this.introTimer = Math.max(0, this.introTimer - dt);
    }

    // Update Last-Stand slower dramatic blackout + smooth backlight reveal, curtains, blood wipes & FX
    if (this.lastStandBlackout > 0) {
      this.lastStandBlackout = Math.max(0, this.lastStandBlackout - dt * 0.92);
    }
    if (this.lastStandActive && this.lastStandBlackout < 1.05) {
      this.lastStandBlend = Math.min(1.0, this.lastStandBlend + dt * 0.85);
    }
    if (this.curtainMode === "opening") {
      if (this.curtainHold > 0) {
        this.curtainHold = Math.max(0, this.curtainHold - dt);
      } else {
        this.curtainProgress = Math.min(1.0, this.curtainProgress + dt / 1.15);
        if (this.curtainProgress >= 1.0) this.curtainMode = "open";
      }
    } else if (this.curtainMode === "closing") {
      this.curtainProgress = Math.max(0.0, this.curtainProgress - dt / 0.95);
      if (this.curtainProgress <= 0.0) this.curtainMode = "closed";
    }
    if (this.screenBloodWipe) {
      const wipe = this.screenBloodWipe;
      wipe.age += dt;
      if (!wipe.covered) wipe.age = Math.min(wipe.age, wipe.fadeIn);
      else if (wipe.age >= wipe.fadeIn + wipe.hold + wipe.fadeOut) this.screenBloodWipe = null;
    }
    for (let i = this.corpseSwapSplats.length - 1; i >= 0; i--) {
      this.corpseSwapSplats[i].age += dt;
      if (this.corpseSwapSplats[i].age >= this.corpseSwapSplats[i].life) this.corpseSwapSplats.splice(i, 1);
    }
    for (let i = this.blockShieldFx.length - 1; i >= 0; i--) {
      this.blockShieldFx[i].age += dt;
      if (this.blockShieldFx[i].age >= this.blockShieldFx[i].life) this.blockShieldFx.splice(i, 1);
    }
    for (let i = this.dodgeFx.length - 1; i >= 0; i--) {
      this.dodgeFx[i].age += dt;
      if (this.dodgeFx[i].age >= this.dodgeFx[i].life) this.dodgeFx.splice(i, 1);
    }
    for (let i = this.shockwaveGhosts.length - 1; i >= 0; i--) {
      this.shockwaveGhosts[i].age += dt;
      if (this.shockwaveGhosts[i].age >= this.shockwaveGhosts[i].life) this.shockwaveGhosts.splice(i, 1);
    }
    if (this.debutSpotlight.active) {
      this.debutSpotlight.age += dt;
      if (this.debutSpotlight.age >= this.debutSpotlight.duration) {
        this.debutSpotlight.active = false;
      }
    }
    // Check if exactly ONE living hero on the entire field is at Death's Door -> subtle red spotlight & rim!
    let ddCount = 0;
    let soleDdUid = null;
    for (const v of this.unitVisuals.values()) {
      if (v.unit.alive && !v.unit.is_corpse && v.unit.at_deaths_door) {
        ddCount++;
        soleDdUid = v.uid;
      }
    }
    if (ddCount === 1 && !this.closeupActive && !this.latestObs?.finished) {
      this._loneDdUid = soleDdUid;
      this._loneDdBlend = Math.min(1.0, this._loneDdBlend + dt * 1.35);
    } else {
      this._loneDdBlend = Math.max(0.0, this._loneDdBlend - dt * 1.8);
      if (this._loneDdBlend <= 0.004) this._loneDdUid = null;
    }
    // Age ground blood decals: persist for 3 full rounds, then fade out gracefully!
    const curRound = this.latestObs?.round_num || 1;
    for (let i = this.groundDecals.length - 1; i >= 0; i--) {
      const d = this.groundDecals[i];
      if (curRound - (d.createdRound || 1) >= 3) {
        d.alpha -= dt * 0.35;
        if (d.alpha <= 0.01) this.groundDecals.splice(i, 1);
      }
    }
    if (this.vfx.ambientParticles && !this.finisherTableauFrozen) {
      this._updateArenaCritters(dt);
    }
    if (!this.finisherTableauFrozen) {
      this._updateSkillVfx(dt);
    }
    for (let i = this.barkBubbles.length - 1; i >= 0; i--) {
      this.barkBubbles[i].age += dt;
      if (this.barkBubbles[i].age >= this.barkBubbles[i].life) this.barkBubbles.splice(i, 1);
    }

    // Update Deathblow impact-frame & highlight envelope (even during hit-stop!)
    if (this.deathblowHighlightTimer > 0) {
      this.deathblowHighlightTimer = Math.max(0, this.deathblowHighlightTimer - dt);
      if (this.deathblowHighlightTimer <= 0) {
        this.deathblowVictimUid = null;
        this.deathblowAttackerUid = null;
      }
    }
    if (this.caSpikeTimer > 0) {
      this.caSpikeTimer = Math.max(0, this.caSpikeTimer - dt);
      if (this.caSpikeTimer <= 0) {
        this.caSpikeStrength = 0;
        this.caSpikeDuration = 0;
      }
    }
    if (this.heavyCritImpactTimer > 0) {
      this.heavyCritImpactTimer = Math.max(0, this.heavyCritImpactTimer - dt);
    }
    if (this.stressBwHolding) {
      // Smoothly transition from full color into B&W during Affliction animation (~0.95s ramp)
      if (this.stressBwMix < 1.0) {
        this.stressBwMix = Math.min(1.0, this.stressBwMix + dt / 0.95);
      }
    } else if (this.stressBwMix > 0) {
      // Smooth 2.5s recovery back to full color after Affliction / Heart Attack close-up finishes
      this.stressBwMix = Math.max(0, this.stressBwMix - dt / 2.5);
    }
    // Delayed Abomination transformation climax: fire CA spike, crimson flash, shake & eldritch burst
    // at the exact morph moment in the slow transformation animation!
    if (this._pendingTransformBurst && !this._pendingTransformBurst.fired) {
      this._pendingTransformBurst.timer -= dt;
      if (this._pendingTransformBurst.timer <= 0) {
        this._pendingTransformBurst.fired = true;
        const av = this._pendingTransformBurst.uid ? this.unitVisuals.get(this._pendingTransformBurst.uid) : null;
        this._triggerCaSpike(0.14, 0.92);
        this._triggerShake(0.52, 21);
        this._triggerFlash("rgba(185, 35, 75, 0.38)");
        if (av) {
          this._kickUpDust(av.x, 1.75);
          this._spawnSkillOutroBurst(av, { kind: "eldritch", color: "#c82850", accent: "#74e84c", ring: true, count: 22 });
        }
        this._pendingTransformBurst = null;
      }
    }
    if (this.deathblowFreezeTimer > 0) {
      this.deathblowFreezeTimer = Math.max(0, this.deathblowFreezeTimer - dt);
      this.deathblowMix = 1.0;
      this.deathblowBgDim = 0.88;
    } else {
      if (this.deathblowMix > 0) this.deathblowMix = Math.max(0, this.deathblowMix - dt * 0.95);
      if (this.deathblowBgDim > 0) this.deathblowBgDim = Math.max(0, this.deathblowBgDim - dt * 1.05);
    }
    if (this.finisherBanner?.active) {
      this.finisherBanner.age += dt;
      this.spotlightTargetAlpha = 0.78;
    }
    if (this.bwFadeMix !== this.bwFadeTarget) {
      const step = dt * 0.92;
      if (this.bwFadeMix < this.bwFadeTarget) {
        this.bwFadeMix = Math.min(this.bwFadeTarget, this.bwFadeMix + step);
      } else {
        this.bwFadeMix = Math.max(this.bwFadeTarget, this.bwFadeMix - step);
      }
    }

    // Hit-stop impact freeze frame (iconic Darkest Dungeon blow weight!)
    if (this.hitStopTimer > 0) {
      this.hitStopTimer = Math.max(0, this.hitStopTimer - dt);
      if (this.shakeTime > 0) this.shakeTime = Math.max(0, this.shakeTime - dt);
      if (this.flashAlpha > 0) this.flashAlpha = Math.max(0, this.flashAlpha - dt * 1.4);
      return;
    }

    // Winning Deathblow Frozen Diorama:
    // Hold close-up camera, both heroes' strike/recoil poses, suspended mid-air blood particles,
    // and active hit/skill FX completely frozen in time while DEATH BLOW! pops behind them and fades to B&W!
    if (this.finisherTableauFrozen) {
      if (this.shakeTime > 0) this.shakeTime = Math.max(0, this.shakeTime - dt);
      if (this.flashAlpha > 0) this.flashAlpha = Math.max(0, this.flashAlpha - dt * 1.6);
      if (this.moveBanner) {
        this.moveBanner.age += dt;
        if (this.moveBanner.age >= this.moveBanner.life) this.moveBanner = null;
      }
      for (let i = this.poptexts.length - 1; i >= 0; i--) {
        const p = this.poptexts[i];
        p.age += dt;
        p.y -= dt * 28;
        if (p.age >= p.life) this.poptexts.splice(i, 1);
      }
      if (this.vfx.ambientParticles) {
        this._updateAmbientParticles(dt * 0.18);
      }
      return;
    }

    const spdDt = dt * this.playbackSpeed;
    // Authentic Darkest Dungeon Camera Curves (from melee.times / ranged.times / melee_crit.times):
    // - Intro: 0.085s snap-in
    // - Moving hold: continuous tilt sweep (1.272s) + subtle zoom/pan drift
    // - Outro: 0.340s easeOutBack camera return + 0.255s easeOutSine unit return
    if (this.closeupActive) {
      this.closeupAge += dt;
      const holdT = Math.min(1.0, this.closeupAge / 1.272);
      const maxZoom = this.closeupCrit ? 1.38 : 1.28;
      this.camTargetZoom = Math.min(maxZoom, this.camTargetZoom + dt * (this.closeupCrit ? 0.09 : 0.06));
      const tiltEnd = this.closeupDir * (this.closeupIsAttack ? (this.closeupCrit ? 0.082 : 0.072) : 0.032);
      const tiltStart = this.closeupDir * (this.closeupCrit ? 0.032 : 0.018);
      this.camTargetTilt = tiltStart + (tiltEnd - tiltStart) * holdT;
      this.camTargetX = STAGE_W * 0.5 + this.closeupDir * 14.0 * holdT;
      this.camTargetY = STAGE_H * (0.528 + 0.008 * holdT);
      const camLerp = Math.min(1, dt * (this.closeupAge < 0.085 ? 26.0 : 3.2));
      const unitLerp = Math.min(1, dt * (this.closeupAge < 0.095 ? 24.0 : 4.5));
      const spotLerp = Math.min(1, dt * 22.0);
      this.camZoom += (this.camTargetZoom - this.camZoom) * camLerp;
      this.camTilt += (this.camTargetTilt - this.camTilt) * camLerp;
      this.camX += (this.camTargetX - this.camX) * camLerp;
      this.camY += (this.camTargetY - this.camY) * camLerp;
      this.spotlightAlpha += (this.spotlightTargetAlpha - this.spotlightAlpha) * spotLerp;
      for (const vis of this.unitVisuals.values()) {
        vis.x += (vis.targetX - vis.x) * unitLerp;
        vis.y += (vis.targetY - vis.y) * unitLerp;
        vis.scaleMul += (vis.targetScaleMul - vis.scaleMul) * unitLerp;
      }
    } else if (this.outroActive && this.outroStart) {
      this.outroAge += dt;
      const pCam = Math.min(1, this.outroAge / 0.340);
      const pUnit = Math.min(1, this.outroAge / 0.255);
      // easeOutBack for camera blend/zoom/tilt (.time 0.340 .easing easeOutBack)
      const c1 = 1.05;
      const c3 = c1 + 1.0;
      const u = pCam - 1.0;
      const easeOutBack = 1.0 + c3 * u * u * u + c1 * u * u;
      // easeOutSine for unit area_pos (.time 0.255 .easing easeOutSine)
      const easeOutSine = Math.sin(pUnit * Math.PI * 0.5);

      const s = this.outroStart;
      this.camZoom = s.zoom + (1.0 - s.zoom) * easeOutBack;
      this.camTilt = s.tilt + (0.0 - s.tilt) * easeOutBack;
      this.camX = s.x + (STAGE_W * 0.5 - s.x) * easeOutBack;
      this.camY = s.y + (STAGE_H * 0.5 - s.y) * easeOutBack;
      this.spotlightAlpha = Math.max(0, s.spot * (1.0 - easeOutSine));

      for (const vis of this.unitVisuals.values()) {
        const sx = vis.outroStartX ?? vis.x;
        const sy = vis.outroStartY ?? vis.y;
        const ss = vis.outroStartScale ?? vis.scaleMul;
        vis.x = sx + (vis.targetX - sx) * easeOutSine;
        vis.y = sy + (vis.targetY - sy) * easeOutSine;
        vis.scaleMul = ss + (vis.targetScaleMul - ss) * easeOutSine;
      }

      if (pCam >= 1) {
        this.outroActive = false;
        this.outroStart = null;
        this.spotlightUids.clear();
        this.camZoom = 1.0;
        this.camTilt = 0.0;
        this.camX = STAGE_W * 0.5;
        this.camY = STAGE_H * 0.5;
        this.spotlightAlpha = 0;
      }
    } else {
      const camLerp = Math.min(1, dt * 10.0);
      const unitLerp = Math.min(1, dt * 12.0);
      const spotLerp = Math.min(1, dt * 10.0);
      this.camZoom += (this.camTargetZoom - this.camZoom) * camLerp;
      this.camTilt += (this.camTargetTilt - this.camTilt) * camLerp;
      this.camX += (this.camTargetX - this.camX) * camLerp;
      this.camY += (this.camTargetY - this.camY) * camLerp;
      this.spotlightAlpha += (this.spotlightTargetAlpha - this.spotlightAlpha) * spotLerp;
      for (const vis of this.unitVisuals.values()) {
        vis.x += (vis.targetX - vis.x) * unitLerp;
        vis.y += (vis.targetY - vis.y) * unitLerp;
        vis.scaleMul += (vis.targetScaleMul - vis.scaleMul) * unitLerp;
      }
    }

    if (this.shakeTime > 0) this.shakeTime = Math.max(0, this.shakeTime - dt);
    if (this.flashAlpha > 0) this.flashAlpha = Math.max(0, this.flashAlpha - dt * 2.8);

    // Smooth fade-in & fade-out envelope for background X-axis motion blur on forward/backward movement skills
    if (this.bgBlurDuration > 0) {
      this.bgBlurTime += dt;
      if (this.bgBlurTime >= this.bgBlurDuration) {
        this.bgBlurTime = 0;
        this.bgBlurDuration = 0;
        this.bgBlurAlpha = 0;
      } else {
        const fadeInDur = Math.min(0.11, this.bgBlurDuration * 0.22);
        const fadeOutDur = Math.min(0.26, this.bgBlurDuration * 0.45);
        const tIn = Math.min(1, this.bgBlurTime / Math.max(0.001, fadeInDur));
        const tOut = Math.min(1, (this.bgBlurDuration - this.bgBlurTime) / Math.max(0.001, fadeOutDur));
        const easeIn = 1 - Math.pow(1 - tIn, 3);
        const easeOut = 0.5 - 0.5 * Math.cos(tOut * Math.PI);
        this.bgBlurAlpha = Math.min(easeIn, easeOut);
      }
    } else {
      this.bgBlurAlpha = 0;
    }

    if (this.torchSpine) this.torchSpine.update(dt);
    if (this.coinflipSpine && this.coinflipTimer > 0) {
      this.coinflipSpine.update(dt);
      this.coinflipTimer -= dt;
      if (this.coinflipTimer <= 0) this.coinflipSpine = null;
    }

    for (const vis of this.unitVisuals.values()) {
      vis.lungeOffsetX *= Math.pow(0.015, dt);
      // Smooth HP drain / heal buffer trail with authentic Darkest Dungeon hold delay
      if (vis.hpBufferHold > 0) {
        vis.hpBufferHold = Math.max(0, vis.hpBufferHold - dt);
      } else {
        vis.displayHp += (vis.liveHp - vis.displayHp) * Math.min(1, dt * 5.2);
        if (Math.abs(vis.liveHp - vis.displayHp) < 0.05) vis.displayHp = vis.liveHp;
      }
      if (vis.hitFlash > 0) vis.hitFlash = Math.max(0, vis.hitFlash - dt);

      if (vis.deathDissolve >= 0) {
        // Authentic fx/anim_snippets/death.json progression (0 -> 1 over ~0.95s)
        vis.deathDissolve = Math.min(1.0, vis.deathDissolve + spdDt * 1.08);
        if (vis.deathDissolve > 0.62) {
          vis.alpha = Math.max(0, 1.0 - (vis.deathDissolve - 0.62) / 0.38);
        } else {
          vis.alpha = 1.0;
        }
      } else {
        const targetAlpha = vis.unit.alive ? (vis.unit.stealth_rounds > 0 ? 0.52 : 1.0) : 0.0;
        vis.alpha += (targetAlpha - vis.alpha) * Math.min(1, dt * 8);
      }

      if (vis.overrideTimer > 0) {
        vis.overrideTimer -= dt;
        if (vis.overrideTimer <= 0) {
          const baseAnim = vis.unit.is_corpse ? "dead" : "combat";
          if (vis.animName !== baseAnim) this._loadUnitAnim(vis, baseAnim, true);
        }
      }
      if (vis.spine) vis.spine.update(spdDt);
      if (vis.haloSpine && vis.haloAnim) vis.haloSpine.update(dt);

      // Continuous Bleed & Blight DoT particles
      if (this.vfx.combatParticles && vis.unit.alive && !vis.unit.is_corpse && vis.alpha > 0.1) {
        const dots = vis.unit.dots;
        if (dots && dots.length) {
          let hasBleed = false, hasBlight = false;
          for (let di = 0; di < dots.length; di++) {
            const k = dots[di].kind;
            if (k === "bleed") hasBleed = true;
            else if (k === "blight") hasBlight = true;
          }
          if (hasBleed) {
            const pScale = this.vfx.bloodParticleScale ?? 1.0;
            if (pScale > 0.01) {
              vis._bleedEmitAcc = (vis._bleedEmitAcc || 0) + dt * 7.5 * pScale;
              while (vis._bleedEmitAcc >= 1) {
                vis._bleedEmitAcc -= 1;
                this._spawnDotBurst(vis, "bleed", 1);
              }
            }
          }
          if (hasBlight) {
            vis._blightEmitAcc = (vis._blightEmitAcc || 0) + dt * 9.0;
            while (vis._blightEmitAcc >= 1) {
              vis._blightEmitAcc -= 1;
              this._spawnDotBurst(vis, "blight", 1);
            }
          }
        }
      }
    }

    for (let i = this.activeFx.length - 1; i >= 0; i--) {
      const fx = this.activeFx[i];
      fx.spine.update(spdDt);
      fx.ttl -= spdDt;
      if ((fx.ttl <= 0 || fx.spine.finished) && !this._finisherVictimUid) this.activeFx.splice(i, 1);
    }

    for (let i = this.poptexts.length - 1; i >= 0; i--) {
      const p = this.poptexts[i];
      p.age += dt;
      p.y -= dt * 46;
      if (p.age >= p.life) this.poptexts.splice(i, 1);
    }
    for (let i = this.behindCallouts.length - 1; i >= 0; i--) {
      const c = this.behindCallouts[i];
      c.age += dt;
      if (c.age >= c.life) this.behindCallouts.splice(i, 1);
    }

    if (this.moveBanner) {
      this.moveBanner.age += dt;
      if (this.moveBanner.age >= this.moveBanner.life) this.moveBanner = null;
    }

    if (this.banner) {
      this.banner.age += dt;
      if (this.banner.age >= this.banner.life) this.banner = null;
    }

    if (this.vfx.ambientParticles) {
      this._updateAmbientParticles(dt);
    }
    if (this.vfx.combatParticles) {
      this._updateCombatParticles(dt);
    }
  }

  _addUnitBloodstain(vis, dmg = 5, isCrit = false) {
    if (!vis || vis.unit.is_corpse || dmg <= 0) return;
    const maxHp = Math.max(18, vis.unit.max_hp || 40);
    const dmgRatio = Math.min(1.0, dmg / maxHp);
    // Scale large-area Spine-bound blood coverage smoothly with actual damage dealt & crit impact
    const delta = Math.min(0.55, dmgRatio * (isCrit ? 1.55 : 1.05) + (isCrit ? 0.14 : 0.03));
    vis.bloodLevel = Math.min(1.0, (vis.bloodLevel || 0) + delta);
  }

  _pickBloodColor(isCrit = false) {
    // Authentic Darkest Dungeon dark coagulated crimson / oxblood palette with natural color variation
    const r = Math.round((isCrit ? 72 : 58) + Math.random() * 54); // 58..126 (deep maroon to dark arterial red)
    const g = Math.round(4 + Math.random() * 10);
    const b = Math.round(6 + Math.random() * 12);
    return `${r}, ${g}, ${b}`;
  }

  _pickBlightColor(isDrip = false) {
    const r = Math.round((isDrip ? 52 : 68) + Math.random() * 44);
    const g = Math.round((isDrip ? 124 : 148) + Math.random() * 64);
    const b = Math.round(14 + Math.random() * 24);
    return `${r}, ${g}, ${b}`;
  }

  _addGroundDecal(x, y, z, kind = "blood", sizeMul = 1.0) {
    // Wider front-to-back perspective dirt pit landing range
    const clampedY = Math.max(GROUND_Y - 68, Math.min(GROUND_Y + 62, y));
    const perspScale = 1.0 / Math.max(0.52, z);
    this.groundDecals.push({
      x,
      y: clampedY,
      rx: (10 + Math.random() * 14) * sizeMul * perspScale,
      ry: (3.2 + Math.random() * 4.5) * sizeMul * perspScale,
      angle: (Math.random() - 0.5) * 0.35,
      alpha: 0.46 + Math.random() * 0.30,
      createdRound: this.latestObs?.round_num || 1,
      kind,
      stamp: Math.floor(Math.random() * (kind === "blight" ? this._blightStamps.length : this._bloodStamps.length)),
    });
    if (this.groundDecals.length > 420) {
      this.groundDecals.shift();
    }
  }

  _spawnBloodMistCloud(x, y, scale = 1.0) {
    // Cohesive pre-baked spray-paint blood occlusion over vanishing hero/corpse (no harsh color blocks!)
    this.corpseSwapSplats.push({
      mode: "spray_cover",
      x,
      y,
      scale,
      age: 0,
      life: 0.96,
      angle: Math.random() * Math.PI * 2,
      stamp: Math.floor(Math.random() * this._corpseSprayStamps.length),
    });
  }

  _spawnImpactSplatter(attackerVis, targetVis, dmg, isCrit) {
    if (!targetVis || dmg <= 0) return;
    const pScale = this.vfx.bloodParticleScale ?? 1.0;
    if (pScale <= 0.01) return;
    const chest = this._resolveUnitAnchor(targetVis, "fxchest");
    const dirX = attackerVis ? (targetVis.x >= attackerVis.x ? 1 : -1) : (targetVis.isEnemy ? 1 : -1);
    const maxHp = Math.max(18, targetVis.unit.max_hp || 40);
    const dmgScale = Math.max(0.35, Math.min(2.0, (dmg / maxHp) * 2.4 + (isCrit ? 0.55 : 0)));
    // 100% slider = 200% of original base count; 250% slider scales cleanly up to 500% with matching dynamic cap
    const effScale = pScale * 2.0;
    const burstCap = Math.round(160 * Math.max(1.0, pScale));
    const count = Math.max(1, Math.min(burstCap, Math.round((6 + dmg * 1.15) * (isCrit ? 1.45 : 1.0) * effScale)));
    const decalSizeMul = 0.58 + dmgScale * 0.52;
    const decalProb = Math.min(0.82, (0.42 + dmgScale * 0.24) / Math.max(1.0, Math.sqrt(pScale)));
    for (let i = 0; i < count; i++) {
      // Differentiate into 3 distinct blood classes:
      // 1) "mist" (~16%): large billowing aerosol blood mist clouds
      // 2) "drop" (~42%): cohesive heavy ballistic liquid blood teardrops
      // 3) "speck" (~42%): tiny high-speed spray-paint micro-particles
      const roll = Math.random();
      const bloodClass = roll < 0.16 ? "mist" : (roll < 0.58 ? "drop" : "speck");
      const z = 0.58 + Math.random() * 0.90;
      const spread = (Math.random() - 0.32) * (bloodClass === "speck" ? 1.48 : 1.12);

      if (bloodClass === "mist") {
        const speed = (145 + Math.random() * (215 + dmgScale * 110)) / Math.max(0.7, z);
        this.combatParticles.push({
          kind: "blood",
          bloodClass: "mist",
          rgb: this._pickBloodColor(isCrit),
          shape: Math.floor(Math.random() * 3),
          tone: isCrit ? 1 : 0,
          rot0: Math.random() * Math.PI * 2,
          spin: (Math.random() - 0.5) * 1.4,
          x: chest.x + (Math.random() - 0.5) * 28,
          y: chest.y + (Math.random() - 0.5) * 42,
          z,
          vx: dirX * Math.cos(spread) * speed + (Math.random() - 0.5) * 75,
          vy: -Math.abs(Math.sin(spread)) * speed * 0.62 - (38 + Math.random() * 78),
          gravity: 55,
          drag: 0.968,
          r: (18 + Math.random() * (18 + dmgScale * 14)) / Math.max(0.72, z),
          alpha: 0.36 + Math.random() * 0.18,
          age: 0,
          life: 0.72 + Math.random() * 0.45,
          groundY: GROUND_Y + 999,
          leaveDecal: false,
          decalSizeMul,
        });
      } else if (bloodClass === "drop") {
        const speed = ((125 + Math.random() * (225 + dmgScale * 140)) / Math.max(0.65, z));
        const vx = dirX * Math.cos(spread) * speed + (Math.random() - 0.5) * 85;
        const vy = -Math.abs(Math.sin(spread)) * speed - (55 + Math.random() * (115 + dmgScale * 60));
        const groundY = targetVis.y + (z - 1.0) * 115 + (Math.random() - 0.5) * 26;
        this.combatParticles.push({
          kind: "blood",
          bloodClass: "drop",
          rgb: this._pickBloodColor(isCrit),
          shape: Math.floor(Math.random() * 3),
          tone: (isCrit && Math.random() < 0.65) || Math.random() < 0.45 ? 1 : 0,
          rot0: (Math.random() - 0.5) * 0.35,
          spin: (Math.random() - 0.5) * 1.4,
          x: chest.x + (Math.random() - 0.5) * 24,
          y: chest.y + (Math.random() - 0.5) * 40,
          z,
          vx,
          vy,
          gravity: 980,
          r: ((2.5 + Math.random() * (2.6 + dmgScale * 1.6)) / Math.max(0.68, z)),
          alpha: 0.88 + Math.random() * 0.12,
          age: 0,
          life: 0.78 + Math.random() * 0.52,
          groundY: Math.max(GROUND_Y - 66, Math.min(GROUND_Y + 60, groundY)),
          leaveDecal: Math.random() < decalProb,
          decalSizeMul,
        });
      } else {
        const speed = ((150 + Math.random() * (310 + dmgScale * 175)) / Math.max(0.65, z));
        const vx = dirX * Math.cos(spread) * speed + (Math.random() - 0.5) * 125;
        const vy = -Math.abs(Math.sin(spread)) * speed - (40 + Math.random() * 135);
        const groundY = targetVis.y + (z - 1.0) * 115 + (Math.random() - 0.5) * 28;
        this.combatParticles.push({
          kind: "blood",
          bloodClass: "speck",
          rgb: this._pickBloodColor(isCrit),
          shape: Math.floor(Math.random() * 6),
          tone: isCrit ? 1 : 0,
          rot0: Math.random() * Math.PI * 2,
          spin: (Math.random() - 0.5) * 5.0,
          x: chest.x + (Math.random() - 0.5) * 28,
          y: chest.y + (Math.random() - 0.5) * 44,
          z,
          vx,
          vy,
          gravity: 660,
          drag: 0.972,
          r: ((1.0 + Math.random() * 1.55) / Math.max(0.7, z)),
          alpha: 0.72 + Math.random() * 0.24,
          age: 0,
          life: 0.52 + Math.random() * 0.42,
          groundY: Math.max(GROUND_Y - 66, Math.min(GROUND_Y + 60, groundY)),
          leaveDecal: false,
          decalSizeMul: decalSizeMul * 0.65,
        });
      }
    }
    const maxPool = Math.round(480 + Math.max(0, pScale) * 320);
    if (this.combatParticles.length > maxPool) {
      this.combatParticles.splice(0, this.combatParticles.length - maxPool);
    }
  }

  _spawnDotBurst(vis, kind, count = 1) {
    if (!vis) return;
    const pScale = this.vfx.bloodParticleScale ?? 1.0;
    const actualCount = kind === "bleed"
      ? (pScale <= 0.01 ? 0 : Math.max(1, Math.round(count * Math.max(1.0, pScale * 1.5))))
      : count;
    const chest = this._resolveUnitAnchor(vis, "fxchest");
    for (let i = 0; i < actualCount; i++) {
      const z = 0.88 + Math.random() * 0.24;
      if (kind === "bleed") {
        this.combatParticles.push({
          kind: "bleed",
          rgb: this._pickBloodColor(false),
          shape: Math.floor(Math.random() * 6),
          tone: Math.random() < 0.45 ? 1 : 0,
          rot0: (Math.random() - 0.5) * 0.6,
          spin: (Math.random() - 0.5) * 2.5,
          x: chest.x + (Math.random() - 0.5) * 56 * vis.scaleMul,
          y: chest.y + (Math.random() - 0.5) * 84 * vis.scaleMul,
          z,
          vx: (Math.random() - 0.5) * 28,
          vy: 15 + Math.random() * 42,
          gravity: 540,
          r: (1.7 + Math.random() * 2.0) / z,
          alpha: 0.82 + Math.random() * 0.14,
          age: 0,
          life: 0.9 + Math.random() * 0.4,
          groundY: vis.y + (z - 1.0) * 30 + (Math.random() - 0.5) * 8,
          leaveDecal: Math.random() < 0.28 / Math.max(1.0, Math.sqrt(pScale)),
          decalSizeMul: 0.58,
        });
      } else {
        const isDrip = Math.random() < 0.35;
        this.combatParticles.push({
          kind: isDrip ? "blight_drip" : "blight",
          rgb: this._pickBlightColor(isDrip),
          x: chest.x + (Math.random() - 0.5) * 66 * vis.scaleMul,
          y: chest.y + (Math.random() - 0.5) * 100 * vis.scaleMul,
          z,
          vx: (Math.random() - 0.5) * (isDrip ? 24 : 38),
          vy: isDrip ? (12 + Math.random() * 35) : (-26 - Math.random() * 52),
          gravity: isDrip ? 420 : -14,
          r: (isDrip ? 2.0 + Math.random() * 1.8 : 2.4 + Math.random() * 3.6) / z,
          alpha: isDrip ? 0.78 : 0.55,
          age: 0,
          life: isDrip ? 0.85 : (0.75 + Math.random() * 0.65),
          groundY: vis.y + (z - 1.0) * 28,
          leaveDecal: isDrip && Math.random() < 0.25,
          decalSizeMul: 0.58,
          phase: Math.random() * Math.PI * 2,
        });
      }
    }
    const maxPool = Math.round(480 + Math.max(0, pScale) * 320);
    if (this.combatParticles.length > maxPool) {
      this.combatParticles.splice(0, this.combatParticles.length - maxPool);
    }
  }

  /**
   * Massive highlighted Deathblow blood eruption: extra-abundant vivid crimson droplets that linger
   * dramatically through the B&W freeze-frame and fade out gradually over 1.8–2.8 seconds!
   */
  _spawnDeathblowBloodBurst(attackerVis, victimVis) {
    if (!victimVis) return;
    const pScale = Math.max(0.25, this.vfx.bloodParticleScale ?? 1.0);
    const chest = this._resolveUnitAnchor(victimVis, "fxchest");
    const dirX = attackerVis ? (victimVis.x >= attackerVis.x ? 1 : -1) : (victimVis.isEnemy ? 1 : -1);
    // 1. Unique Deathblow high-speed backward arterial gush jets (drawn in "back" layer behind the black silhouette!)
    // Very long, moderate directional cone spread (~40°), vivid crimson red for razor-sharp silhouette tension.
    const gushCount = Math.max(14, Math.min(54, Math.round(28 * pScale)));
    const baseBackAng = dirX > 0 ? -0.14 : (Math.PI + 0.14);
    for (let i = 0; i < gushCount; i++) {
      const z = 0.78 + Math.random() * 0.44;
      // Moderate spread: centered cone with a few outer accent whips
      const norm = (i + 0.5) / gushCount - 0.5; // -0.5 .. 0.5
      const spread = norm * 0.62 + (Math.random() - 0.5) * 0.16; // ~±22° moderate cone
      const ang = baseBackAng + spread;
      const isPrimary = i % 3 !== 0;
      const speed = ((isPrimary ? 1350 : 1850) + Math.random() * (isPrimary ? 1150 : 1350)) / z;
      const originX = chest.x + dirX * (6 + Math.random() * 14) + (Math.random() - 0.5) * 14;
      const originY = chest.y + (Math.random() - 0.5) * 52;
      const initReach = (isPrimary ? 78 : 115) + Math.random() * 72;
      const headX = originX + Math.cos(ang) * initReach;
      const headY = originY + Math.sin(ang) * initReach;
      const rCol = Math.round((isPrimary ? 198 : 225) + Math.random() * 30);
      const gCol = Math.round(8 + Math.random() * 14);
      const bCol = Math.round(14 + Math.random() * 16);

      this.combatParticles.push({
        kind: "deathblow_blood",
        bloodClass: "gush",
        highlight: true,
        rgb: `${rCol}, ${gCol}, ${bCol}`,
        tipRgb: `${Math.min(255, rCol + 26)}, ${Math.min(72, gCol + 24)}, ${Math.min(78, bCol + 20)}`,
        x: headX,
        y: headY,
        tailX: originX,
        tailY: originY,
        ctrlX: (originX + headX) * 0.5,
        ctrlY: (originY + headY) * 0.5,
        bow: (Math.random() - 0.5) * 26,
        maxLen: (isPrimary ? 340 : 460) + Math.random() * 190,
        z,
        vx: Math.cos(ang) * speed,
        vy: Math.sin(ang) * speed - (40 + Math.random() * 90),
        gravity: (isPrimary ? 175 : 120) + Math.random() * 130,
        drag: isPrimary ? 0.942 : 0.952,
        r: ((isPrimary ? 4.4 : 2.5) + Math.random() * (isPrimary ? 3.8 : 1.9)) / z,
        alpha: (isPrimary ? 0.88 : 0.78) + Math.random() * 0.12,
        age: 0,
        life: (isPrimary ? 0.92 : 0.74) + Math.random() * 0.58,
        groundY: GROUND_Y + 999,
        leaveDecal: false,
        decalSizeMul: 1.0,
      });
    }

    // 2. Supporting Deathblow crimson droplets, mist & micro-specks
    const count = Math.max(24, Math.min(340, Math.round(112 * pScale)));
    const decalProb = Math.min(0.82, 0.72 / Math.max(1.0, Math.sqrt(pScale)));
    for (let i = 0; i < count; i++) {
      const z = 0.68 + Math.random() * 0.62;
      const roll = Math.random();
      const bloodClass = roll < 0.18 ? "mist" : (roll < 0.58 ? "drop" : "speck");
      const isRadial = i % 3 === 0;
      const ang = isRadial
        ? (Math.random() * Math.PI * 2)
        : ((Math.random() - 0.35) * 1.45 + (dirX > 0 ? 0 : Math.PI));
      const rCol = Math.round(162 + Math.random() * 68);
      const gCol = Math.round(8 + Math.random() * 16);
      const bCol = Math.round(12 + Math.random() * 18);

      if (bloodClass === "mist") {
        const speed = (185 + Math.random() * 310) / z;
        this.combatParticles.push({
          kind: "deathblow_blood",
          bloodClass: "mist",
          highlight: true,
          rgb: `${rCol}, ${gCol}, ${bCol}`,
          shape: Math.floor(Math.random() * 3),
          tone: 1,
          rot0: Math.random() * Math.PI * 2,
          spin: (Math.random() - 0.5) * 1.3,
          x: chest.x + (Math.random() - 0.5) * 44,
          y: chest.y + (Math.random() - 0.5) * 62,
          z,
          vx: Math.cos(ang) * speed,
          vy: Math.sin(ang) * speed - (65 + Math.random() * 125),
          gravity: 45,
          drag: 0.968,
          r: (26 + Math.random() * 34) / z,
          alpha: 0.44 + Math.random() * 0.18,
          age: 0,
          life: 1.65 + Math.random() * 1.0,
          groundY: GROUND_Y + 999,
          leaveDecal: false,
          decalSizeMul: 1.2,
        });
      } else if (bloodClass === "drop") {
        const speed = (150 + Math.random() * 410) / z;
        const groundY = victimVis.y + (z - 1.0) * 48 + (Math.random() - 0.5) * 14;
        this.combatParticles.push({
          kind: "deathblow_blood",
          bloodClass: "drop",
          highlight: true,
          rgb: `${rCol}, ${gCol}, ${bCol}`,
          shape: Math.floor(Math.random() * 3),
          tone: 2,
          rot0: (Math.random() - 0.5) * 0.45,
          spin: (Math.random() - 0.5) * 2.2,
          x: chest.x + (Math.random() - 0.5) * 38,
          y: chest.y + (Math.random() - 0.5) * 58,
          z,
          vx: Math.cos(ang) * speed,
          vy: Math.sin(ang) * speed - (95 + Math.random() * 185),
          gravity: 540 + Math.random() * 260,
          drag: 0.986,
          r: (3.2 + Math.random() * 4.4) / z,
          alpha: 0.94 + Math.random() * 0.06,
          age: 0,
          life: 1.85 + Math.random() * 1.1,
          groundY: Math.max(GROUND_Y - 36, Math.min(GROUND_Y + 32, groundY)),
          leaveDecal: Math.random() < decalProb,
          decalSizeMul: 1.45 + Math.random() * 0.65,
        });
      } else {
        const speed = (190 + Math.random() * 520) / z;
        const groundY = victimVis.y + (z - 1.0) * 48 + (Math.random() - 0.5) * 14;
        this.combatParticles.push({
          kind: "deathblow_blood",
          bloodClass: "speck",
          highlight: true,
          rgb: `${rCol}, ${gCol}, ${bCol}`,
          shape: Math.floor(Math.random() * 6),
          tone: 2,
          rot0: Math.random() * Math.PI * 2,
          spin: (Math.random() - 0.5) * 5.2,
          x: chest.x + (Math.random() - 0.5) * 42,
          y: chest.y + (Math.random() - 0.5) * 64,
          z,
          vx: Math.cos(ang) * speed,
          vy: Math.sin(ang) * speed - (80 + Math.random() * 195),
          gravity: 390 + Math.random() * 220,
          drag: 0.976,
          r: (1.2 + Math.random() * 1.8) / z,
          alpha: 0.86 + Math.random() * 0.14,
          age: 0,
          life: 1.45 + Math.random() * 0.95,
          groundY: Math.max(GROUND_Y - 36, Math.min(GROUND_Y + 32, groundY)),
          leaveDecal: false,
          decalSizeMul: 1.0,
        });
      }
    }
    const maxPool = Math.round(480 + Math.max(0, pScale) * 320);
    if (this.combatParticles.length > maxPool) {
      this.combatParticles.splice(0, this.combatParticles.length - maxPool);
    }
  }

  /**
   * High-velocity backward directional spray burst on CRIT & DEATHBLOW (shooting far behind hit point!).
   * On Deathblow, rendered blazing pure white-hot; on Crit, fiery crimson-gold & dark blood streaks.
   */
  /**
   * Expanding backward silhouette shockwave copies on CRIT & DEATHBLOW:
   * Duplicates the struck character's Spine silhouette behind them, scaling up & launching backward!
   */
  _spawnShockwaveGhost(attackerVis, targetVis, isDeathblow = false) {
    if (!targetVis || !targetVis.spine) return;
    const dirX = attackerVis ? (targetVis.x >= attackerVis.x ? 1 : -1) : (targetVis.isEnemy ? 1 : -1);
    const waves = isDeathblow ? 3 : 2;
    for (let i = 0; i < waves; i++) {
      this.shockwaveGhosts.push({
        uid: targetVis.uid,
        startX: targetVis.x + targetVis.lungeOffsetX,
        startY: targetVis.y,
        baseScale: HERO_SCALE * targetVis.scaleMul,
        flipX: targetVis.isEnemy,
        dirX,
        isDeathblow,
        delay: i * 0.055,
        age: -i * 0.055,
        life: isDeathblow ? 0.44 : 0.34,
        maxScaleMul: isDeathblow ? (1.58 + i * 0.18) : (1.38 + i * 0.14),
        pushDist: isDeathblow ? (165 + i * 48) : (115 + i * 32),
      });
    }
  }

  _updateArenaCritters(dt) {
    this._critterSpawnTimer -= dt;
    if (this._critterSpawnTimer <= 0 && this.arenaCritters.length < 2 && !this.closeupActive) {
      this._critterSpawnTimer = 5.5 + Math.random() * 8.5;
      if (Math.random() < 0.58) {
        // Scurrying arena rat along the dirt pit floor
        const fromLeft = Math.random() < 0.5;
        const z = 0.78 + Math.random() * 0.55;
        const y = GROUND_Y - 46 + (1.33 - z) * 145;
        this.arenaCritters.push({
          kind: "rat",
          x: fromLeft ? -35 : STAGE_W + 35,
          y: Math.max(GROUND_Y - 50, Math.min(GROUND_Y + 42, y)),
          dir: fromLeft ? 1 : -1,
          z,
          speed: (95 + Math.random() * 75) / z,
          pauseTimer: 0,
          pauseCooldown: 2.0 + Math.random() * 3.0,
          phase: Math.random() * Math.PI * 2,
        });
      } else {
        // Descending dungeon spider on a glistening silk thread from the upper rafters
        const onLeft = Math.random() < 0.5;
        const x = onLeft ? (95 + Math.random() * 310) : (STAGE_W - 405 + Math.random() * 310);
        this.arenaCritters.push({
          kind: "spider",
          x,
          y: -18,
          targetY: 115 + Math.random() * 175,
          state: "down",
          waitTimer: 1.4 + Math.random() * 2.2,
          speed: 55 + Math.random() * 40,
          scale: 0.72 + Math.random() * 0.42,
          phase: Math.random() * Math.PI * 2,
        });
      }
    }

    for (let i = this.arenaCritters.length - 1; i >= 0; i--) {
      const c = this.arenaCritters[i];
      c.phase += dt * 16;
      if (c.kind === "rat") {
        if (c.pauseTimer > 0) {
          c.pauseTimer -= dt;
        } else {
          c.x += c.dir * c.speed * dt;
          c.pauseCooldown -= dt;
          if (c.pauseCooldown <= 0 && c.x > 220 && c.x < STAGE_W - 220) {
            c.pauseTimer = 0.35 + Math.random() * 0.45;
            c.pauseCooldown = 99;
          }
        }
        if (c.x < -70 || c.x > STAGE_W + 70) this.arenaCritters.splice(i, 1);
      } else {
        if (c.state === "down") {
          c.y += c.speed * dt;
          if (c.y >= c.targetY) { c.y = c.targetY; c.state = "wait"; }
        } else if (c.state === "wait") {
          c.waitTimer -= dt;
          if (c.waitTimer <= 0) c.state = "up";
        } else {
          c.y -= c.speed * 1.45 * dt;
          if (c.y < -30) this.arenaCritters.splice(i, 1);
        }
      }
    }
  }

  /** Metallic cyan-gold Aegis scale-shield deflection sparks on BLOCKED hits! */
  _spawnBlockParticles(attackerVis, targetVis) {
    if (!targetVis) return;
    const chest = this._resolveUnitAnchor(targetVis, "fxchest");
    const deflectX = attackerVis ? (attackerVis.x >= targetVis.x ? 1 : -1) : (targetVis.isEnemy ? -1 : 1);
    for (let i = 0; i < 20; i++) {
      const ang = (Math.random() - 0.5) * 2.2 + (deflectX > 0 ? 0 : Math.PI);
      const speed = 140 + Math.random() * 320;
      this.combatParticles.push({
        kind: "block_spark",
        highlight: true,
        rgb: i % 3 === 0 ? "255, 224, 128" : "124, 226, 255",
        x: chest.x + deflectX * 26 + (Math.random() - 0.5) * 22,
        y: chest.y + (Math.random() - 0.5) * 60,
        z: 0.95,
        vx: Math.cos(ang) * speed,
        vy: Math.sin(ang) * speed - 60,
        gravity: 520,
        drag: 0.96,
        r: 2.2 + Math.random() * 2.6,
        alpha: 0.95,
        age: 0,
        life: 0.42 + Math.random() * 0.34,
        groundY: GROUND_Y + 40,
        leaveDecal: false,
      });
    }
  }

  _updateAmbientParticles(dt) {
    for (let i = 0; i < this.dustParticles.length; i++) {
      const p = this.dustParticles[i];
      p.phase += dt * 0.9;
      if (p.state === "settled") {
        // Resting flat on the 3D arena dirt floor until faded or kicked up by combat!
        p.settleTimer -= dt;
        if (p.settleTimer <= 0) {
          p.state = "air";
          p.x = Math.random() * STAGE_W;
          p.y = 20 + Math.random() * 140;
          p.vy = 4 + Math.random() * 10;
          p.vx = (3 + Math.random() * 11) * (Math.random() < 0.5 ? -1 : 1);
        }
        continue;
      }
      p.angle += p.vAng * dt;
      const spd = 1.0 / p.z;
      // Gentle downward settling gravity + air turbulence in 3D space
      p.vy = Math.min(24, p.vy + 14.0 * dt);
      p.x += (p.vx + Math.sin(p.phase) * 7.5) * spd * dt;
      p.y += p.vy * spd * dt;
      if (p.y >= p.floorY && p.vy > 0) {
        p.y = p.floorY;
        p.vy = 0;
        p.vx *= 0.25;
        p.state = "settled";
        p.settleTimer = 2.8 + Math.random() * 4.2;
      }
      if (p.x < -30) p.x = STAGE_W + 30;
      else if (p.x > STAGE_W + 30) p.x = -30;
    }
    for (let i = 0; i < this.groundSmoke.length; i++) {
      const s = this.groundSmoke[i];
      s.phase += dt * 0.45;
      s.x += (s.vx / s.z) * dt;
      if (s.vx > 0 && s.x - s.w * 0.5 > STAGE_W + 120) s.x = -s.w * 0.5 - 80;
      else if (s.vx < 0 && s.x + s.w * 0.5 < -120) s.x = STAGE_W + s.w * 0.5 + 80;
    }
    for (let i = 0; i < this.lightMotes.length; i++) {
      const m = this.lightMotes[i];
      m.phase += dt * m.speed;
      const spd = 1.0 / m.z;
      m.x += (m.vx + Math.cos(m.phase * 0.7) * 7.5) * spd * dt;
      m.y += m.vy * spd * dt;
      if (m.y > STAGE_H - 30) {
        m.y = 20 + Math.random() * 60;
        m.x = STAGE_W * 0.5 + (Math.random() - 0.5) * 680;
      }
    }
  }

  _updateCombatParticles(dt) {
    for (let i = this.combatParticles.length - 1; i >= 0; i--) {
      const p = this.combatParticles[i];
      p.age += dt;
      if (p.age >= p.life) {
        this.combatParticles.splice(i, 1);
        continue;
      }
      p.vy += p.gravity * dt;
      if (p.drag) {
        const dMul = Math.pow(p.drag, dt * 60);
        p.vx *= dMul;
        p.vy *= dMul;
      }
      p.x += p.vx * dt;
      p.y += p.vy * dt;
      if (p.bloodClass === "gush") {
        // Stretch ultra-long behind the high-speed head, then whip the tail forward cleanly as it ages
        const dx = p.x - p.tailX;
        const dy = p.y - p.tailY;
        const dist = Math.hypot(dx, dy);
        const ageFrac = Math.min(1, p.age / Math.max(0.05, p.life));
        const allowedLen = p.maxLen * (1.0 - Math.pow(ageFrac, 1.9) * 0.72);
        if (dist > allowedLen && dist > 1) {
          const pull = (dist - allowedLen) / dist;
          p.tailX += dx * pull;
          p.tailY += dy * pull;
        } else {
          const catchup = Math.min(1, dt * (2.6 + ageFrac * 7.8));
          p.tailX += dx * catchup;
          p.tailY += dy * catchup;
        }
        const midX = (p.x + p.tailX) * 0.5;
        const midY = (p.y + p.tailY) * 0.5;
        const perpScale = dist > 1 ? (p.bow || 0) / dist : 0;
        p.ctrlX = midX - dy * perpScale;
        p.ctrlY = midY + dx * perpScale - ageFrac * 10;
      } else if (p.kind === "blight") {
        p.x += Math.sin(p.age * 6.5 + (p.phase || 0)) * 18 * dt;
      } else if (p.vy > 0 && p.y >= p.groundY) {
        if (p.kind === "deathblow_blood") {
          // Deathblow blood droplets splash onto the floor and linger glowing before gradually fading out!
          if (p.leaveDecal && !p._decalPlaced) {
            this._addGroundDecal(p.x, p.groundY, p.z, "blood", p.decalSizeMul || 1.5);
            p._decalPlaced = true;
          }
          p.y = p.groundY;
          p.vx *= 0.82;
          p.vy = 0;
          p.gravity = 0;
        } else {
          if (p.leaveDecal) {
            this._addGroundDecal(
              p.x,
              p.groundY,
              p.z,
              p.kind === "blight_drip" ? "blight" : "blood",
              p.decalSizeMul || 0.9
            );
          }
          this.combatParticles.splice(i, 1);
        }
      }
    }
  }

  _draw() {
    this.iconHitboxes.length = 0;
    this._frameNow = performance.now();
    const ctx = this.ctx;
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    const cw = this._canvasW || STAGE_W;
    const ch = this._canvasH || STAGE_H;
    const targetW = Math.round(cw * dpr);
    const targetH = Math.round(ch * dpr);
    if (this.sceneCanvas.width !== targetW || this.sceneCanvas.height !== targetH) {
      this.sceneCanvas.width = targetW;
      this.sceneCanvas.height = targetH;
    }

    ctx.save();
    ctx.fillStyle = "#060304";
    ctx.fillRect(0, 0, this.sceneCanvas.width, this.sceneCanvas.height);

    const { scale, ox, oy } = this._getStageViewport(cw, ch);
    ctx.translate(ox * dpr, oy * dpr);
    ctx.scale(scale * dpr, scale * dpr);
    ctx.beginPath();
    ctx.rect(0, 0, STAGE_W, STAGE_H);
    ctx.clip();

    // Shared screen shake offset
    let sx = 0, sy = 0;
    if (this.shakeTime > 0) {
      sx = (Math.random() - 0.5) * 2 * this.shakeMag * (this.shakeTime / 0.4);
      sy = (Math.random() - 0.5) * 2 * this.shakeMag * (this.shakeTime / 0.4);
    }

    // Compute Battle Intro crane sweep progress (1 -> 0 with easeOutCubic)
    const introRaw = this.introDuration > 0 ? this.introTimer / this.introDuration : 0;
    const introT = introRaw > 0 ? Math.pow(introRaw, 2.4) : 0;

    // 1. 3D Cylindrical Arena Background (true WebGL perspective cylinder wall + circular pit floor)
    // Responds dynamically to battle intro crane sweep, close-up zoom/yaw/tilt, and X-axis motion blur!
    const rendered3d = this.arena3d?.render({
      camZoom: this.camZoom,
      camTilt: this.camTilt,
      camOffsetX: (this.camX - STAGE_W * 0.5) / (STAGE_W * 0.5) + (this.closeupActive ? this.closeupDir * 0.08 : 0),
      camOffsetY: (this.camY - STAGE_H * 0.5) / (STAGE_H * 0.5),
      introT,
      blurAmount: this.bgBlurAlpha,
      shadowDim: this.deathblowBgDim,
    });
    const heavyCritImpact =
      this.heavyCritImpactTimer > 0 && this.deathblowFreezeTimer <= 0 && this.deathblowHighlightTimer <= 0;

    if (rendered3d && !heavyCritImpact) {
      ctx.save();
      ctx.drawImage(rendered3d, sx * 0.85, sy * 0.85, STAGE_W, STAGE_H);
      // Warm animated arena overhead torchlight ambience
      const pulse = 0.04 + 0.025 * Math.sin(this._frameNow * 0.004);
      ctx.globalAlpha = (pulse + 0.05) * (1 - this.deathblowBgDim * 0.85);
      ctx.drawImage(this._torchGlowCanvas, STAGE_W * 0.5 - 660, 240 - 660, 1320, 1320);
      ctx.restore();
    }

    // Unified 3D Arena Foreground Camera Transform (synced with top-down intro swoop & close-up):
    ctx.save();
    const fgZoom = this.camZoom * (1.0 - introT * 0.16);
    const fgYOff = -introT * 82;
    ctx.translate(STAGE_W * 0.5 + sx, STAGE_H * 0.5 + sy + fgYOff);
    if (Math.abs(this.camTilt) > 0.0005) ctx.rotate(this.camTilt);
    ctx.scale(fgZoom, fgZoom);
    ctx.translate(-this.camX, -this.camY);

    // Fallback 2D background only if WebGL 3D cylinder isn't available
    if (!rendered3d && !heavyCritImpact) {
      this._drawBackground(ctx);
    }

    // 1b. Last-Stand dramatic rear-center backlight & subtle lone Death's Door red spotlight
    if (this.lastStandActive && this.lastStandBlend > 0.01) {
      this._drawLastStandBacklight(ctx);
    }
    if (this._loneDdBlend > 0.01 && this._loneDdUid) {
      this._drawLoneDeathsDoorSpotlight(ctx);
    }

    // 1c. Volumetric overhead light shafts, low-lying ground smoke & far/mid 3D dust/light motes (behind characters)
    if (this.vfx.ambientParticles) {
      this._drawLightShafts(ctx);
      this._drawGroundSmoke(ctx, "back");
      this._drawAmbientParticles(ctx, "back");
    }

    // 1d. Persistent perspective ground blood & blight splatter decals on the dirt floor
    if (this.vfx.combatParticles && this.groundDecals.length) {
      this._drawGroundDecals(ctx);
    }

    // 1e. Occasional scurrying dungeon rats (behind/around arena floor)
    if (this.vfx.ambientParticles && this.arenaCritters.length) {
      this._drawArenaCritters(ctx, "rat");
    }

    // 1f. Expanding backward silhouette shockwaves on CRIT / DEATHBLOW (behind struck unit!)
    if (this.shockwaveGhosts.length) {
      this._drawShockwaveGhosts(ctx);
    }

    // 2a. Guard links & AoE target '+' connectors
    this._drawGuardLinks(ctx);
    if (this.spotlightAlpha < 0.3) {
      this._drawAoeConnectors(ctx);
    }

    // 3. Draw non-spotlight units -> Deep Blackout -> Spotlight close-up duelists!
    const hasSpotlight = this.spotlightAlpha > 0.02 && this.spotlightUids.size > 0;
    const backUnits = this._backUnits;
    const frontUnits = this._frontUnits;
    backUnits.length = 0;
    frontUnits.length = 0;
    for (const v of this.unitVisuals.values()) {
      if (v.alpha <= 0.02) continue;
      if (hasSpotlight && this.spotlightUids.has(v.uid)) frontUnits.push(v);
      else backUnits.push(v);
    }

    // 3b. On-select hand-inked skill aura, behind-hero blood mist (non-spotlight) & behind-hero callouts
    if (!heavyCritImpact) {
      this._drawArmedSkillAura(ctx);
      if (!hasSpotlight && this.vfx.combatParticles && this.combatParticles.length) {
        this._drawCombatParticles(ctx, "back");
      }
      if (this.behindCallouts.length) this._drawBehindCallouts(ctx, false);
      for (let i = 0; i < backUnits.length; i++) this._drawUnit(ctx, backUnits[i], false);
    }

    // GPU-fast selective B&W desaturation ONLY on the background & backUnits (zero ctx.filter stall!):
    // Everything drawn below (DEATH BLOW! title, foreground heroes, FX, particles) stays FULL COLOR!
    if (!heavyCritImpact && this.bwFadeMix > 0.005) {
      ctx.save();
      ctx.globalCompositeOperation = "saturation";
      ctx.fillStyle = `rgba(128, 128, 128, ${Math.min(1, this.bwFadeMix).toFixed(3)})`;
      ctx.fillRect(-400, -300, STAGE_W + 800, STAGE_H + 600);
      ctx.restore();
    }

    if (heavyCritImpact) {
      // Heavy CRIT (>30 DMG) Impact Frame: deep crimson backdrop, pure black foreground heroes, white FX & red blood!
      ctx.fillStyle = "#360508";
      ctx.fillRect(-400, -300, STAGE_W + 800, STAGE_H + 600);
      const impactUnits = frontUnits.length ? frontUnits : backUnits;
      for (let i = 0; i < impactUnits.length; i++) this._drawUnit(ctx, impactUnits[i], true);
    } else if (this.spotlightAlpha > 0.02) {
      // During Deathblow, tint the darkened backdrop into ominous deep blood-crimson!
      const dbBg = this.deathblowBgDim;
      const bgR = Math.round(3 + dbBg * 56);
      const bgG = Math.round(1 + dbBg * 2);
      const bgB = Math.round(2 + dbBg * 4);
      ctx.fillStyle = `rgba(${bgR}, ${bgG}, ${bgB}, ${this.spotlightAlpha.toFixed(3)})`;
      ctx.fillRect(-400, -300, STAGE_W + 800, STAGE_H + 600);

      ctx.save();
      ctx.globalAlpha = this.spotlightAlpha * 0.25;
      ctx.drawImage(this._spotlightRimCanvas, STAGE_W * 0.5 - 620, STAGE_H * 0.58 - 620, 1240, 1240);
      ctx.restore();

      // Match-ending winning Deathblow: standalone woodcut "DEATH BLOW!" behind foreground characters!
      if (this.finisherBanner?.active) {
        this._drawFinisherBannerBehindHeroes(ctx, this.finisherBanner);
      }
      if (this.behindCallouts.length) this._drawBehindCallouts(ctx, true);
      if (this.vfx.combatParticles && this.combatParticles.length) {
        this._drawCombatParticles(ctx, "back");
      }

      for (let i = 0; i < frontUnits.length; i++) this._drawUnit(ctx, frontUnits[i], true);
    }

    // 4. Bone-attached One-shot Spine FX (pure white during heavy CRIT impact frame or Deathblow — never affects stress halos!)
    const dbBlend = this.deathblowHighlightTimer > 0 ? Math.min(1.0, this.deathblowHighlightTimer / 0.72) : 0;
    const fxFilter = heavyCritImpact
      ? FILTER_DEATHBLOW_WHITE
      : (dbBlend > 0.01 ? this._lerpColorFilter(this._fxLerpFilter, FILTER_DEATHBLOW_WHITE, dbBlend) : null);
    for (const fx of this.activeFx) {
      const parentVis = this.unitVisuals.get(fx.attachUid);
      if (!parentVis) continue;
      const pt = this._resolveUnitAnchor(parentVis, fx.anchor, fx.extraOffsetY || 0);
      fx.spine.draw(ctx, pt.x, pt.y, pt.scale * (fx.scaleFactor || 1.0), pt.flipX, 1.0, fx.isStressFx ? null : fxFilter);
    }

    // 4a-4c. Foreground FX & particles (keep blood/sparks vivid red during heavy CRIT impact frame & Deathblow)
    this._forceWhiteParticles = false;
    if (this.blockShieldFx.length) {
      this._drawBlockShieldFx(ctx);
    }
    if (this.dodgeFx.length) {
      this._drawDodgeFx(ctx);
    }
    if (this.corpseSwapSplats.length) {
      this._drawCorpseSwapSplats(ctx);
    }

    // 4b. Flying combat impact splatter, continuous Bleed/Blight DoT particles & skill telegraph/outro VFX
    if (this.vfx.combatParticles && this.combatParticles.length) {
      this._drawCombatParticles(ctx, "front");
    }
    if (this.skillOutroFx.length) {
      this._drawSkillOutroFx(ctx);
    }

    // 4c. Foreground ground smoke wisps, descending spiders & 3D dust/light motes
    if (this.vfx.ambientParticles) {
      this._drawGroundSmoke(ctx, "front");
      this._drawAmbientParticles(ctx, "front");
      if (this.arenaCritters.length) this._drawArenaCritters(ctx, "spider");
    }
    this._forceWhiteParticles = false;

    // 4d. Pre-battle 3-Spotlight Debut sweeping beams over frontline heroes -> center stage!
    if (this.debutSpotlight.active) {
      this._drawDebutSpotlights(ctx);
    }

    // 5. Floating poptexts with REAL Darkest Dungeon poptext_*.png icons + lowered opacity & edge-erosion print texture!
    for (const p of this.poptexts) {
      const fadeA = Math.max(0, 1 - Math.max(0, (p.age - p.life * 0.65) / (p.life * 0.35)));
      const isNumericOnly = /^[+-]?\d+$/.test((p.text || "").trim());
      const baseOpacity = isNumericOnly ? 0.84 : 0.72;
      const a = fadeA * baseOpacity;
      if (a <= 0.01) continue;

      ctx.save();
      ctx.font = `900 ${p.size}px "Dunkel", "Cinzel", "Georgia", "Microsoft YaHei", serif`;
      const iconImg = p.iconKey ? this._imgReady(p.iconKey) : null;
      const textW = ctx.measureText(p.text).width;
      const iconW = iconImg ? Math.round(p.size * 0.92) : 0;
      const gap = iconImg ? 6 : 0;
      const totalW = iconW + gap + textW;
      const startX = p.x - totalW * 0.5;

      if (iconImg) {
        ctx.globalAlpha = a;
        ctx.drawImage(iconImg, startX, p.y - iconW * 0.82, iconW, iconW);
      }

      // Render poptext lettering into reusable offscreen stamp so destination-out edge erosion
      // eats only the text perimeter without touching the combat stage behind it
      if (typeof document !== "undefined" && this._edgeErosionPattern) {
        if (!this._poptextStampCanvas) {
          this._poptextStampCanvas = document.createElement("canvas");
          this._poptextStampCanvas.width = 560;
          this._poptextStampCanvas.height = 120;
          this._poptextStampCtx = this._poptextStampCanvas.getContext("2d");
        }
        const pc = this._poptextStampCanvas;
        const pg = this._poptextStampCtx;
        const padX = 24;
        const baseY = 78;
        const drawW = Math.min(pc.width, Math.ceil(textW + padX * 2));
        pg.clearRect(0, 0, drawW, pc.height);
        pg.save();
        pg.font = `900 ${p.size}px "Dunkel", "Cinzel", "Georgia", "Microsoft YaHei", serif`;
        pg.textAlign = "left";
        pg.lineJoin = "round";
        // Hard letterpress ink offset shadow
        pg.fillStyle = "rgba(6, 2, 2, 0.82)";
        pg.fillText(p.text, padX + 3, baseY + 4);
        pg.lineWidth = 6;
        pg.strokeStyle = p.stroke;
        pg.strokeText(p.text, padX, baseY);
        pg.fillStyle = p.color;
        pg.fillText(p.text, padX, baseY);
        if (this._printGrainPattern) {
          pg.save();
          pg.globalAlpha = 0.28;
          pg.fillStyle = this._printGrainPattern;
          pg.fillText(p.text, padX, baseY);
          pg.restore();
        }
        // Edge-hugging woodcut ink erosion along the outer perimeter of the poptext
        pg.globalCompositeOperation = "destination-out";
        pg.strokeStyle = this._edgeErosionPattern;
        pg.lineWidth = isNumericOnly ? 3.8 : 5.2;
        pg.globalAlpha = isNumericOnly ? 0.50 : 0.72;
        pg.strokeText(p.text, padX, baseY);
        pg.setLineDash([4, 3, 2, 4]);
        pg.lineWidth = isNumericOnly ? 2.4 : 3.4;
        pg.globalAlpha = isNumericOnly ? 0.36 : 0.56;
        pg.strokeText(p.text, padX + 1, baseY - 1);
        pg.restore();

        ctx.globalAlpha = a;
        ctx.drawImage(pc, 0, 0, drawW, pc.height, startX + iconW + gap - padX, p.y - baseY, drawW, pc.height);
      } else {
        ctx.globalAlpha = a;
        ctx.textAlign = "left";
        ctx.lineJoin = "round";
        ctx.fillStyle = "rgba(6, 2, 2, 0.82)";
        ctx.fillText(p.text, startX + iconW + gap + 3, p.y + 4);
        ctx.lineWidth = 6;
        ctx.strokeStyle = p.stroke;
        ctx.strokeText(p.text, startX + iconW + gap, p.y);
        ctx.fillStyle = p.color;
        ctx.fillText(p.text, startX + iconW + gap, p.y);
        if (this._printGrainPattern) {
          ctx.globalAlpha = a * 0.28;
          ctx.fillStyle = this._printGrainPattern;
          ctx.fillText(p.text, startX + iconW + gap, p.y);
        }
      }
      ctx.restore();
    }

    // 5b. Affliction / Virtue Bark Speech Bubbles & 0.4s Long-Press Activation Ring
    if (this.barkBubbles.length) {
      this._drawBarkBubbles(ctx);
    }
    if (this.holdActivate) {
      this._drawHoldActivateRing(ctx);
    }

    ctx.restore(); // end camera transform

    // 6. Top Arena Torch & Round Indicator
    ctx.save();
    ctx.globalAlpha = Math.max(0.3, 1.0 - this.spotlightAlpha * 0.65);
    this._drawArenaTorch(ctx);
    ctx.restore();

    // 7. Real Move Name Banner (overlays/movename_frame.png)
    if (this.moveBanner) {
      this._drawMoveBanner(ctx, this.moveBanner);
    }

    // 8. Vignette (dramatically deepened during Last-Stand backlight mode!) & impact flash
    ctx.drawImage(this._vignetteCanvas, 0, 0, STAGE_W, STAGE_H);
    if (this.lastStandActive && this.lastStandBlend > 0.01) {
      ctx.save();
      ctx.globalAlpha = 0.88 * this.lastStandBlend;
      ctx.drawImage(this._vignetteCanvas, 0, 0, STAGE_W, STAGE_H);
      ctx.restore();
    }

    // 8b. Full-screen blood splatter wipe hiding Deathblow Hero -> Corpse swap
    if (this.screenBloodWipe) {
      this._drawScreenBloodWipe(ctx, this.screenBloodWipe);
    }

    // 8c. Dramatic blackout cut when entering Last-Stand backlight mode
    if (this.lastStandBlackout > 0.01) {
      ctx.save();
      ctx.fillStyle = `rgba(2, 1, 2, ${Math.min(0.98, this.lastStandBlackout).toFixed(3)})`;
      ctx.fillRect(0, 0, STAGE_W, STAGE_H);
      ctx.restore();
    }

    // 8d. Feathered black circus theater curtains (opening on match start / closing on match end)
    if (this.curtainProgress < 0.999) {
      this._drawCurtains(ctx);
    }

    if (this.flashAlpha > 0.01 && this.flashColor) {
      ctx.save();
      ctx.globalAlpha = this.flashAlpha;
      ctx.fillStyle = this.flashColor;
      ctx.fillRect(0, 0, STAGE_W, STAGE_H);
      ctx.restore();
    }

    // 9. Dramatic Banner (Round / Affliction / Virtue / Deathblow / Heart Attack)
    if (this.banner) this._drawBanner(ctx, this.banner);

    // 10. Coinflip overlay
    if (this.coinflipSpine && this.coinflipTimer > 0) {
      ctx.fillStyle = "rgba(0,0,0,0.62)";
      ctx.fillRect(0, 0, STAGE_W, STAGE_H);
      this.coinflipSpine.draw(ctx, STAGE_W * 0.5, STAGE_H * 0.52, 0.95, false, 1.0);
      if (this.coinflipWinnerText) {
        ctx.save();
        ctx.font = `900 42px "Cinzel", "Georgia", "Microsoft YaHei", serif`;
        ctx.textAlign = "center";
        ctx.lineWidth = 7;
        ctx.strokeStyle = "#000";
        ctx.strokeText(this.coinflipWinnerText, STAGE_W * 0.5, STAGE_H * 0.84);
        ctx.fillStyle = "#f2cf7c";
        ctx.fillText(this.coinflipWinnerText, STAGE_W * 0.5, STAGE_H * 0.84);
        ctx.restore();
      }
    }

    ctx.restore();

    // 11. WebGL Post-Processing Pass (2-iteration separable X/Y Gaussian Bloom + Radial CA + Film Grain + Deathblow)
    if (this.postfx?.ready) {
      const ppOn = this.vfx.postProcess;
      const shakeNorm = this.shakeTime > 0 ? Math.min(1, (this.shakeTime / 0.4) * (this.shakeMag / 22)) : 0;
      // Slower, punchier ease-out CA decay (holds strong near peak instead of vanishing immediately!)
      const caSpikeNorm = this.caSpikeDuration > 0 ? Math.pow(this.caSpikeTimer / this.caSpikeDuration, 0.72) : 0;
      const caSpikeVal = this.caSpikeStrength * caSpikeNorm;
      this.postfx.render(this.sceneCanvas, {
        time: this._frameNow * 0.001,
        bloomThreshold: 0.56 - this.deathblowMix * 0.22,
        bloomKnee: 0.28,
        bloomIntensity: ppOn && this.vfx.bloom ? (0.36 + this.flashAlpha * 0.28 + (this.closeupCrit ? 0.08 : 0) + this.deathblowMix * 0.55 + (heavyCritImpact ? 0.42 : 0)) : 0,
        caAmount: ppOn && this.vfx.ca ? (0.0065 + shakeNorm * 0.026 + this.flashAlpha * 0.015 + caSpikeVal) : 0,
        grainAmount: ppOn && this.vfx.grain ? (0.028 + this.deathblowMix * 0.03 + this.bwFadeMix * 0.025 + this.stressBwMix * 0.035) : 0,
        deathblowMix: this.deathblowMix,
        bwMix: this.stressBwMix,
      });
    }
  }

  _drawBackground(ctx) {
    // Anchor slight overscale (1.06x) at (STAGE_W*0.5, GROUND_Y) so dynamic turn camera pan/tilt/shake
    // never reveals black edges while keeping the dirt floor line locked to character boots!
    ctx.save();
    ctx.translate(STAGE_W * 0.5, GROUND_Y);
    ctx.scale(1.06, 1.06);
    ctx.translate(-STAGE_W * 0.5, -GROUND_Y);
    if (this.bgImage && this.bgImage.complete && this.bgImage.naturalWidth > 0) {
      ctx.drawImage(this.bgImage, 0, 0, STAGE_W, STAGE_H);
      if (this.bgBlurAlpha > 0.004 && this._bgBlurredCanvas) {
        ctx.save();
        ctx.globalAlpha = this.bgBlurAlpha;
        ctx.drawImage(this._bgBlurredCanvas, 0, 0, STAGE_W, STAGE_H);
        ctx.restore();
      }
    } else {
      ctx.fillStyle = this._bgFallbackGrad;
      ctx.fillRect(0, 0, STAGE_W, STAGE_H);
    }

    // Subtle bottom seam fade (last 22px only) — never covers the lit perspective dirt floor!
    ctx.fillStyle = this._seamGrad;
    ctx.fillRect(0, STAGE_H - 24, STAGE_W, 24);
    ctx.restore();

    // Warm animated arena overhead torchlight ambience (cached offscreen radial glow)
    const pulse = 0.04 + 0.025 * Math.sin(this._frameNow * 0.004);
    ctx.save();
    ctx.globalAlpha = pulse + 0.05;
    ctx.drawImage(this._torchGlowCanvas, STAGE_W * 0.5 - 660, 240 - 660, 1320, 1320);
    ctx.restore();
  }

  _drawLightShafts(ctx) {
    const t = this._frameNow * 0.001;
    const flicker = 0.82 + 0.18 * Math.sin(t * 3.7) * Math.cos(t * 1.9);
    ctx.save();
    ctx.globalCompositeOperation = "lighter";
    const beams = [
      { topX: STAGE_W * 0.5 - 110, botX: STAGE_W * 0.5 - 390, topW: 90, botW: 250, alpha: 0.042 },
      { topX: STAGE_W * 0.5, botX: STAGE_W * 0.5 + Math.sin(t * 0.6) * 16, topW: 130, botW: 340, alpha: 0.056 },
      { topX: STAGE_W * 0.5 + 115, botX: STAGE_W * 0.5 + 395, topW: 90, botW: 250, alpha: 0.042 },
    ];
    for (let i = 0; i < beams.length; i++) {
      const b = beams[i];
      const grad = ctx.createLinearGradient(b.topX, 0, b.botX, GROUND_Y + 30);
      grad.addColorStop(0, `rgba(255, 188, 102, ${(b.alpha * flicker).toFixed(4)})`);
      grad.addColorStop(0.65, `rgba(255, 148, 66, ${(b.alpha * 0.42 * flicker).toFixed(4)})`);
      grad.addColorStop(1, "rgba(255, 110, 40, 0)");
      ctx.fillStyle = grad;
      ctx.beginPath();
      ctx.moveTo(b.topX - b.topW * 0.5, -30);
      ctx.lineTo(b.topX + b.topW * 0.5, -30);
      ctx.lineTo(b.botX + b.botW * 0.5, GROUND_Y + 30);
      ctx.lineTo(b.botX - b.botW * 0.5, GROUND_Y + 30);
      ctx.closePath();
      ctx.fill();
    }
    ctx.restore();
  }

  _drawGroundSmoke(ctx, layer) {
    const camOffX = this.camX - STAGE_W * 0.5;
    const isFront = layer === "front";
    ctx.save();
    for (let i = 0; i < this.groundSmoke.length; i++) {
      const s = this.groundSmoke[i];
      if (isFront ? s.z >= 0.92 : s.z < 0.92) continue;
      const invZ = 1.0 / s.z;
      const px = s.x + camOffX * (1.0 - invZ) * 0.32;
      const py = s.y + Math.sin(s.phase) * 3.5;
      const puff = this._smokePuffs[s.puff % this._smokePuffs.length];
      ctx.globalAlpha = s.alpha * (isFront ? 0.68 : 0.95) * (0.82 + 0.18 * Math.sin(s.phase));
      ctx.drawImage(puff, px - s.w * 0.5, py - s.h * 0.5, s.w, s.h);
    }
    ctx.restore();
  }

  _drawAmbientParticles(ctx, layer) {
    const camOffX = this.camX - STAGE_W * 0.5;
    const isFront = layer === "front";
    ctx.save();
    // Soft matte irregular 3D dust/ash flakes with true vanishing-point perspective depth (airborne + floor-settled!)
    const vpX = STAGE_W * 0.5;
    const vpY = STAGE_H * 0.44;
    const zoomPush = (this.camZoom - 1.0) * 0.85;
    for (let i = 0; i < this.dustParticles.length; i++) {
      const p = this.dustParticles[i];
      if (isFront ? p.z >= 0.80 : p.z < 0.80) continue;
      const invZ = 1.0 / p.z;
      // Radial perspective expansion from vanishing point as camera zooms + horizontal parallax by depth
      const perspExpand = 1.0 + zoomPush * (invZ - 0.6);
      const px = vpX + (p.x - vpX) * perspExpand + camOffX * (1.0 - invZ) * 0.65;
      const py = p.state === "settled"
        ? p.y
        : vpY + (p.y - vpY) * perspExpand;
      const sz = p.size * invZ;
      let a = p.alpha * (isFront ? 0.68 : (p.z > 1.35 ? 0.52 : 0.88));
      if (p.state === "settled") {
        a *= Math.min(1, p.settleTimer / 1.0) * 0.88;
      } else {
        a *= 0.78 + 0.22 * Math.sin(p.phase);
      }
      if (a <= 0.008) continue;
      const spr = this._dustSprites[p.sprite % this._dustSprites.length];
      ctx.save();
      ctx.translate(px, py);
      if (p.state === "settled") {
        ctx.scale(1.18, 0.30);
      } else {
        ctx.rotate(p.angle);
      }
      ctx.globalAlpha = a;
      ctx.drawImage(spr, -sz * 0.5, -sz * 0.5, sz, sz);
      ctx.restore();
    }

    // Subtle golden light motes drifting softly inside the overhead light cones
    ctx.globalCompositeOperation = "lighter";
    for (let i = 0; i < this.lightMotes.length; i++) {
      const m = this.lightMotes[i];
      if (isFront ? m.z >= 0.86 : m.z < 0.86) continue;
      const invZ = 1.0 / m.z;
      const px = m.x + camOffX * (1.0 - invZ) * 0.5;
      const py = m.y;
      const r = m.r * invZ;
      const twinkle = 0.14 + 0.34 * (0.5 + 0.5 * Math.sin(m.phase));
      ctx.fillStyle = `rgba(255, 198, 112, ${(twinkle * (isFront ? 0.45 : 0.65)).toFixed(3)})`;
      ctx.beginPath();
      ctx.arc(px, py, r, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();
  }

  _drawGroundDecals(ctx) {
    ctx.save();
    for (let i = 0; i < this.groundDecals.length; i++) {
      const d = this.groundDecals[i];
      const stamps = d.kind === "blight" ? this._blightStamps : this._bloodStamps;
      const img = stamps[d.stamp % stamps.length];
      ctx.save();
      ctx.translate(d.x, d.y);
      ctx.rotate(d.angle);
      ctx.globalAlpha = d.alpha;
      ctx.drawImage(img, -d.rx, -d.ry, d.rx * 2, d.ry * 2);
      ctx.restore();
    }
    ctx.restore();
  }

  _buildPrintGrainPattern() {
    if (typeof document === "undefined") return null;
    const c = document.createElement("canvas");
    c.width = 96;
    c.height = 96;
    const g = c.getContext("2d");
    if (!g) return null;
    // Woodcut diagonal hatching + letterpress ink speckles
    g.clearRect(0, 0, 96, 96);
    g.strokeStyle = "rgba(8, 4, 4, 0.42)";
    g.lineWidth = 1;
    for (let x = -96; x < 192; x += 6) {
      g.beginPath();
      g.moveTo(x, 0);
      g.lineTo(x + 96, 96);
      g.stroke();
    }
    let seed = 1337;
    const rnd = () => {
      seed = (seed * 16807) % 2147483647;
      return (seed - 1) / 2147483646;
    };
    for (let i = 0; i < 420; i++) {
      const px = rnd() * 96;
      const py = rnd() * 96;
      const r = 0.5 + rnd() * 1.4;
      g.fillStyle = rnd() < 0.72 ? "rgba(6, 2, 2, 0.55)" : "rgba(245, 232, 204, 0.22)";
      g.fillRect(px, py, r, r);
    }
    return this.ctx ? this.ctx.createPattern(c, "repeat") : g.createPattern(c, "repeat");
  }

  _buildEdgeErosionPattern() {
    if (typeof document === "undefined") return null;
    const c = document.createElement("canvas");
    c.width = 128;
    c.height = 128;
    const g = c.getContext("2d");
    if (!g) return null;
    g.clearRect(0, 0, 128, 128);
    // Organic woodblock / acid-etched edge-erosion mask (used with destination-out along glyph perimeters)
    let seed = 9187;
    const rnd = () => {
      seed = (seed * 16807) % 2147483647;
      return (seed - 1) / 2147483646;
    };
    // Irregular dry-brush gouges and notches
    for (let i = 0; i < 190; i++) {
      const px = rnd() * 128;
      const py = rnd() * 128;
      const rx = 1.1 + rnd() * 4.6;
      const ry = 0.7 + rnd() * 2.8;
      const ang = rnd() * Math.PI;
      g.fillStyle = `rgba(0, 0, 0, ${(0.55 + rnd() * 0.45).toFixed(2)})`;
      g.beginPath();
      g.ellipse(px, py, rx, ry, ang, 0, Math.PI * 2);
      g.fill();
    }
    // Fine paper-fiber pitting speckles
    for (let i = 0; i < 380; i++) {
      const px = rnd() * 128;
      const py = rnd() * 128;
      const r = 0.6 + rnd() * 1.9;
      g.fillStyle = `rgba(0, 0, 0, ${(0.45 + rnd() * 0.55).toFixed(2)})`;
      g.fillRect(px, py, r, r);
    }
    return this.ctx ? this.ctx.createPattern(c, "repeat") : g.createPattern(c, "repeat");
  }

  _drawPrintedTypography(ctx, text, opts = {}) {
    const fontSize = opts.fontSize || 104;
    const topCol = opts.topColor || "#f4e6c8";
    const midCol = opts.midColor || "#d44236";
    const botCol = opts.botColor || "#6e1014";
    const stretchX = opts.stretchX ?? 0.72;
    const stretchY = opts.stretchY ?? 1.56;
    const skewX = opts.skewX ?? -0.24; // Aggressive dramatic slant
    const dissolve = opts.dissolve ?? 0;
    const edgeErosion = opts.edgeErosion ?? 0;

    // Render into a reusable offscreen stamp when applying edge erosion or dissolving
    // so destination-out ink erosion eats away ONLY the typography without touching the scene behind it!
    if ((dissolve > 0.005 || edgeErosion > 0.005) && typeof document !== "undefined") {
      if (!this._calloutStampCanvas) {
        this._calloutStampCanvas = document.createElement("canvas");
        this._calloutStampCanvas.width = 1680;
        this._calloutStampCanvas.height = 520;
        this._calloutStampCtx = this._calloutStampCanvas.getContext("2d");
      }
      const sc = this._calloutStampCanvas;
      const sg = this._calloutStampCtx;
      sg.clearRect(0, 0, sc.width, sc.height);
      sg.save();
      sg.translate(sc.width * 0.5, sc.height * 0.5);
      this._drawPrintedTypography(sg, text, { ...opts, dissolve: 0, edgeErosion: 0 });
      sg.restore();

      // 1. Permanent edge-hugging ink erosion along letter perimeters (woodcut / distressed print edges)
      if (edgeErosion > 0.005 && this._edgeErosionPattern) {
        sg.save();
        sg.translate(sc.width * 0.5, sc.height * 0.5);
        sg.transform(stretchX, -0.055, skewX, stretchY, 0, 0);
        sg.font = `900 ${fontSize}px "Dunkel", "Impact", "Cinzel", "Arial Narrow", "Georgia", serif`;
        sg.textAlign = "center";
        sg.textBaseline = "middle";
        sg.lineJoin = "round";
        sg.globalCompositeOperation = "destination-out";

        const chars = Array.from(text);
        const widths = chars.map((ch) => sg.measureText(ch).width * 0.96);
        const totalW = widths.reduce((a, b) => a + b, 0);
        const baseStroke = opts.strokeWidth ?? 10;

        let cursorX = -totalW * 0.5;
        for (let i = 0; i < chars.length; i++) {
          const ch = chars[i];
          const cw = widths[i];
          const chCenter = cursorX + cw * 0.5;
          const isEdge = i === 0 || i === chars.length - 1 || ch === "!";
          const yScale = isEdge ? 1.12 : (i % 2 === 0 ? 1.03 : 0.95);
          const yOff = ((i * 37) % 5 - 2) * 2.2;
          const rot = (((i * 53) % 7) - 3) * 0.012;

          sg.save();
          sg.translate(chCenter, yOff);
          sg.rotate(rot);
          sg.scale(1.0, yScale);

          // Outer ragged perimeter bite
          sg.strokeStyle = this._edgeErosionPattern;
          sg.lineWidth = Math.max(8, baseStroke * (1.35 + edgeErosion * 0.95));
          sg.globalAlpha = Math.min(1, 0.56 + edgeErosion * 0.38);
          sg.strokeText(ch, 0, 0);

          // Secondary broken/chipped edge pass for irregular hand-carved contour
          sg.setLineDash([11, 7, 4, 8]);
          sg.lineWidth = Math.max(5, baseStroke * (0.8 + edgeErosion * 0.55));
          sg.globalAlpha = Math.min(1, 0.45 + edgeErosion * 0.40);
          sg.strokeText(ch, 2.2, -1.8);
          sg.restore();
          cursorX += cw;
        }

        // Light dry-ink micro-chips scattered across the eroded stamp
        let eSeed = 6131 + text.length * 131;
        const eRnd = () => {
          eSeed = (eSeed * 16807) % 2147483647;
          return (eSeed - 1) / 2147483646;
        };
        const chipCount = Math.floor(42 + edgeErosion * 75);
        for (let i = 0; i < chipCount; i++) {
          const cx = (eRnd() - 0.5) * (totalW * 1.06);
          const cy = (eRnd() - 0.5) * (fontSize * 1.15);
          const rx = 1.5 + eRnd() * 6.5 * edgeErosion;
          const ry = 1.0 + eRnd() * 4.2 * edgeErosion;
          sg.fillStyle = `rgba(0, 0, 0, ${(0.35 + eRnd() * 0.5).toFixed(2)})`;
          sg.beginPath();
          sg.ellipse(cx, cy, rx, ry, eRnd() * Math.PI, 0, Math.PI * 2);
          sg.fill();
        }
        sg.restore();
      }

      // 2. Fade-out dissolve blotches (destination-out)
      if (dissolve > 0.005) {
        sg.save();
        sg.globalCompositeOperation = "destination-out";
        let seed = 4211 + text.length * 97;
        const rnd = () => {
          seed = (seed * 16807) % 2147483647;
          return (seed - 1) / 2147483646;
        };
        const holeCount = Math.floor(28 + dissolve * 195);
        for (let i = 0; i < holeCount; i++) {
          const hx = 90 + rnd() * (sc.width - 180);
          const hy = 30 + rnd() * (sc.height - 60);
          const hr = (4 + rnd() * 18) * (0.35 + dissolve * 1.65);
          sg.fillStyle = `rgba(0, 0, 0, ${(0.55 + dissolve * 0.45).toFixed(2)})`;
          sg.beginPath();
          sg.ellipse(hx, hy, hr * (0.7 + rnd() * 0.8), hr * (0.5 + rnd() * 0.7), rnd() * Math.PI, 0, Math.PI * 2);
          sg.fill();
        }
        sg.restore();
      }

      ctx.save();
      ctx.globalAlpha *= dissolve > 0.005 ? Math.max(0, 1 - Math.pow(dissolve, 1.85)) : 1;
      ctx.drawImage(sc, -sc.width * 0.5, -sc.height * 0.5);
      ctx.restore();
      return;
    }

    ctx.save();
    // Exaggerated tall vertically stretched & aggressively slanted poster/woodcut transform
    ctx.transform(stretchX, -0.055, skewX, stretchY, 0, 0);
    ctx.font = `900 ${fontSize}px "Dunkel", "Impact", "Cinzel", "Arial Narrow", "Georgia", serif`;
    ctx.textAlign = "center";
    ctx.textBaseline = "middle";

    // Measure individual characters so we can give them wild hand-carved uneven height & rhythm
    const chars = Array.from(text);
    const widths = chars.map((ch) => ctx.measureText(ch).width * 0.96);
    const totalW = widths.reduce((a, b) => a + b, 0);
    const halfH = fontSize * 0.54;
    const grad = ctx.createLinearGradient(0, -halfH, 0, halfH);
    grad.addColorStop(0, topCol);
    grad.addColorStop(0.46, midCol);
    grad.addColorStop(1, botCol);

    let cursorX = -totalW * 0.5;
    for (let i = 0; i < chars.length; i++) {
      const ch = chars[i];
      const cw = widths[i];
      const chCenter = cursorX + cw * 0.5;
      // Subtle wild poster rhythm: endpoints & exclamation slightly taller, slight vertical stagger
      const isEdge = i === 0 || i === chars.length - 1 || ch === "!";
      const yScale = isEdge ? 1.12 : (i % 2 === 0 ? 1.03 : 0.95);
      const yOff = ((i * 37) % 5 - 2) * 2.2;
      const rot = (((i * 53) % 7) - 3) * 0.012;

      ctx.save();
      ctx.translate(chCenter, yOff);
      ctx.rotate(rot);
      ctx.scale(1.0, yScale);

      // Printed fill (+ optional crisp outer stroke) + woodcut/halftone ink grain inside the glyph
      if (opts.strokeColor) {
        ctx.lineJoin = "round";
        ctx.lineWidth = opts.strokeWidth ?? 10;
        ctx.strokeStyle = opts.strokeColor;
        ctx.strokeText(ch, 0, 0);
      }
      ctx.fillStyle = grad;
      ctx.fillText(ch, 0, 0);
      if (this._printGrainPattern) {
        ctx.save();
        ctx.globalAlpha = opts.grainAlpha ?? 0.44;
        ctx.fillStyle = this._printGrainPattern;
        ctx.fillText(ch, 0, 0);
        ctx.restore();
      }
      ctx.restore();
      cursorX += cw;
    }
    ctx.restore();
  }

  _spawnBehindUnitCallout(vis, text, style = "stun") {
    if (!vis || !text) return;
    // All non-DEATH-BLOW callouts use monumental printed black ink!
    const styles = {
      block: {
        topColor: "#141212",
        midColor: "#080707",
        botColor: "#000000",
        fontSize: 210,
        tilt: -0.04,
      },
      riposte: {
        topColor: "#141212",
        midColor: "#080707",
        botColor: "#000000",
        fontSize: 204,
        tilt: 0.035,
      },
      stun: {
        topColor: "#141212",
        midColor: "#080707",
        botColor: "#000000",
        fontSize: 222,
        tilt: -0.035,
      },
      marked: {
        topColor: "#141212",
        midColor: "#080707",
        botColor: "#000000",
        fontSize: 204,
        tilt: -0.04,
      },
    };
    const st = styles[style] || styles.stun;
    for (let i = this.behindCallouts.length - 1; i >= 0; i--) {
      if (this.behindCallouts[i].text === text && this.behindCallouts[i].age < 0.25) {
        return;
      }
    }
    this.behindCallouts.push({
      uid: vis.uid,
      text,
      topColor: st.topColor,
      midColor: st.midColor,
      botColor: st.botColor,
      fontSize: st.fontSize,
      tilt: st.tilt,
      age: 0,
      life: 1.32,
    });
    if (this.behindCallouts.length > 6) {
      this.behindCallouts.shift();
    }
  }

  _drawBehindCallouts(ctx, isFrontLayer) {
    const hasSpotlight = this.spotlightAlpha > 0.02 && this.spotlightUids.size > 0;
    // Larger & positioned slightly lower behind the foreground heroes' torsos/shoulders
    const cx = this.camX || STAGE_W * 0.5;
    const cy = (this.camY || STAGE_H * 0.5) - 16;
    for (let i = 0; i < this.behindCallouts.length; i++) {
      const c = this.behindCallouts[i];
      const inFront = hasSpotlight && (this.spotlightUids.has(c.uid) || this.closeupActive);
      if (inFront !== isFrontLayer) continue;
      const stampT = Math.min(1.0, c.age / 0.15);
      const scale = stampT < 0.72
        ? (1.56 - 0.62 * (stampT / 0.72))
        : (0.94 + 0.06 * ((stampT - 0.72) / 0.28));
      const dissolveStart = c.life * 0.56;
      const dissolveT = c.age > dissolveStart
        ? Math.min(1.0, (c.age - dissolveStart) / (c.life - dissolveStart))
        : 0;
      const alpha = Math.min(0.62, stampT * 0.90);
      if (alpha <= 0.01 || dissolveT >= 0.99) continue;

      ctx.save();
      ctx.translate(cx, cy - Math.min(14, c.age * 10));
      ctx.rotate(c.tilt);
      ctx.scale(scale, scale);
      ctx.globalAlpha = alpha;
      this._drawPrintedTypography(ctx, c.text, {
        fontSize: c.fontSize,
        topColor: c.topColor,
        midColor: c.midColor,
        botColor: c.botColor,
        strokeColor: "rgba(244, 232, 206, 0.88)",
        strokeWidth: 10,
        grainAlpha: 0.48,
        edgeErosion: 0.88,
        dissolve: dissolveT,
      });
      ctx.restore();
    }
  }

  _classifySkillVfxTheme(skillDef, heroId = "") {
    if (!skillDef) return { kind: "melee", color: "#c9beac", accent: "#a88352" };
    const id = skillDef.id || skillDef.skill_id || "";
    const h = heroId || skillDef.hero_id || "";
    if (skillDef.is_transform || id === "transform") {
      return { kind: "eldritch", color: "#9c2238", accent: "#5e9e42" };
    }
    if (skillDef.is_finale || id === "heroic_end" || id === "finish_him" || (skillDef.deathblow_bonus || 0) >= 25) {
      return { kind: "finale", color: "#b82424", accent: "#d9aa58" };
    }
    if ((skillDef.heal_max || 0) > 0 || (skillDef.heal_pct || 0) > 0 || (skillDef.self_heal_max || 0) > 0
        || (skillDef.self_heal_pct || 0) > 0 || skillDef.regen || (skillDef.stress_heal || 0) > 0
        || (skillDef.party_stress_heal || 0) > 0 || h === "vestal") {
      if (h === "occultist" || h === "flagellant") {
        return { kind: "bleed", color: "#a81e26", accent: "#c96254" };
      }
      return { kind: "holy", color: "#d6b268", accent: "#efe0b6" };
    }
    if ((skillDef.guard_rounds || 0) > 0 || (skillDef.guard_me_rounds || 0) > 0
        || (skillDef.aegis_blocks || 0) > 0 || (skillDef.riposte_rounds || 0) > 0
        || id === "bolster" || id === "bulwark_of_faith" || id === "withstand" || id === "invigorating_vapours") {
      return { kind: "guard", color: "#7f9eb4", accent: "#cbb078" };
    }
    if ((skillDef.stealth_rounds || 0) > 0 || (skillDef.target_stealth_rounds || 0) > 0 || id === "shadow_fade") {
      return { kind: "stealth", color: "#4e5668", accent: "#8c96ad" };
    }
    if (skillDef.blight || h === "plague_doctor" || id === "vomit" || id === "adders_kiss" || id === "festering_vapours") {
      return { kind: "blight", color: "#5d9e2e", accent: "#9bc452" };
    }
    if (skillDef.bleed || h === "flagellant" || id === "open_vein" || id === "if_it_bleeds" || id === "slice_off" || id === "harvest") {
      return { kind: "bleed", color: "#9e1c22", accent: "#c44c46" };
    }
    if ((skillDef.stress_dmg || 0) >= 12 || skillDef.horror || h === "occultist" || id === "bellow" || id === "zealous_accusation" || id === "solo") {
      return { kind: "eldritch", color: "#6c3e9e", accent: "#b04872" };
    }
    if ((skillDef.stun_chance || 0) > 0 || (skillDef.daze_chance || 0) > 0) {
      return { kind: "stun", color: "#d4a63a", accent: "#c47424" };
    }
    if (skillDef.is_ranged || (skillDef.mark_rounds || 0) > 0 || h === "arbalest" || h === "musketeer") {
      return { kind: "ranged", color: "#c27a36", accent: "#dfc186" };
    }
    return { kind: "melee", color: "#c9beac", accent: "#a88352" };
  }

  _spawnSkillOutroBurst(vis, opts = {}) {
    if (!vis || !this.vfx.combatParticles) return;
    const kind = opts.kind || "melee";
    const color = opts.color || "#c9beac";
    const accent = opts.accent || "#a88352";
    const count = Math.min(10, opts.count ?? 8);
    const cx = vis.x + (vis.lungeOffsetX || 0) * 0.2;
    const cy = vis.y - 115 * HERO_SCALE * (vis.scaleMul || 1.0);
    const sc = vis.scaleMul || 1.0;

    // Brief hand-inked tapered brush-arc dissipation (no neon geometric circles)
    if (opts.ring !== false) {
      this.skillOutroFx.push({
        shape: "ink_arc",
        kind,
        x: cx,
        y: cy,
        r: 42 * sc,
        ang0: (vis.isEnemy ? Math.PI * 0.72 : -Math.PI * 0.35) + (Math.random() - 0.5) * 0.3,
        sweep: (vis.isEnemy ? -1 : 1) * (0.95 + Math.random() * 0.45),
        color,
        accent,
        age: 0,
        life: 0.34,
      });
    }

    for (let i = 0; i < count; i++) {
      const ang = (Math.PI * 2 * i) / count + (Math.random() - 0.5) * 0.55;
      const spd = (24 + Math.random() * 68) * sc;
      let vx = Math.cos(ang) * spd;
      let vy = Math.sin(ang) * spd - 22;
      let gravity = kind === "bleed" ? 210 : (kind === "holy" || kind === "blight" || kind === "stealth" ? -16 : 70);
      const shape = (kind === "blight" || kind === "stealth") ? "ink_wisp" : "ink_fleck";
      this.skillOutroFx.push({
        shape,
        kind,
        x: cx + (Math.random() - 0.5) * 38 * sc,
        y: cy + (Math.random() - 0.5) * 76 * sc,
        vx,
        vy,
        gravity,
        rot: Math.random() * Math.PI * 2,
        size: (shape === "ink_wisp" ? 8 + Math.random() * 10 : 2.2 + Math.random() * 3.0) * sc,
        color: i % 2 === 0 ? color : accent,
        age: 0,
        life: 0.36 + Math.random() * 0.28,
      });
    }
    if (this.skillOutroFx.length > 140) {
      this.skillOutroFx.splice(0, this.skillOutroFx.length - 140);
    }
  }

  _spawnPostSkillOutro(cast) {
    if (!cast || !this.vfx.combatParticles) return;
    const theme = this._classifySkillVfxTheme(cast.skillDef, cast.heroId);
    const actorVis = this.unitVisuals.get(cast.actorUid);
    if (actorVis && actorVis.unit?.alive) {
      this._spawnSkillOutroBurst(actorVis, {
        kind: theme.kind,
        color: theme.color,
        accent: theme.accent,
        ring: true,
        count: 14,
      });
    }
    if (Array.isArray(cast.targetUids)) {
      for (const uid of cast.targetUids) {
        if (uid === cast.actorUid) continue;
        const tv = this.unitVisuals.get(uid);
        if (tv && tv.unit?.alive && !tv.unit?.is_corpse) {
          this._spawnSkillOutroBurst(tv, {
            kind: theme.kind,
            color: theme.color,
            accent: theme.accent,
            ring: false,
            count: 7,
          });
        }
      }
    }
  }

  _updateSkillVfx(dt) {
    // 1. Update active skill telegraph & outro particles
    for (let i = this.skillOutroFx.length - 1; i >= 0; i--) {
      const p = this.skillOutroFx[i];
      p.age += dt;
      if (p.age >= p.life) {
        this.skillOutroFx.splice(i, 1);
        continue;
      }
      if (p.shape !== "ring") {
        p.x += p.vx * dt;
        p.y += p.vy * dt;
        p.vy += (p.gravity || 0) * dt;
        p.vx *= Math.pow(0.28, dt);
      }
    }

    // 2. While a skill is selected (armed), emit subtle hand-inked flecks/wisps around the hero
    if (this.vfx.combatParticles && this.armedSkill?.skillDef && !this.closeupActive && this.selectedActorUid) {
      const actorVis = this.unitVisuals.get(this.selectedActorUid);
      if (actorVis && actorVis.unit?.alive && !actorVis.unit?.is_corpse) {
        this._armedParticleTimer -= dt;
        if (this._armedParticleTimer <= 0) {
          this._armedParticleTimer = 0.13;
          const theme = this._classifySkillVfxTheme(this.armedSkill.skillDef, actorVis.unit.hero_id);
          const sc = actorVis.scaleMul || 1.0;
          const cx = actorVis.x;
          const baseY = actorVis.y - 22 * sc;
          const kind = theme.kind;
          const shape = (kind === "blight" || kind === "stealth") ? "ink_wisp" : "ink_fleck";
          this.skillOutroFx.push({
            shape,
            kind,
            x: cx + (Math.random() - 0.5) * 58 * sc,
            y: baseY - Math.random() * 125 * HERO_SCALE * sc,
            vx: (Math.random() - 0.5) * 18 * sc,
            vy: kind === "bleed" ? (8 + Math.random() * 22) : (-18 - Math.random() * 34),
            gravity: kind === "bleed" ? 95 : -10,
            rot: Math.random() * Math.PI * 2,
            size: (shape === "ink_wisp" ? 7 + Math.random() * 8 : 2.0 + Math.random() * 2.5) * sc,
            color: Math.random() < 0.6 ? theme.color : theme.accent,
            age: 0,
            life: 0.42 + Math.random() * 0.28,
          });
          if (this.skillOutroFx.length > 140) {
            this.skillOutroFx.shift();
          }
        }
      }
    }
  }

  _drawArmedSkillAura(ctx) {
    if (!this.armedSkill?.skillDef || this.closeupActive || !this.selectedActorUid) return;
    const vis = this.unitVisuals.get(this.selectedActorUid);
    if (!vis || !vis.unit?.alive || vis.unit?.is_corpse) return;
    const theme = this._classifySkillVfxTheme(this.armedSkill.skillDef, vis.unit.hero_id);
    const t = this._frameNow * 0.001;
    const breathe = 0.5 + 0.5 * Math.sin(t * 3.4);
    const sc = vis.scaleMul || 1.0;
    const cx = vis.x;
    const footY = vis.y - 3;

    ctx.save();
    // 1. Grounded hand-inked charcoal & pigment brush ring beneath the hero's boots
    ctx.save();
    ctx.translate(cx, footY);
    ctx.scale(1.0, 0.30);
    const r = (46 + breathe * 6) * sc;
    ctx.globalAlpha = 0.46 + breathe * 0.14;
    ctx.strokeStyle = "#0a0505";
    ctx.lineWidth = 7.5 * sc;
    ctx.beginPath();
    ctx.arc(0, 0, r, 0, Math.PI * 2);
    ctx.stroke();

    ctx.globalAlpha = 0.52 + breathe * 0.18;
    ctx.strokeStyle = theme.color;
    ctx.lineWidth = 3.2 * sc;
    ctx.setLineDash([26 * sc, 9 * sc, 14 * sc, 7 * sc]);
    ctx.lineDashOffset = -t * 22;
    ctx.beginPath();
    ctx.arc(0, 0, r, 0, Math.PI * 2);
    ctx.stroke();
    ctx.restore();

    // 2. Subtle flanking hand-inked brush wisps rising behind the hero's stance
    ctx.lineCap = "round";
    for (let s = -1; s <= 1; s += 2) {
      const sway = Math.sin(t * 2.8 + s * 1.3) * 8 * sc;
      const x0 = cx + s * 36 * sc;
      const y0 = footY - 8 * sc;
      const y1 = footY - (98 + breathe * 18) * HERO_SCALE * sc;
      ctx.globalAlpha = 0.32 + breathe * 0.12;
      ctx.strokeStyle = "#090404";
      ctx.lineWidth = 5.0 * sc;
      ctx.beginPath();
      ctx.moveTo(x0, y0);
      ctx.quadraticCurveTo(x0 + s * 14 * sc + sway, (y0 + y1) * 0.5, x0 + sway * 0.6, y1);
      ctx.stroke();

      ctx.globalAlpha = 0.38 + breathe * 0.16;
      ctx.strokeStyle = theme.color;
      ctx.lineWidth = 2.1 * sc;
      ctx.beginPath();
      ctx.moveTo(x0, y0 - 2 * sc);
      ctx.quadraticCurveTo(x0 + s * 13 * sc + sway, (y0 + y1) * 0.5, x0 + sway * 0.6, y1 + 4 * sc);
      ctx.stroke();
    }
    ctx.restore();
  }

  _drawSkillOutroFx(ctx) {
    ctx.save();
    for (let i = 0; i < this.skillOutroFx.length; i++) {
      const p = this.skillOutroFx[i];
      const u = Math.min(1, p.age / p.life);
      const alpha = (1 - u) * (1 - u);
      if (alpha <= 0.01) continue;
      const pCol = this._forceWhiteParticles ? "#ffffff" : p.color;

      if (p.shape === "ink_arc") {
        const curR = p.r * (0.9 + u * 0.45);
        ctx.save();
        ctx.translate(p.x, p.y);
        ctx.lineCap = "round";
        if (!this._forceWhiteParticles) {
          ctx.globalAlpha = alpha * 0.62;
          ctx.strokeStyle = "#080303";
          ctx.lineWidth = Math.max(2.0, 7.5 * (1 - u));
          ctx.beginPath();
          ctx.arc(0, 0, curR, p.ang0, p.ang0 + p.sweep * (0.45 + u * 0.55));
          ctx.stroke();
        }
        ctx.globalAlpha = alpha * 0.72;
        ctx.strokeStyle = pCol;
        ctx.lineWidth = Math.max(1.0, 3.6 * (1 - u));
        ctx.beginPath();
        ctx.arc(0, 0, curR, p.ang0 + 0.05 * Math.sign(p.sweep), p.ang0 + p.sweep * (0.45 + u * 0.55));
        ctx.stroke();
        ctx.restore();
        continue;
      }

      ctx.save();
      ctx.translate(p.x, p.y);
      if (p.shape === "ink_wisp") {
        const rr = p.size * (0.75 + u * 0.85);
        ctx.globalAlpha = alpha * 0.34;
        ctx.fillStyle = this._forceWhiteParticles ? "#ffffff" : "#120a0b";
        ctx.beginPath();
        ctx.arc(0, 0, rr * 1.15, 0, Math.PI * 2);
        ctx.fill();
        ctx.globalAlpha = alpha * 0.42;
        ctx.fillStyle = pCol;
        ctx.beginPath();
        ctx.arc(-rr * 0.12, -rr * 0.12, rr * 0.78, 0, Math.PI * 2);
        ctx.fill();
      } else {
        // Hand-inked tapered woodcut fleck (dark ink border + muted pigment core)
        ctx.rotate((p.rot || 0) + u * 1.2);
        const w = p.size * 1.8;
        const h = p.size * 0.68;
        if (!this._forceWhiteParticles) {
          ctx.globalAlpha = alpha * 0.78;
          ctx.fillStyle = "#090404";
          ctx.beginPath();
          ctx.moveTo(w + 1.4, 0);
          ctx.lineTo(0, h + 1.2);
          ctx.lineTo(-w - 1.4, 0);
          ctx.lineTo(0, -h - 1.2);
          ctx.closePath();
          ctx.fill();
        }
        ctx.globalAlpha = alpha * 0.85;
        ctx.fillStyle = pCol;
        ctx.beginPath();
        ctx.moveTo(w, 0);
        ctx.lineTo(0, h);
        ctx.lineTo(-w, 0);
        ctx.lineTo(0, -h);
        ctx.closePath();
        ctx.fill();
      }
      ctx.restore();
    }
    ctx.restore();
  }

  _drawFinisherBannerBehindHeroes(ctx, banner) {
    if (!banner || !banner.active) return;
    const t = Math.min(1.0, banner.age / 0.24);
    // Punchy woodcut stamp slam-in (1.62 -> 0.95 -> 1.0) — pure standalone typography, NO box or borders!
    const easeOut = 1 - Math.pow(1 - t, 3);
    const overshoot = t < 0.75 ? (1.62 - 0.67 * (t / 0.75)) : (0.95 + 0.05 * ((t - 0.75) / 0.25));
    const alpha = Math.min(1.0, easeOut * 1.2);

    const cx = this.camX || STAGE_W * 0.5;
    const cy = (this.camY || STAGE_H * 0.5) - 14;

    ctx.save();
    ctx.translate(cx, cy);
    ctx.rotate(-0.025);
    ctx.scale(overshoot, overshoot);
    ctx.globalAlpha = alpha;
    this._drawPrintedTypography(ctx, banner.text || "DEATH BLOW!", {
      fontSize: 216,
      topColor: "#f8ebd0",
      midColor: "#d92f26",
      botColor: "#69090d",
      grainAlpha: 0.42,
    });
    ctx.restore();
  }

  _drawCombatParticles(ctx, layer = "front") {
    const drawBackOnly = layer === "back";
    ctx.save();
    for (let i = 0; i < this.combatParticles.length; i++) {
      const p = this.combatParticles[i];
      const isMist = p.bloodClass === "mist";
      const isGush = p.bloodClass === "gush";
      const isBackParticle = isMist || isGush;
      if (drawBackOnly ? !isBackParticle : isBackParticle) continue;
      const fadeStart = isGush ? 0.42 : (p.highlight ? 0.55 : 0.65);
      const fade = Math.max(0, 1 - Math.max(0, (p.age - p.life * fadeStart) / (p.life * (1 - fadeStart))));
      const a = p.alpha * fade;
      if (a <= 0.01) continue;
      if (isGush) {
        // Unique Deathblow high-speed backward arterial gush ribbon (vivid crimson behind black silhouette)
        const dx = p.x - p.tailX;
        const dy = p.y - p.tailY;
        const len = Math.hypot(dx, dy);
        if (len < 3) continue;
        const nx = -dy / len;
        const ny = dx / len;
        const wHead = p.r * (0.85 + Math.min(0.6, len * 0.0014));
        const wMid = p.r * 0.52;
        const cx = p.ctrlX ?? (p.x + p.tailX) * 0.5;
        const cy = p.ctrlY ?? (p.y + p.tailY) * 0.5;
        const tipX = p.x + (dx / len) * (wHead * 2.2);
        const tipY = p.y + (dy / len) * (wHead * 2.2);

        const grad = ctx.createLinearGradient(p.tailX, p.tailY, tipX, tipY);
        grad.addColorStop(0, `rgba(92, 4, 8, 0)`);
        grad.addColorStop(0.22, `rgba(138, 8, 14, ${(a * 0.72).toFixed(3)})`);
        grad.addColorStop(0.68, `rgba(${p.rgb || "212, 16, 22"}, ${a.toFixed(3)})`);
        grad.addColorStop(1, `rgba(${p.tipRgb || "250, 38, 42"}, ${Math.min(1, a * 1.08).toFixed(3)})`);

        ctx.save();
        // Tapered curved arterial blood blade (needle-sharp tail -> thick surging body -> pointed leading spear)
        ctx.fillStyle = grad;
        ctx.beginPath();
        ctx.moveTo(p.tailX, p.tailY);
        ctx.quadraticCurveTo(cx + nx * wMid, cy + ny * wMid, p.x + nx * wHead, p.y + ny * wHead);
        ctx.lineTo(tipX, tipY);
        ctx.lineTo(p.x - nx * wHead, p.y - ny * wHead);
        ctx.quadraticCurveTo(cx - nx * wMid, cy - ny * wMid, p.tailX, p.tailY);
        ctx.closePath();
        ctx.fill();

        // Crisp scarlet inner spine highlight so overlapping jets stay distinct and razor-sharp
        ctx.strokeStyle = `rgba(${p.tipRgb || "255, 48, 50"}, ${(a * 0.52).toFixed(3)})`;
        ctx.lineWidth = Math.max(1.0, p.r * 0.28);
        ctx.lineCap = "round";
        ctx.beginPath();
        ctx.moveTo(p.tailX + dx * 0.32, p.tailY + dy * 0.32);
        ctx.quadraticCurveTo(cx, cy, tipX, tipY);
        ctx.stroke();

        // Detached trailing arterial droplets whipping off the tip
        const drop1X = tipX + (dx / len) * (8 + p.r * 2.4);
        const drop1Y = tipY + (dy / len) * (8 + p.r * 2.4);
        ctx.fillStyle = `rgba(${p.tipRgb || "245, 32, 38"}, ${(a * 0.85).toFixed(3)})`;
        ctx.beginPath();
        ctx.ellipse(drop1X, drop1Y, Math.max(2.2, p.r * 1.25), Math.max(1.1, p.r * 0.36), Math.atan2(dy, dx), 0, Math.PI * 2);
        ctx.fill();
        ctx.restore();
        continue;
      }
      if (p.kind === "blight") {
        ctx.fillStyle = `rgba(${p.rgb || "96, 184, 34"}, ${a.toFixed(3)})`;
        ctx.beginPath();
        ctx.arc(p.x, p.y, p.r, 0, Math.PI * 2);
        ctx.fill();
      } else if (p.kind === "blight_drip") {
        ctx.fillStyle = `rgba(${p.rgb || "74, 152, 24"}, ${a.toFixed(3)})`;
        ctx.beginPath();
        ctx.ellipse(p.x, p.y, p.r * 0.75, p.r * 1.45, 0, 0, Math.PI * 2);
        ctx.fill();
      } else if (p.kind === "block_spark") {
        const ang = Math.atan2(p.vy, p.vx);
        ctx.save();
        ctx.translate(p.x, p.y);
        ctx.rotate(ang);
        ctx.globalCompositeOperation = "lighter";
        ctx.fillStyle = `rgba(${p.rgb || "124, 226, 255"}, ${a.toFixed(3)})`;
        ctx.beginPath();
        ctx.moveTo(p.r * 2.6, 0);
        ctx.lineTo(0, p.r * 0.7);
        ctx.lineTo(-p.r * 1.8, 0);
        ctx.lineTo(0, -p.r * 0.7);
        ctx.closePath();
        ctx.fill();
        ctx.restore();
      } else {
        const isWhiteImpact = this._forceWhiteParticles || (p.whiteHot && this.deathblowHighlightTimer <= 0);
        if (isMist) {
          // 1. Large billowing aerosol blood-mist cloud ("大的血雾")
          const u = Math.min(1, p.age / p.life);
          const sz = p.r * (1.65 + u * 1.55);
          const mIdx = (p.shape ?? 0) % 3;
          const sprite = isWhiteImpact && p.kind !== "deathblow_blood"
            ? this._bloodMistWhite[mIdx]
            : this._bloodMistSprites[(p.tone ?? 0) % this._bloodMistSprites.length][mIdx];
          ctx.save();
          ctx.translate(p.x, p.y);
          ctx.rotate((p.rot0 || 0) + (p.spin || 0) * p.age);
          ctx.globalAlpha = a;
          ctx.drawImage(sprite, -sz * 0.5, -sz * 0.5, sz, sz);
          ctx.restore();
          continue;
        }
        if (p.bloodClass === "speck") {
          // 2. Tiny crisp high-speed spray-paint micro-particle ("小的血粒子")
          const speed = Math.hypot(p.vx, p.vy);
          const ang = Math.atan2(p.vy, p.vx);
          const rx = p.r * Math.min(2.6, 1.0 + speed * 0.0024);
          const ry = p.r * 0.82;
          ctx.save();
          ctx.translate(p.x, p.y);
          ctx.rotate(ang);
          ctx.globalAlpha = a;
          ctx.fillStyle = isWhiteImpact ? "#ffffff" : `rgb(${p.rgb || "132, 12, 16"})`;
          ctx.beginPath();
          ctx.ellipse(0, 0, rx, ry, 0, 0, Math.PI * 2);
          ctx.fill();
          ctx.restore();
          continue;
        }
        // 3. Cohesive heavy liquid blood teardrop ("血滴") or spray cluster
        const speed = Math.hypot(p.vx, p.vy);
        const onFloor = p.kind === "deathblow_blood" && p.gravity === 0;
        const ang = onFloor ? (p.rot0 || 0) : (Math.atan2(p.vy, p.vx) + (p.rot0 || 0) * 0.35 + (p.spin || 0) * p.age * 0.14);
        const stretch = onFloor ? 1.55 : Math.min(3.2, 1.15 + speed * 0.0042);
        const ryScale = onFloor ? 0.42 : 0.86;
        const useLiquid = p.bloodClass === "drop";
        const shapeIdx = (p.shape ?? 0) % (useLiquid ? 3 : 6);
        const sprite = useLiquid
          ? (isWhiteImpact ? this._bloodLiquidWhite[shapeIdx] : this._bloodLiquidDrops[p.tone ?? (p.highlight ? 2 : 0)][shapeIdx])
          : (isWhiteImpact ? this._bloodDropWhite[shapeIdx] : this._bloodDropSets[p.tone ?? (p.highlight ? 2 : 0)][shapeIdx]);
        const drawW = p.r * stretch * (useLiquid ? 2.6 : 3.1);
        const drawH = p.r * ryScale * 2.9;
        ctx.save();
        ctx.translate(p.x, p.y);
        ctx.rotate(ang);
        if (p.highlight) {
          ctx.save();
          ctx.globalCompositeOperation = "lighter";
          ctx.globalAlpha = a * (isWhiteImpact ? 0.82 : 0.65);
          const glowSprite = isWhiteImpact ? this._bloodDropWhite[shapeIdx] : this._bloodDropSets[2][shapeIdx];
          ctx.drawImage(glowSprite, -drawW * 0.82, -drawH * 0.82, drawW * 1.64, drawH * 1.64);
          ctx.restore();
        }
        ctx.globalAlpha = a;
        ctx.drawImage(sprite, -drawW * 0.5, -drawH * 0.5, drawW, drawH);
        ctx.restore();
      }
    }
    ctx.restore();
  }

  _drawLoneDeathsDoorSpotlight(ctx) {
    const vis = this.unitVisuals.get(this._loneDdUid);
    if (!vis || !vis.unit.alive || vis.unit.is_corpse) return;
    const t = this._frameNow * 0.001;
    const pulse = (0.86 + 0.14 * Math.sin(t * 2.8)) * this._loneDdBlend;
    const tx = vis.x + vis.lungeOffsetX;
    const ty = vis.y;
    ctx.save();
    ctx.globalCompositeOperation = "lighter";
    // Soft feathered overhead crimson spotlight cone (subtle & atmospheric, never overpowering)
    const beam = ctx.createLinearGradient(tx, -30, tx, ty + 35);
    beam.addColorStop(0, `rgba(210, 22, 28, ${(0.14 * pulse).toFixed(3)})`);
    beam.addColorStop(0.65, `rgba(185, 16, 22, ${(0.095 * pulse).toFixed(3)})`);
    beam.addColorStop(1, "rgba(150, 10, 14, 0)");
    ctx.fillStyle = beam;
    ctx.beginPath();
    ctx.moveTo(tx - 38, -30);
    ctx.lineTo(tx + 38, -30);
    ctx.lineTo(tx + 155, ty + 40);
    ctx.lineTo(tx - 155, ty + 40);
    ctx.closePath();
    ctx.fill();

    // Soft crimson floor pool beneath the lone Death's Door hero
    ctx.save();
    ctx.translate(tx, ty + 4);
    ctx.scale(1, 0.28);
    const pool = ctx.createRadialGradient(0, 0, 10, 0, 0, 145);
    pool.addColorStop(0, `rgba(205, 22, 28, ${(0.18 * pulse).toFixed(3)})`);
    pool.addColorStop(0.6, `rgba(165, 14, 18, ${(0.08 * pulse).toFixed(3)})`);
    pool.addColorStop(1, "rgba(0, 0, 0, 0)");
    ctx.fillStyle = pool;
    ctx.beginPath();
    ctx.arc(0, 0, 145, 0, Math.PI * 2);
    ctx.fill();
    ctx.restore();
    ctx.restore();
  }

  _drawLastStandBacklight(ctx) {
    const t = this._frameNow * 0.001;
    const pulse = (0.88 + 0.12 * Math.sin(t * 2.4)) * this.lastStandBlend;
    const cx = STAGE_W * 0.5;
    const cy = GROUND_Y - 125;
    ctx.save();
    ctx.globalCompositeOperation = "lighter";
    const g = ctx.createRadialGradient(cx, cy, 24, cx, cy, 560);
    g.addColorStop(0, `rgba(255, 215, 138, ${(0.38 * pulse).toFixed(3)})`);
    g.addColorStop(0.38, `rgba(235, 142, 56, ${(0.20 * pulse).toFixed(3)})`);
    g.addColorStop(1, "rgba(0, 0, 0, 0)");
    ctx.fillStyle = g;
    ctx.fillRect(cx - 560, cy - 560, 1120, 1120);
    ctx.restore();
  }

  _drawCurtains(ctx) {
    // Ease-in-out cubic opening/closing from center to both sides with a wide soft feathered inner edge
    const raw = Math.max(0, Math.min(1, this.curtainProgress));
    const open = raw < 0.5 ? 4 * raw * raw * raw : 1 - Math.pow(-2 * raw + 2, 3) / 2;
    const feather = 160;
    const halfW = STAGE_W * 0.5;
    // When open=0 -> edgeX = halfW + feather (fully opaque across center); when open=1 -> edgeX = -feather (fully off-screen)
    const leftEdge = halfW * (1 - open) + feather * (1 - open) - feather * open;
    const rightEdge = STAGE_W - leftEdge;

    ctx.save();
    // Left curtain
    if (leftEdge > -feather) {
      const solidEnd = Math.max(0, leftEdge - feather);
      if (solidEnd > 0) {
        ctx.fillStyle = "#040203";
        ctx.fillRect(0, 0, solidEnd, STAGE_H);
      }
      const lg = ctx.createLinearGradient(leftEdge - feather, 0, leftEdge, 0);
      lg.addColorStop(0, "rgba(4, 2, 3, 1)");
      lg.addColorStop(1, "rgba(4, 2, 3, 0)");
      ctx.fillStyle = lg;
      ctx.fillRect(leftEdge - feather, 0, feather, STAGE_H);
    }
    // Right curtain
    if (rightEdge < STAGE_W + feather) {
      const solidStart = Math.min(STAGE_W, rightEdge + feather);
      if (solidStart < STAGE_W) {
        ctx.fillStyle = "#040203";
        ctx.fillRect(solidStart, 0, STAGE_W - solidStart, STAGE_H);
      }
      const rg = ctx.createLinearGradient(rightEdge, 0, rightEdge + feather, 0);
      rg.addColorStop(0, "rgba(4, 2, 3, 0)");
      rg.addColorStop(1, "rgba(4, 2, 3, 1)");
      ctx.fillStyle = rg;
      ctx.fillRect(rightEdge, 0, feather, STAGE_H);
    }
    ctx.restore();
  }

  _drawBlockShieldFx(ctx) {
    ctx.save();
    ctx.globalCompositeOperation = "lighter";
    for (let i = 0; i < this.blockShieldFx.length; i++) {
      const fx = this.blockShieldFx[i];
      const vis = this.unitVisuals.get(fx.uid);
      if (!vis) continue;
      const chest = this._resolveUnitAnchor(vis, "fxchest");
      const p = fx.age / fx.life;
      const alpha = Math.sin(Math.min(1, p) * Math.PI) * 0.88;
      if (alpha <= 0.01) continue;
      const dir = vis.isEnemy ? -1 : 1;
      const sc = chest.scale * (0.92 + p * 0.22);
      ctx.save();
      ctx.translate(chest.x + dir * 28 * sc, chest.y - 6 * sc);
      ctx.scale(sc, sc);
      // Glowing cyan-gold overlapping reptilian Aegis scales arc
      for (let row = -2; row <= 2; row++) {
        for (let col = -1; col <= 1; col++) {
          const sx = col * 24 + (row % 2 ? 12 : 0);
          const sy = row * 24;
          const dist = Math.hypot(sx, sy);
          if (dist > 64) continue;
          const a = alpha * (1 - dist / 76);
          ctx.strokeStyle = `rgba(130, 232, 255, ${a.toFixed(3)})`;
          ctx.fillStyle = `rgba(76, 185, 225, ${(a * 0.34).toFixed(3)})`;
          ctx.lineWidth = 2.2;
          ctx.beginPath();
          for (let k = 0; k < 6; k++) {
            const ang = (k / 6) * Math.PI * 2 + Math.PI / 6;
            const px = sx + Math.cos(ang) * 14;
            const py = sy + Math.sin(ang) * 14;
            if (k === 0) ctx.moveTo(px, py);
            else ctx.lineTo(px, py);
          }
          ctx.closePath();
          ctx.fill();
          ctx.stroke();
        }
      }
      ctx.restore();
    }
    ctx.restore();
  }

  _drawDodgeFx(ctx) {
    ctx.save();
    for (let i = 0; i < this.dodgeFx.length; i++) {
      const fx = this.dodgeFx[i];
      const vis = this.unitVisuals.get(fx.uid);
      if (!vis) continue;
      const p = fx.age / fx.life;
      const fade = Math.max(0, 1 - p);
      const sc = HERO_SCALE * vis.scaleMul;
      const dir = fx.dir;

      // 1. Two subtle dark-silver phantom afterimage silhouettes (NO white flash!)
      if (vis.spine && fade > 0.05) {
        vis.spine.draw(ctx, fx.startX - dir * 8 * p, fx.startY, sc, vis.isEnemy, fade * 0.28, FILTER_DODGE_GHOST, null, null);
        vis.spine.draw(ctx, fx.startX + dir * 18 * p, fx.startY, sc, vis.isEnemy, fade * 0.16, FILTER_DODGE_GHOST, null, null);
      }

      // 2. Crisp silver-cyan horizontal wind-whoosh speed lines (no semicircular arc)
      const curX = vis.x + vis.lungeOffsetX;
      const cy = vis.y - 175 * sc;
      ctx.save();
      ctx.globalCompositeOperation = "lighter";
      ctx.lineCap = "round";
      const lines = [
        { oy: -82, len: 120, w: 3.0, a: 0.62 },
        { oy: -28, len: 155, w: 3.5, a: 0.74 },
        { oy: 26, len: 135, w: 2.8, a: 0.58 },
        { oy: 74, len: 95, w: 2.2, a: 0.45 },
      ];
      for (let k = 0; k < lines.length; k++) {
        const ln = lines[k];
        const lx = curX - dir * (28 + p * 68) * sc;
        const ly = cy + ln.oy * sc;
        const x2 = lx - dir * ln.len * sc * (0.65 + 0.35 * fade);
        const grad = ctx.createLinearGradient(lx, ly, x2, ly);
        grad.addColorStop(0, `rgba(195, 224, 245, ${(ln.a * fade).toFixed(3)})`);
        grad.addColorStop(0.55, `rgba(130, 190, 228, ${(ln.a * 0.5 * fade).toFixed(3)})`);
        grad.addColorStop(1, "rgba(110, 175, 220, 0)");
        ctx.strokeStyle = grad;
        ctx.lineWidth = ln.w * sc;
        ctx.beginPath();
        ctx.moveTo(lx, ly);
        ctx.lineTo(x2, ly);
        ctx.stroke();
      }
      ctx.restore();
    }
    ctx.restore();
  }

  _drawShockwaveGhosts(ctx) {
    for (let i = 0; i < this.shockwaveGhosts.length; i++) {
      const g = this.shockwaveGhosts[i];
      if (g.age < 0) continue;
      const vis = this.unitVisuals.get(g.uid);
      if (!vis || !vis.spine) continue;
      const p = Math.min(1, g.age / g.life);
      const ease = 1 - Math.pow(1 - p, 2.6);
      const alpha = (1 - p) * (g.isDeathblow ? 0.68 : 0.48);
      if (alpha <= 0.01) continue;
      const gx = g.startX + g.dirX * g.pushDist * ease;
      const gScale = g.baseScale * (1.0 + (g.maxScaleMul - 1.0) * ease);
      const filter = g.isDeathblow ? FILTER_DEATHBLOW_WHITE : FILTER_SHOCKWAVE_CRIT;
      vis.spine.draw(ctx, gx, g.startY, gScale, g.flipX, alpha, filter, null, null);
    }
  }

  _getDebutSpotlightState() {
    if (!this.debutSpotlight.active) return null;
    const t = this.debutSpotlight.age;
    // 3 warm dim-amber circus spotlights (unhurried 4.8s theatrical sequence):
    // 0.0..0.7s: curtains part into stage gloom
    // Lamp 1 sweeps left frontline (0.70..2.75s -> center)
    // Lamp 2 sweeps right frontline (1.45..3.45s -> center)
    // Lamp 3 ignites & locks at center (2.65..4.25s)
    // 4.05..4.80s: dramatic blackout snap settling into normal combat lighting
    const clamp01 = (v) => Math.max(0, Math.min(1, v));
    const ease = (u) => u * u * (3 - 2 * u);
    const lamps = [];

    // Lamp 1: Left frontline sweep -> center
    if (t > 0.70 && t < 4.25) {
      const a = t < 1.05 ? (t - 0.70) / 0.35 : t > 3.95 ? (4.25 - t) / 0.30 : 1;
      const sweep = ease(clamp01((t - 0.95) / 1.80));
      const x = LEFT_RANK_X[3] + (STAGE_W * 0.5 - LEFT_RANK_X[3]) * sweep;
      lamps.push({ srcX: STAGE_W * 0.25, tgtX: x, alpha: a * 0.85, width: 220 });
    }
    // Lamp 2: Right frontline sweep -> center
    if (t > 1.45 && t < 4.25) {
      const a = t < 1.80 ? (t - 1.45) / 0.35 : t > 3.95 ? (4.25 - t) / 0.30 : 1;
      const sweep = ease(clamp01((t - 1.70) / 1.75));
      const x = RIGHT_RANK_X[3] + (STAGE_W * 0.5 - RIGHT_RANK_X[3]) * sweep;
      lamps.push({ srcX: STAGE_W * 0.75, tgtX: x, alpha: a * 0.85, width: 220 });
    }
    // Lamp 3: Center lock-in beam
    if (t > 2.65 && t < 4.25) {
      const a = t < 3.05 ? (t - 2.65) / 0.40 : t > 3.95 ? (4.25 - t) / 0.30 : 1;
      lamps.push({ srcX: STAGE_W * 0.5, tgtX: STAGE_W * 0.5, alpha: a * 0.95, width: 260 });
    }
    // Overall theater gloom + dramatic dim-out snap at t = 4.05..4.45s into normal lighting
    let gloom = 0.58;
    if (t > 4.05 && t < 4.45) {
      gloom = 0.58 + 0.34 * Math.sin(((t - 4.05) / 0.40) * Math.PI);
    } else if (t >= 4.45) {
      gloom = 0.58 * Math.max(0, 1 - (t - 4.45) / 0.35);
    }
    return { lamps, gloom };
  }

  _drawDebutSpotlights(ctx) {
    const st = this._getDebutSpotlightState();
    if (!st) return;
    ctx.save();
    // Theater stage gloom so the 3 warm amber beams stand out dramatically
    if (st.gloom > 0.01) {
      ctx.fillStyle = `rgba(5, 3, 4, ${st.gloom.toFixed(3)})`;
      ctx.fillRect(-300, -200, STAGE_W + 600, STAGE_H + 400);
    }
    // 3 warm dim-amber stage spotlight cones + floor pools
    ctx.globalCompositeOperation = "lighter";
    for (let i = 0; i < st.lamps.length; i++) {
      const lm = st.lamps[i];
      if (lm.alpha <= 0.01) continue;
      const beamGrad = ctx.createLinearGradient(lm.srcX, -40, lm.tgtX, GROUND_Y + 45);
      beamGrad.addColorStop(0, `rgba(255, 205, 118, ${(0.24 * lm.alpha).toFixed(3)})`);
      beamGrad.addColorStop(0.7, `rgba(245, 172, 74, ${(0.15 * lm.alpha).toFixed(3)})`);
      beamGrad.addColorStop(1, "rgba(220, 130, 42, 0)");
      ctx.fillStyle = beamGrad;
      ctx.beginPath();
      ctx.moveTo(lm.srcX - 28, -40);
      ctx.lineTo(lm.srcX + 28, -40);
      ctx.lineTo(lm.tgtX + lm.width, GROUND_Y + 55);
      ctx.lineTo(lm.tgtX - lm.width, GROUND_Y + 55);
      ctx.closePath();
      ctx.fill();

      // Floor spotlight oval pool
      ctx.save();
      ctx.translate(lm.tgtX, GROUND_Y + 6);
      ctx.scale(1, 0.26);
      const pg = ctx.createRadialGradient(0, 0, 12, 0, 0, lm.width * 0.95);
      pg.addColorStop(0, `rgba(255, 212, 128, ${(0.32 * lm.alpha).toFixed(3)})`);
      pg.addColorStop(0.6, `rgba(235, 164, 68, ${(0.12 * lm.alpha).toFixed(3)})`);
      pg.addColorStop(1, "rgba(0, 0, 0, 0)");
      ctx.fillStyle = pg;
      ctx.beginPath();
      ctx.arc(0, 0, lm.width * 0.95, 0, Math.PI * 2);
      ctx.fill();
      ctx.restore();
    }
    ctx.restore();
  }

  _drawArenaCritters(ctx, filterKind) {
    ctx.save();
    for (let i = 0; i < this.arenaCritters.length; i++) {
      const c = this.arenaCritters[i];
      if (c.kind !== filterKind) continue;
      if (c.kind === "rat") {
        const sc = 0.85 / c.z;
        const bob = c.pauseTimer > 0 ? 0 : Math.abs(Math.sin(c.phase)) * 2.2 * sc;
        ctx.save();
        ctx.translate(c.x, c.y);
        // Tiny ground shadow
        ctx.fillStyle = "rgba(4, 2, 3, 0.42)";
        ctx.beginPath();
        ctx.ellipse(0, 2 * sc, 15 * sc, 4 * sc, 0, 0, Math.PI * 2);
        ctx.fill();
        ctx.scale(c.dir * sc, sc);
        // Curved tail
        ctx.strokeStyle = "#3a2b28";
        ctx.lineWidth = 2.0;
        ctx.beginPath();
        ctx.moveTo(-12, -2 - bob);
        ctx.quadraticCurveTo(-24, -6 - Math.sin(c.phase * 0.5) * 4, -30, 1);
        ctx.stroke();
        // Dark hunched body + head
        ctx.fillStyle = "#1d1514";
        ctx.beginPath();
        ctx.ellipse(-2, -5 - bob, 12, 6.5, -0.08, 0, Math.PI * 2);
        ctx.fill();
        ctx.beginPath();
        ctx.ellipse(10, -4 - bob, 6.5, 4.2, 0.15, 0, Math.PI * 2);
        ctx.fill();
        // Ear + tiny glinting eye
        ctx.beginPath();
        ctx.arc(7, -9 - bob, 2.8, 0, Math.PI * 2);
        ctx.fill();
        ctx.fillStyle = "rgba(255, 195, 110, 0.75)";
        ctx.beginPath();
        ctx.arc(12.5, -5 - bob, 1.1, 0, Math.PI * 2);
        ctx.fill();
        ctx.restore();
      } else {
        // Descending dungeon spider + glistening silk thread
        const sc = c.scale;
        ctx.save();
        ctx.strokeStyle = "rgba(215, 205, 192, 0.28)";
        ctx.lineWidth = 1.0;
        ctx.beginPath();
        ctx.moveTo(c.x, -10);
        ctx.lineTo(c.x, c.y);
        ctx.stroke();

        ctx.translate(c.x, c.y);
        ctx.scale(sc, sc);
        // 8 wiggling legs
        ctx.strokeStyle = "#140e0e";
        ctx.lineWidth = 1.6;
        for (let side = -1; side <= 1; side += 2) {
          for (let l = 0; l < 4; l++) {
            const wig = Math.sin(c.phase * 0.7 + l * 1.4 + side) * 2.5;
            const by = -4 + l * 3.2;
            ctx.beginPath();
            ctx.moveTo(0, by);
            ctx.lineTo(side * (9 + l * 1.2), by - 5 + wig);
            ctx.lineTo(side * (15 + l * 0.8), by + 4 + wig);
            ctx.stroke();
          }
        }
        // Abdomen & cephalothorax
        ctx.fillStyle = "#120b0c";
        ctx.beginPath();
        ctx.ellipse(0, -4, 5.5, 7, 0, 0, Math.PI * 2);
        ctx.fill();
        ctx.beginPath();
        ctx.arc(0, 4, 3.6, 0, Math.PI * 2);
        ctx.fill();
        ctx.restore();
      }
    }
    ctx.restore();
  }

  _lerpColorFilter(out, target, t) {
    const inv = 1 - t;
    const tm = target.matrix;
    const to = target.offset;
    const om = out.matrix;
    const oo = out.offset;
    om[0] = inv + tm[0] * t; om[1] = tm[1] * t; om[2] = tm[2] * t;
    om[3] = tm[3] * t; om[4] = inv + tm[4] * t; om[5] = tm[5] * t;
    om[6] = tm[6] * t; om[7] = tm[7] * t; om[8] = inv + tm[8] * t;
    oo[0] = to[0] * t; oo[1] = to[1] * t; oo[2] = to[2] * t;
    return out;
  }

  _drawCorpseSwapSplats(ctx) {
    if (!this._corpseSprayStamps || !this._corpseSprayStamps.length) return;
    ctx.save();
    for (let i = 0; i < this.corpseSwapSplats.length; i++) {
      const sp = this.corpseSwapSplats[i];
      const p = sp.age / sp.life;
      // Fast opaque snap-in (0..0.12) to conceal the swap/vanish, hold briefly (0.12..0.35), smooth fade-out
      const alpha = p < 0.12
        ? Math.min(1, p / 0.10)
        : p < 0.35
          ? 1.0
          : Math.max(0, 1 - (p - 0.35) / 0.65);
      if (alpha <= 0.01) continue;
      const expand = (0.82 + Math.pow(p, 0.55) * 0.55) * (sp.scale || 1.0);
      const st0 = sp.stamp ?? 0;
      const stamps = this._corpseSprayStamps;
      // 3 tightly clustered unified-hue spray stamps for solid occlusion with natural aerosol edges
      const offsets = [
        { ox: 0, oy: 0, s: 295, a: 1.0, r: 0 },
        { ox: -34, oy: 28, s: 230, a: 0.85, r: 1.4 },
        { ox: 36, oy: -26, s: 235, a: 0.85, r: 2.8 },
      ];
      for (let k = 0; k < offsets.length; k++) {
        const o = offsets[k];
        const img = stamps[(st0 + k) % stamps.length];
        const sz = o.s * expand;
        ctx.save();
        ctx.translate(sp.x + o.ox * expand, sp.y + o.oy * expand + p * 18);
        ctx.rotate((sp.angle || 0) + o.r);
        ctx.globalAlpha = alpha * o.a;
        ctx.drawImage(img, -sz * 0.5, -sz * 0.5, sz, sz);
        ctx.restore();
      }
    }
    ctx.restore();
  }

  _drawScreenBloodWipe(ctx, wipe) {
    const t = Math.min(1, wipe.age / wipe.fadeIn, 1 - (wipe.age - wipe.fadeIn - wipe.hold) / wipe.fadeOut);
    if (t <= 0) return;
    const alphaEnv = t * t * (3 - 2 * t);
    const dripT = Math.max(0, wipe.age - wipe.fadeIn);
    ctx.save();
    ctx.globalAlpha = alphaEnv;
    ctx.fillStyle = this._bloodWipeFill;
    ctx.fillRect(0, 0, STAGE_W, STAGE_H);
    for (let i = 0; i < wipe.splats.length; i++) {
      const s = wipe.splats[i];
      const img = this._screenBloodStamps[s.stamp % this._screenBloodStamps.length];
      ctx.save();
      ctx.translate(s.x, s.y + dripT * s.dripSpeed);
      ctx.rotate(s.angle);
      ctx.globalAlpha = s.alpha * alphaEnv;
      ctx.drawImage(img, -s.size * 0.5, -s.size * 0.5, s.size, s.size);
      ctx.restore();
    }
    ctx.restore();
  }

  _drawUnitStatusEmblemsBehind(ctx, vis, drawX, drawY) {
    const u = vis.unit;
    if (!u.alive || u.is_corpse) return;
    const pulse = 0.84 + 0.16 * Math.sin(this._frameNow * 0.0045);
    const sc = HERO_SCALE * vis.scaleMul;
    const cy = drawY - 190 * sc;

    // Translucent RED target reticle behind Marked units
    if ((u.marked_rounds || 0) > 0) {
      ctx.save();
      ctx.translate(drawX, cy);
      ctx.globalAlpha = 0.36 * pulse * vis.alpha;
      const r = 74 * sc;
      ctx.strokeStyle = "#e6262e";
      ctx.fillStyle = "rgba(180, 16, 22, 0.22)";
      ctx.lineWidth = 4.5 * sc;
      ctx.beginPath();
      ctx.arc(0, 0, r, 0, Math.PI * 2);
      ctx.fill();
      ctx.stroke();
      ctx.lineWidth = 2.5 * sc;
      ctx.beginPath();
      ctx.arc(0, 0, r * 0.56, 0, Math.PI * 2);
      ctx.stroke();
      // Crosshair spikes
      ctx.beginPath();
      ctx.moveTo(-r * 1.24, 0); ctx.lineTo(-r * 0.35, 0);
      ctx.moveTo(r * 0.35, 0); ctx.lineTo(r * 1.24, 0);
      ctx.moveTo(0, -r * 1.24); ctx.lineTo(0, -r * 0.35);
      ctx.moveTo(0, r * 0.35); ctx.lineTo(0, r * 1.24);
      ctx.stroke();
      ctx.restore();
    }

    // Translucent BLUE heater shield behind Guarded units
    if (u.guarded_by_uid) {
      ctx.save();
      ctx.translate(drawX, cy + 8 * sc);
      ctx.globalAlpha = 0.36 * pulse * vis.alpha;
      const w = 68 * sc;
      const h = 84 * sc;
      ctx.fillStyle = "rgba(56, 152, 245, 0.28)";
      ctx.strokeStyle = "#5ec4ff";
      ctx.lineWidth = 4.5 * sc;
      ctx.beginPath();
      ctx.moveTo(0, -h);
      ctx.lineTo(w, -h * 0.68);
      ctx.quadraticCurveTo(w * 0.96, h * 0.35, 0, h);
      ctx.quadraticCurveTo(-w * 0.96, h * 0.35, -w, -h * 0.68);
      ctx.closePath();
      ctx.fill();
      ctx.stroke();
      ctx.restore();
    }
  }

  _drawArenaTorch(ctx) {
    if (this.torchSpine) {
      this.torchSpine.draw(ctx, STAGE_W * 0.5, 110, 0.44, false, 0.95);
    }
    if (!this.latestObs) return;
    const roundTxt = this.lang === "zh" ? `第 ${this.latestObs.round_num} 回合` : `ROUND ${this.latestObs.round_num}`;
    const turnTxt = this.latestObs.finished
      ? (this.lang === "zh" ? "战斗结束" : "MATCH OVER")
      : this.latestObs.is_my_turn
        ? (this.lang === "zh" ? "轮到你方行动 — 选择一名英雄" : "YOUR TURN — SELECT A HERO")
        : (this.lang === "zh" ? "敌方行动中..." : "OPPONENT'S TURN...");

    ctx.save();
    ctx.textAlign = "center";
    ctx.font = `900 22px "Cinzel", "Georgia", "Microsoft YaHei", serif`;
    ctx.lineWidth = 4;
    ctx.strokeStyle = "#000";
    ctx.strokeText(roundTxt, STAGE_W * 0.5, 38);
    ctx.fillStyle = "#f2cf7c";
    ctx.fillText(roundTxt, STAGE_W * 0.5, 38);

    ctx.font = `700 17px "Cinzel", "Georgia", "Microsoft YaHei", serif`;
    ctx.strokeText(turnTxt, STAGE_W * 0.5, 62);
    ctx.fillStyle = this.latestObs.is_my_turn ? "#7ef59a" : "#ff857a";
    ctx.fillText(turnTxt, STAGE_W * 0.5, 62);
    ctx.restore();
  }

  _drawMoveBanner(ctx, mb) {
    const fadeIn = Math.min(1, mb.age / 0.14);
    const fadeOut = Math.min(1, (mb.life - mb.age) / 0.25);
    const alpha = Math.max(0, Math.min(fadeIn, fadeOut));
    ctx.save();
    ctx.globalAlpha = alpha;
    const frame = this._imgReady("movename_frame");
    const cx = STAGE_W * 0.5;
    const cy = 152;
    if (frame) {
      const fw = 420, fh = 66;
      ctx.drawImage(frame, cx - fw * 0.5, cy - fh * 0.5, fw, fh);
    }
    ctx.textAlign = "center";
    ctx.font = `900 26px "Cinzel", "Georgia", "Microsoft YaHei", serif`;
    ctx.lineWidth = 5;
    ctx.strokeStyle = "#000";
    ctx.strokeText(mb.text, cx, cy + 8);
    ctx.fillStyle = "#f4d78b";
    ctx.fillText(mb.text, cx, cy + 8);
    ctx.restore();
  }

  _drawGuardLinks(ctx) {
    for (const vis of this.unitVisuals.values()) {
      const u = vis.unit;
      if (!u.alive || !u.guarding_uid) continue;
      const prot = this.unitVisuals.get(u.guarding_uid);
      if (!prot || !prot.unit.alive) continue;
      ctx.save();
      ctx.strokeStyle = vis.isEnemy ? "rgba(255, 95, 85, 0.55)" : "rgba(110, 200, 255, 0.65)";
      ctx.lineWidth = 3.5;
      ctx.setLineDash([8, 6]);
      ctx.beginPath();
      ctx.moveTo(vis.x, GROUND_Y + 20);
      ctx.quadraticCurveTo((vis.x + prot.x) * 0.5, GROUND_Y + 75, prot.x, GROUND_Y + 20);
      ctx.stroke();
      ctx.restore();
    }
  }

  _drawAoeConnectors(ctx) {
    if (!this.armedSkill || !this.armedSkill.skillDef?.is_aoe || !this.armedSkill.validTargetGroups?.length) return;
    const grp = this.armedSkill.validTargetGroups[0];
    if (!grp || grp.length < 2) return;
    const xs = grp
      .map((uid) => this.unitVisuals.get(uid)?.x)
      .filter((x) => x !== undefined)
      .sort((a, b) => a - b);
    const plusImg = this._imgReady(this.armedSkill.skillDef.target_team === "enemy" ? "plus" : "plus_h");
    if (!plusImg) return;
    for (let i = 0; i < xs.length - 1; i++) {
      const mx = (xs[i] + xs[i + 1]) * 0.5;
      ctx.drawImage(plusImg, mx - 20, GROUND_Y + 34, 40, 35);
    }
  }

  _drawUnit(ctx, vis, inCloseup) {
    const u = vis.unit;
    const drawX = vis.x + vis.lungeOffsetX;
    const drawY = vis.y;
    const isSelected = u.uid === this.selectedActorUid;
    const isHovered = u.uid === this.hoveredUid;

    // Authentic Darkest Dungeon Ground Selection / Target Overlay PNGs!
    if (!inCloseup) {
      if (!vis.isEnemy && u.alive && !u.is_corpse) {
        if (isSelected) {
          const selImg = this._imgReady(u.selectable ? "selected" : "selected_noaction");
          if (selImg) ctx.drawImage(selImg, drawX - 88, drawY - 122, 176, 206);
        } else if (u.selectable && this.latestObs?.is_my_turn) {
          const selImg = this._imgReady("selected");
          if (selImg) {
            ctx.save();
            ctx.globalAlpha = 0.35 + 0.25 * Math.sin(this._frameNow * 0.005);
            ctx.drawImage(selImg, drawX - 84, drawY - 116, 168, 198);
            ctx.restore();
          }
        }
      }

      const targetHighlight = this._getTargetHighlight(u.uid);
      if (targetHighlight) {
        const key = targetHighlight === "enemy"
          ? (isHovered ? "target_h" : "target")
          : "target_h";
        const tgtImg = targetHighlight !== "enemy"
          ? this._getFilteredOverlay(key, "hue-rotate(115deg) saturate(1.5)")
          : this._imgReady(key);
        if (tgtImg) {
          ctx.save();
          ctx.globalAlpha = isHovered ? 1.0 : (0.65 + 0.25 * Math.sin(this._frameNow * 0.008));
          ctx.drawImage(tgtImg, drawX - 88, drawY - 122, 176, 206);
          ctx.restore();
        }
      }
    }

    // Translucent Red Mark reticle & Blue Guard shield emblems behind the character!
    if (!inCloseup) {
      this._drawUnitStatusEmblemsBehind(ctx, vis, drawX, drawY);
    }

    // Subtle foot-contact AO (drastically reduced so it never looks like a flat oval sticker)
    // + strong 3D penumbra Spine cast shadow projected away from the overhead arena torch!
    const shadowAlphaMul = vis.alpha * (vis.deathDissolve >= 0 ? Math.max(0, 1 - vis.deathDissolve) : 1);
    if (this.vfx.groundShadows && shadowAlphaMul > 0.02 && this._contactShadowCanvas) {
      const csW = (u.is_corpse ? 116 : 126) * vis.scaleMul;
      const csH = (u.is_corpse ? 28 : 32) * vis.scaleMul;
      ctx.save();
      ctx.globalAlpha = shadowAlphaMul * (inCloseup ? 0.14 : 0.18);
      ctx.drawImage(this._contactShadowCanvas, drawX - csW * 0.5, drawY - csH * 0.48 + 3, csW, csH);
      ctx.restore();
    }

    // Draw Spine 2.1 character skeleton + strong 3D penumbra ground-projected silhouette shadow!
    // Apply color filters in WebGL shader (zero Canvas2D ctx.filter stall); fall back to ctx.filter only if WebGL is unavailable.
    if (vis.spine) {
      let colorFilter = null;
      let fallbackFilter = null;
      const heavyCritWhite =
        this.heavyCritImpactTimer > 0 && this.deathblowFreezeTimer <= 0 && this.deathblowHighlightTimer <= 0;
      const dbBlend = this.deathblowHighlightTimer > 0 ? Math.min(1.0, this.deathblowHighlightTimer / 0.72) : 0;
      const isDbVictim = dbBlend > 0.01 && !u.is_corpse && u.uid === this.deathblowVictimUid;
      const isDbAttacker = dbBlend > 0.01 && u.uid === this.deathblowAttackerUid;
      if (heavyCritWhite) {
        // Heavy CRIT (>30 DMG) Impact Frame: foreground heroes are pure stark BLACK on white backdrop!
        colorFilter = FILTER_DEATHBLOW_ATTACKER;
        if (!vis.spine.batch?.ready) fallbackFilter = "brightness(0)";
      } else if (isDbVictim || isDbAttacker) {
        // Deathblow: ALL foreground characters (attacker & victim) are pure stark BLACK silhouettes, smoothly fading back!
        colorFilter = this._lerpColorFilter(this._dbLerpFilter, FILTER_DEATHBLOW_ATTACKER, dbBlend);
        if (!vis.spine.batch?.ready) fallbackFilter = `brightness(${(1 - 0.95 * dbBlend).toFixed(2)})`;
      } else if (dbBlend > 0.01) {
        // 3-Tone Deathblow: Other background characters turn deep crimson RED, smoothly fading back!
        colorFilter = this._lerpColorFilter(this._dbLerpFilter, FILTER_DEATHBLOW_OTHER_RED, dbBlend);
        if (!vis.spine.batch?.ready) fallbackFilter = `sepia(${dbBlend.toFixed(2)}) hue-rotate(-50deg) saturate(${(1 + 3 * dbBlend).toFixed(2)})`;
      } else if (vis.deathDissolve >= 0) {
        const darkT = Math.max(0, Math.min(1, (vis.deathDissolve - 0.14) / 0.42));
        const bright = 1 - darkT;
        const contrast = 1 + darkT * 0.8;
        const bc = bright * contrast;
        const off = 0.5 * (1 - contrast);
        const df = this._dissolveFilter;
        df.matrix[0] = bc; df.matrix[4] = bc; df.matrix[8] = bc;
        df.offset[0] = off; df.offset[1] = off; df.offset[2] = off;
        colorFilter = df;
        if (!vis.spine.batch?.ready) {
          fallbackFilter = `brightness(${bright.toFixed(2)}) contrast(${contrast.toFixed(2)})`;
        }
      } else if (vis.hitFlash > 0) {
        colorFilter = FILTER_HIT_FLASH;
        if (!vis.spine.batch?.ready) fallbackFilter = "brightness(1.85) sepia(0.55) hue-rotate(-30deg)";
      } else if (!inCloseup && u.acted_this_round && !u.is_corpse && !isSelected) {
        colorFilter = FILTER_ACTED;
        if (!vis.spine.batch?.ready) fallbackFilter = "brightness(0.76)";
      }

      // Compute directional ground-plane shadow — ALL shadows fan OUTWARD from arena center (STAGE_W * 0.5),
      // or away from the active sweeping Debut Spotlight during pre-battle intro!
      let shadow = null;
      const debutSt = this._getDebutSpotlightState();
      let debutLit = 0;
      let debutLightX = STAGE_W * 0.5;
      if (debutSt && debutSt.lamps.length) {
        let bestDist = Infinity;
        for (let li = 0; li < debutSt.lamps.length; li++) {
          const lm = debutSt.lamps[li];
          const d = Math.abs(drawX - lm.tgtX);
          if (d < bestDist) {
            bestDist = d;
            debutLightX = lm.tgtX;
            debutLit = Math.max(debutLit, Math.max(0, 1 - d / (lm.width * 1.35)) * lm.alpha);
          }
        }
      }
      if (this.vfx.groundShadows && shadowAlphaMul > 0.04) {
        const refLightX = debutLit > 0.05 ? debutLightX : STAGE_W * 0.5;
        const lightDx = (drawX - refLightX) / (STAGE_W * 0.5);
        const torchSway = Math.sin(this._frameNow * 0.0045 + drawX * 0.002) * 0.025;
        shadow = this._shadowScratch;
        if (this.lastStandActive) {
          shadow.skewX = -lightDx * 0.72 + torchSway;
          shadow.scaleY = u.is_corpse ? -0.26 : -0.44;
          shadow.offsetX = lightDx * 6;
          shadow.offsetY = 4;
          shadow.alpha = (u.is_corpse ? 0.56 : 0.78) * (inCloseup ? 0.85 : 1.0);
        } else {
          shadow.skewX = -lightDx * (debutLit > 0.05 ? 0.88 : 0.64) + torchSway;
          shadow.scaleY = u.is_corpse ? 0.21 : (debutLit > 0.05 ? 0.34 : 0.28);
          shadow.offsetX = lightDx * 5;
          shadow.offsetY = 3;
          shadow.alpha = (u.is_corpse ? 0.52 : (debutLit > 0.05 ? 0.82 : 0.74)) * (inCloseup ? 0.88 : 1.0) * (vis.deathDissolve >= 0 ? Math.max(0, 1 - vis.deathDissolve) : 1);
        }
      }

      // Spine-bound bloodstains + Death's Door rim + Last-Stand / Debut Spotlight directional rim light!
      let blood = null;
      const cov = this.vfx.bloodCoverage ?? 1.0;
      const hasBlood = this.vfx.combatParticles && !u.is_corpse && cov > 0.01 && vis.bloodLevel > 0.01;
      const isAtDeathsDoor = u.alive && !u.is_corpse && !!u.at_deaths_door;
      let ddPulse = 0;
      if (isAtDeathsDoor) {
        const tSec = this._frameNow * 0.001;
        const beatPhase = (tSec * 1.55 + (vis.bloodSeed || 0)) % 1.0;
        const lub = Math.exp(-Math.pow((beatPhase - 0.14) / 0.065, 2));
        const dub = 0.65 * Math.exp(-Math.pow((beatPhase - 0.32) / 0.075, 2));
        ddPulse = Math.min(1.0, lub + dub);
      }
      const lastStandRim = this.lastStandActive && dbBlend < 0.05 ? 0.88 * this.lastStandBlend : 0;
      const debutRim = debutLit > 0.05 && dbBlend < 0.05 ? debutLit * 0.95 : 0;
      const loneDdRim = this._loneDdBlend > 0.01 && u.uid === this._loneDdUid && dbBlend < 0.05 ? 0.44 * this._loneDdBlend : 0;
      const rimStrength = Math.max(lastStandRim, debutRim, loneDdRim);
      if (hasBlood || ddPulse > 0.01 || rimStrength > 0.01) {
        blood = this._bloodScratch;
        blood.amount = hasBlood ? Math.min(1.5, vis.bloodLevel * cov) : 0;
        blood.seed = vis.bloodSeed || 0;
        blood.deathsDoorPulse = ddPulse;
        blood.rimStrength = rimStrength;
        if (loneDdRim >= lastStandRim && loneDdRim >= debutRim && loneDdRim > 0.01) {
          // Subtle soft crimson rim light from the overhead red spotlight
          blood.rimDirX = 0.0;
          blood.rimDirY = -1.0;
          blood.rimR = 0.95;
          blood.rimG = 0.14;
          blood.rimB = 0.18;
        } else {
          const rimTargetX = debutRim > lastStandRim ? debutLightX : STAGE_W * 0.5;
          const worldToLight = drawX <= rimTargetX ? 1.0 : -1.0;
          blood.rimDirX = vis.isEnemy ? -worldToLight : worldToLight;
          blood.rimDirY = debutRim > lastStandRim ? -0.55 : -0.25;
          blood.rimR = 1.0;
          blood.rimG = 0.80;
          blood.rimB = 0.46;
        }
      }

      if (fallbackFilter) {
        ctx.save();
        ctx.filter = fallbackFilter;
        vis.spine.draw(ctx, drawX, drawY, HERO_SCALE * vis.scaleMul, vis.isEnemy, vis.alpha, null, null, null);
        ctx.restore();
      } else {
        vis.spine.draw(ctx, drawX, drawY, HERO_SCALE * vis.scaleMul, vis.isEnemy, vis.alpha, colorFilter, shadow, blood);
      }
    }

    // Draw real persistent Spine fx/halo overhead (Stunned / Dazed / Death's Door) — positioned snugly above head!
    if (vis.haloSpine && vis.haloAnim && u.alive && !u.is_corpse) {
      const head = this._resolveUnitAnchor(vis, "fxhead", -22);
      vis.haloSpine.draw(ctx, head.x, head.y, head.scale * 0.92, vis.isEnemy, 0.95);
    }

    // Always draw HP & stress bar tray (both normal formation and Close-Up so HP/stress changes & buffer are visible!)
    this._drawUnitTray(ctx, vis, drawX, drawY + (inCloseup ? 16 : 14), inCloseup);
  }

  _getTargetHighlight(uid) {
    if (!this.armedSkill || !this.armedSkill.validTargetGroups) return null;
    for (const grp of this.armedSkill.validTargetGroups) {
      if (grp.includes(uid)) {
        return this.armedSkill.skillDef.target_team === "enemy" ? "enemy" : "ally";
      }
    }
    return null;
  }

  /**
   * Authentic Darkest Dungeon status bar tray matching screen.raid.status_bars.darkest:
   *  - Real turnticker.png activation marker
   *  - Crimson HP bar with animated damage trail
   *  - 10 real stress_pip_empty / stress_pip_full / stress_pip_full_overstressed PNGs
   *  - Real 24x24 tray_*.png status icons row
   */
  _drawUnitTray(ctx, vis, x, y, inCloseup = false) {
    const u = vis.unit;
    if (!u.alive) return;
    const barW = inCloseup ? 120 : 104;
    const barH = inCloseup ? 12 : 10;
    const left = x - barW * 0.5;

    ctx.save();

    // 1. Real Turn Ticker (overlays/turnticker.png) to left of HP bar
    if (!u.is_corpse && !inCloseup) {
      const tickImg = !u.acted_this_round && u.dazed
        ? this._getFilteredOverlay("turnticker", "sepia(1) hue-rotate(-10deg) saturate(3)")
        : this._imgReady("turnticker");
      if (tickImg) {
        if (u.acted_this_round) {
          ctx.save();
          ctx.globalAlpha = 0.28;
          ctx.drawImage(tickImg, left - 25, y - 5, 21, 24);
          ctx.restore();
        } else {
          ctx.drawImage(tickImg, left - 25, y - 5, 21, 24);
        }
      }
    }

    // 2. Authentic HP Bar with dual-direction Damage Drain & Heal Fill Buffer (original DD style!)
    ctx.fillStyle = "#120606";
    ctx.fillRect(left - 2, y - 2, barW + 4, barH + 4);

    const maxHp = Math.max(1, u.max_hp);
    const liveHp = vis.liveHp !== undefined ? vis.liveHp : u.hp;
    const curRatio = Math.max(0, Math.min(1, liveHp / maxHp));
    const bufRatio = Math.max(0, Math.min(1, vis.displayHp / maxHp));
    const isDd = u.at_deaths_door || (liveHp <= 0 && !u.is_corpse);

    if (bufRatio > curRatio + 0.004) {
      // Taking damage: crimson drops immediately, bright orange-gold damage buffer holds then drains!
      ctx.fillStyle = vis.hpBufferHold > 0 ? "#ffe08a" : "#f2a93b";
      ctx.fillRect(left, y, barW * bufRatio, barH);
      ctx.fillStyle = u.is_corpse ? "#6b6157" : isDd ? "#ff1c1c" : "#b81814";
      ctx.fillRect(left, y, barW * curRatio, barH);
    } else if (curRatio > bufRatio + 0.004) {
      // Healing: emerald heal buffer previews target HP while crimson fills smoothly up!
      ctx.fillStyle = "#5cf282";
      ctx.fillRect(left, y, barW * curRatio, barH);
      ctx.fillStyle = u.is_corpse ? "#6b6157" : "#b81814";
      ctx.fillRect(left, y, barW * bufRatio, barH);
    } else {
      ctx.fillStyle = u.is_corpse ? "#6b6157" : isDd ? "#ff1c1c" : "#b81814";
      ctx.fillRect(left, y, barW * curRatio, barH);
    }

    // Subtle dark-iron frame
    ctx.strokeStyle = isDd ? "#ff4a4a" : "#5e4632";
    ctx.lineWidth = 1.5;
    ctx.strokeRect(left - 1.5, y - 1.5, barW + 3, barH + 3);

    // 3. Authentic 10-Pip Stress Bar using REAL stress_pip_*.png textures & liveStress!
    if (!u.is_corpse) {
      const sy = y + barH + 3;
      const emptyPip = this._imgReady("stress_empty");
      const fullPip = this._imgReady("stress_full");
      const overPip = this._imgReady("stress_over");
      const liveStress = vis.liveStress !== undefined ? vis.liveStress : u.stress;
      const filled1 = Math.floor(Math.min(100, liveStress) / 10);
      const filled2 = Math.floor(Math.max(0, liveStress - 100) / 10);
      const pipStep = barW / 10;
      for (let i = 0; i < 10; i++) {
        const px = left + i * pipStep;
        const img = i < filled2 ? overPip : (i < filled1 ? fullPip : emptyPip);
        if (img) {
          ctx.drawImage(img, px, sy, pipStep - 0.8, inCloseup ? 12 : 11);
        }
      }
    }

    if (inCloseup) {
      ctx.restore();
      return;
    }

    // 4. Authentic 24x24 Status Tray Icons (overlays/tray_*.png) — including Buff & Debuff icons with hover hitboxes!
    const icons = [];
    if (u.at_deaths_door) icons.push(["tray_deathsdoor", "", "deaths_door"]);
    if (u.stunned) icons.push(["tray_stun", "", "stun"]);
    if (u.dazed) icons.push(["tray_daze", "", "daze"]);
    if (u.marked_rounds > 0) icons.push(["tray_tag", String(u.marked_rounds), "mark"]);
    if (u.stealth_rounds > 0) icons.push(["tray_stealth", String(u.stealth_rounds), "stealth"]);
    if (u.riposte_rounds > 0) icons.push(["tray_riposte", String(u.riposte_rounds), "riposte"]);
    if (u.guarded_by_uid) {
      const guardian = this.unitVisuals.get(u.guarded_by_uid)?.unit;
      const gRds = guardian?.guard_rounds ?? u.guard_rounds ?? 0;
      icons.push(["tray_guard", gRds > 0 ? String(gRds) : "", "guard"]);
    }
    if (u.guard_blocked_rounds > 0) icons.push(["tray_guard_break", String(u.guard_blocked_rounds), "guard_blocked"]);
    if (u.aegis_blocks > 0) icons.push(["tray_block", String(u.aegis_blocks), "block"]);

    const bleedDots = [];
    const blightDots = [];
    const horrorDots = [];
    const regenDots = [];
    let bleedAmt = 0, blightAmt = 0, horrorAmt = 0, regenAmt = 0;
    const dots = u.dots;
    if (dots) {
      for (let i = 0; i < dots.length; i++) {
        const d = dots[i];
        if (d.kind === "bleed") { bleedDots.push(d); bleedAmt += d.amount; }
        else if (d.kind === "blight") { blightDots.push(d); blightAmt += d.amount; }
        else if (d.kind === "horror") { horrorDots.push(d); horrorAmt += d.amount; }
        else if (d.kind === "regen") { regenDots.push(d); regenAmt += d.amount; }
      }
    }
    if (bleedAmt > 0) icons.push(["tray_bleed", String(bleedAmt), "bleed"]);
    if (blightAmt > 0) icons.push(["tray_poison", String(blightAmt), "blight"]);
    if (horrorAmt > 0) icons.push(["tray_horror", String(horrorAmt), "horror"]);
    if (regenAmt > 0) icons.push(["tray_regen", String(regenAmt), "regen"]);

    const posBuffs = [];
    const negBuffs = [];
    const buffs = u.buffs;
    if (buffs) {
      for (let i = 0; i < buffs.length; i++) {
        const b = buffs[i];
        if (b.is_debuff) negBuffs.push(b);
        else if (b.stat !== "daze") posBuffs.push(b);
      }
    }
    if (posBuffs.length > 0) icons.push(["tray_buff", posBuffs.length > 1 ? String(posBuffs.length) : "", "buff"]);
    if (negBuffs.length > 0) icons.push(["tray_debuff", negBuffs.length > 1 ? String(negBuffs.length) : "", "debuff"]);

    if (u.is_virtuous) icons.push(["tray_virtued", "", "virtued"]);
    if (u.is_afflicted) icons.push(["tray_afflicted", "", "afflicted"]);

    if (icons.length) {
      const iy = y + (u.is_corpse ? 16 : 27);
      const step = 23;
      let ix = x - (icons.length * step) * 0.5;
      ctx.font = `800 11px "Segoe UI", sans-serif`;
      ctx.textAlign = "right";
      for (const [key, badge, kind] of icons) {
        const im = this._imgReady(key);
        const isHov = this.hoveredIcon && this.hoveredIcon.uid === u.uid && this.hoveredIcon.kind === kind;
        if (isHov) {
          ctx.fillStyle = "rgba(232, 195, 116, 0.28)";
          ctx.fillRect(ix - 1, iy - 1, 24, 24);
          ctx.strokeStyle = "#f4d78b";
          ctx.lineWidth = 1.5;
          ctx.strokeRect(ix - 1, iy - 1, 24, 24);
        }
        if (im) ctx.drawImage(im, ix, iy, 22, 22);
        if (badge) {
          ctx.lineWidth = 3;
          ctx.strokeStyle = "#000";
          ctx.strokeText(badge, ix + 22, iy + 22);
          ctx.fillStyle = "#fff";
          ctx.fillText(badge, ix + 22, iy + 22);
        }
        this.iconHitboxes.push({
          uid: u.uid,
          unit: u,
          kind,
          key,
          x: ix,
          y: iy,
          w: 22,
          h: 22,
          posBuffs,
          negBuffs,
          bleedDots,
          blightDots,
          horrorDots,
          regenDots,
        });
        ix += step;
      }
    }

    ctx.restore();
  }

  _drawBanner(ctx, b) {
    const fadeIn = Math.min(1, b.age / 0.2);
    const fadeOut = Math.min(1, (b.life - b.age) / 0.35);
    const alpha = Math.max(0, Math.min(fadeIn, fadeOut));
    ctx.save();
    ctx.globalAlpha = alpha;
    const by = 235;
    const grad = ctx.createLinearGradient(0, by - 55, 0, by + 55);
    grad.addColorStop(0, "rgba(0,0,0,0)");
    grad.addColorStop(0.25, "rgba(10, 4, 4, 0.90)");
    grad.addColorStop(0.75, "rgba(10, 4, 4, 0.90)");
    grad.addColorStop(1, "rgba(0,0,0,0)");
    ctx.fillStyle = grad;
    ctx.fillRect(0, by - 55, STAGE_W, 110);

    ctx.textAlign = "center";
    ctx.font = `900 44px "Cinzel", "Georgia", "Microsoft YaHei", serif`;
    ctx.lineWidth = 6;
    ctx.strokeStyle = "#000";
    ctx.strokeText(b.title, STAGE_W * 0.5, by + 6);
    ctx.fillStyle = b.color;
    ctx.fillText(b.title, STAGE_W * 0.5, by + 6);

    if (b.subtitle) {
      ctx.font = `600 22px "Georgia", "Microsoft YaHei", serif`;
      ctx.fillStyle = "#e8dcc4";
      ctx.fillText(b.subtitle, STAGE_W * 0.5, by + 38);
    }
    ctx.restore();
  }
}
