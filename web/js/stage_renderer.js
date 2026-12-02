/**
 * Authentic Darkest Dungeon: The Butcher's Circus Stage & Bench Spine Renderers.
 *
 * - Uses the EXACT combat final-stage WebGL directional rim-light shader & silhouette
 *   cast-shadow pass built into SpineBatch (`spine.draw(..., shadow, blood)`).
 * - Renders large, combat-proportioned Spine heroes standing directly on top of the
 *   lower UI iron bar (`floorY = h * 0.965`).
 * - Blends authentic `guild_header` posters directly into the background with smooth
 *   alpha feathering to 0% opacity (zero harsh card borders).
 * - Continuous velvet curtain transition from BP Stage -> Party Setup Bench.
 */

import { SpineAssetCache } from "./spine21.js?v=20";
import { createColorFilter } from "./spine_batch.js?v=20";

function loadImage(src) {
  const img = new Image();
  img.crossOrigin = "anonymous";
  img.src = src;
  return img;
}

const GUILD_HEADER_CACHE = new Map();
function getGuildHeaderImg(heroId) {
  if (!heroId) return null;
  let img = GUILD_HEADER_CACHE.get(heroId);
  if (!img) {
    img = loadImage(`/api/guild_header/${encodeURIComponent(heroId)}`);
    GUILD_HEADER_CACHE.set(heroId, img);
  }
  return img;
}

/**
 * Offscreen reusable canvas to draw a guild_header poster smoothly feathered to 0% alpha
 * at all edges, so it blends organically into the arena / bench background as a mural.
 */
let _muralCanvas = null;
let _muralCtx = null;
function drawFeatheredPosterMural(ctx, img, cx, cy, drawW, drawH, alpha = 0.42, flipX = false) {
  if (!img || !img.complete || img.naturalWidth === 0 || alpha <= 0.01) return;
  const mw = Math.max(64, Math.round(drawW));
  const mh = Math.max(64, Math.round(drawH));
  if (!_muralCanvas) {
    _muralCanvas = document.createElement("canvas");
    _muralCtx = _muralCanvas.getContext("2d");
  }
  if (_muralCanvas.width !== mw || _muralCanvas.height !== mh) {
    _muralCanvas.width = mw;
    _muralCanvas.height = mh;
  }

  const mctx = _muralCtx;
  mctx.clearRect(0, 0, mw, mh);

  // Draw poster with cover-fit & slight vintage Darkest Dungeon grade
  mctx.save();
  if (flipX) {
    mctx.translate(mw, 0);
    mctx.scale(-1, 1);
  }
  const sc = Math.max(mw / img.naturalWidth, mh / img.naturalHeight);
  const dw = img.naturalWidth * sc;
  const dh = img.naturalHeight * sc;
  mctx.filter = "contrast(1.12) saturate(0.82) sepia(0.22)";
  mctx.drawImage(img, (mw - dw) * 0.5, (mh - dh) * 0.25, dw, dh);
  mctx.restore();

  // Elliptical radial mask fading smoothly to 0% alpha at the outer perimeter
  mctx.save();
  mctx.globalCompositeOperation = "destination-in";
  mctx.translate(mw * 0.5, mh * 0.48);
  mctx.scale(1.0, mh / mw);
  const rad = mw * 0.5;
  const g = mctx.createRadialGradient(0, 0, rad * 0.18, 0, 0, rad);
  g.addColorStop(0.0, "rgba(255,255,255,1.0)");
  g.addColorStop(0.45, "rgba(255,255,255,0.78)");
  g.addColorStop(0.76, "rgba(255,255,255,0.22)");
  g.addColorStop(1.0, "rgba(255,255,255,0.0)");
  mctx.fillStyle = g;
  mctx.fillRect(-rad, -rad, rad * 2, rad * 2);
  mctx.restore();

  // Soft bottom fade so it melts cleanly behind the heroes' feet
  mctx.save();
  mctx.globalCompositeOperation = "destination-in";
  const bg = mctx.createLinearGradient(0, 0, 0, mh);
  bg.addColorStop(0.0, "rgba(255,255,255,0.0)");
  bg.addColorStop(0.18, "rgba(255,255,255,1.0)");
  bg.addColorStop(0.72, "rgba(255,255,255,0.85)");
  bg.addColorStop(1.0, "rgba(255,255,255,0.0)");
  mctx.fillStyle = bg;
  mctx.fillRect(0, 0, mw, mh);
  mctx.restore();

  // Composite onto stage backdrop
  ctx.save();
  ctx.globalAlpha = alpha;
  ctx.drawImage(_muralCanvas, cx - mw * 0.5, cy - mh * 0.5, drawW, drawH);
  ctx.restore();
}

/**
 * Draws theatrical dark-crimson velvet curtains & iron valance on the stage edges.
 */
function drawStageCurtains(ctx, w, h, openProgress) {
  const closedFrac = 1 - Math.max(0, Math.min(1, openProgress));
  // Side drapes frame ~7.5% of stage width when open, sweeping to 53% when closed
  const drapeW = w * (0.075 + closedFrac * 0.455);

  const drawSide = (isRight) => {
    ctx.save();
    if (isRight) {
      ctx.translate(w, 0);
      ctx.scale(-1, 1);
    }
    const grad = ctx.createLinearGradient(0, 0, drapeW, 0);
    grad.addColorStop(0, "#190406");
    grad.addColorStop(0.32, "#38090e");
    grad.addColorStop(0.65, "#220508");
    grad.addColorStop(0.86, "#450d13");
    grad.addColorStop(1, "#0f0203");
    ctx.fillStyle = grad;

    ctx.beginPath();
    ctx.moveTo(0, 0);
    ctx.lineTo(drapeW, 0);
    ctx.bezierCurveTo(drapeW * 0.91, h * 0.36, drapeW * 0.80, h * 0.70, drapeW * 0.96, h);
    ctx.lineTo(0, h);
    ctx.closePath();
    ctx.fill();

    // Vertical heavy velvet folds
    const folds = 5;
    for (let i = 1; i < folds; i++) {
      const fx = (drapeW * i) / folds;
      ctx.strokeStyle = i % 2 === 0 ? "rgba(0,0,0,0.5)" : "rgba(135,32,38,0.22)";
      ctx.lineWidth = Math.max(2, drapeW * 0.045);
      ctx.beginPath();
      ctx.moveTo(fx, 0);
      ctx.quadraticCurveTo(fx * 0.88, h * 0.52, fx * 0.96, h);
      ctx.stroke();
    }

    // Aged brass trim along inner hem
    ctx.strokeStyle = "rgba(176, 132, 58, 0.52)";
    ctx.lineWidth = 2.2;
    ctx.beginPath();
    ctx.moveTo(drapeW - 2, 0);
    ctx.bezierCurveTo(drapeW * 0.91 - 2, h * 0.36, drapeW * 0.80 - 2, h * 0.70, drapeW * 0.96 - 2, h);
    ctx.stroke();
    ctx.restore();
  };

  drawSide(false);
  drawSide(true);

  // Subtle dark veil at the final 15% of curtain closing so the scene swap is 100% seamless
  if (closedFrac > 0.82) {
    const seamAlpha = Math.min(1, (closedFrac - 0.82) / 0.18) * 0.75;
    ctx.fillStyle = `rgba(6, 3, 3, ${seamAlpha.toFixed(3)})`;
    ctx.fillRect(0, 0, w, h);
  }
}

/**
 * Draws an overhead volumetric spotlight cone onto the stage floor.
 */
function drawSpotlight(ctx, x, floorY, topY, spread, colorRgba, intensity = 1.0) {
  ctx.save();
  ctx.globalCompositeOperation = "screen";
  const g = ctx.createLinearGradient(x, topY, x, floorY + 10);
  g.addColorStop(0, colorRgba.replace("ALPHA", String((0.30 * intensity).toFixed(3))));
  g.addColorStop(0.65, colorRgba.replace("ALPHA", String((0.12 * intensity).toFixed(3))));
  g.addColorStop(1, colorRgba.replace("ALPHA", "0"));
  ctx.fillStyle = g;
  ctx.beginPath();
  ctx.moveTo(x - spread * 0.22, topY);
  ctx.lineTo(x + spread * 0.22, topY);
  ctx.lineTo(x + spread, floorY + 8);
  ctx.lineTo(x - spread, floorY + 8);
  ctx.closePath();
  ctx.fill();

  const fg = ctx.createRadialGradient(x, floorY - 2, 4, x, floorY - 2, spread * 0.85);
  fg.addColorStop(0, colorRgba.replace("ALPHA", String((0.36 * intensity).toFixed(3))));
  fg.addColorStop(1, colorRgba.replace("ALPHA", "0"));
  ctx.fillStyle = fg;
  ctx.beginPath();
  ctx.ellipse(x, floorY - 2, spread * 0.85, 16, 0, 0, Math.PI * 2);
  ctx.fill();
  ctx.restore();
}

const PREVIEW_FILTER = createColorFilter({ brightness: 0.78, contrast: 1.08, sepia: 0.25 });
const DEPTH_DIM_FILTER = createColorFilter({ brightness: 0.86, contrast: 1.04, sepia: 0.08 });

// ============================================================================
// 1. DRAFT STAGE RENDERER (Top 50% of Championship BP View)
// ============================================================================
export class DraftStageRenderer {
  constructor(canvas, sharedSpineCache = null) {
    this.canvas = canvas;
    this.ctx = canvas.getContext("2d");
    this.spineCache = sharedSpineCache || new SpineAssetCache();
    this.bgImg = loadImage("/api/game_asset/loading_screen/loading_screen.arena_0.png");
    this.active = false;
    this.rafId = null;
    this.lastTs = 0;
    this.time = 0;

    // Theatrical curtain & smooth bench transition state
    this.curtainOpen = 0.0;
    this.targetCurtainOpen = 1.0;
    this.transferring = false;
    this.onTransferDone = null;

    // Visual slots: 4 per side ("side:index")
    this.slots = new Map();
    this.draftData = null;
    this.viewerSeat = 0;
    this.stagedHeroes = [];
    this.heroNameFn = (id) => id;

    // Background feathered guild_header murals (left & right)
    this.leftPosterHero = null;
    this.rightPosterHero = null;
    this.leftPosterAlpha = 0.0;
    this.rightPosterAlpha = 0.0;

    // Reusable WebGL rim-light & cast-shadow scratch objects (matching renderer.js final stage)
    this._bloodScratch = {
      amount: 0,
      seed: 0,
      deathsDoorPulse: 0,
      rimStrength: 0.88,
      rimDirX: 1.0,
      rimDirY: -0.25,
      rimR: 1.0,
      rimG: 0.80,
      rimB: 0.46,
    };
    this._shadowScratch = {
      alpha: 0.42,
      skewX: 0.16,
      scaleY: 0.22,
      offsetX: 0,
      offsetY: 2,
    };

    this.embers = Array.from({ length: 32 }, () => ({
      x: Math.random(),
      y: Math.random(),
      r: 1.0 + Math.random() * 2.0,
      vx: (Math.random() - 0.5) * 0.014,
      vy: -0.012 - Math.random() * 0.022,
      a: 0.25 + Math.random() * 0.55,
      phase: Math.random() * Math.PI * 2,
    }));
  }

  setHeroNameFn(fn) {
    this.heroNameFn = fn;
  }

  setPosterHeroes(leftHid, rightHid) {
    if (leftHid !== this.leftPosterHero) {
      this.leftPosterHero = leftHid;
      if (leftHid) this.leftPosterAlpha = Math.min(this.leftPosterAlpha, 0.12);
    }
    if (rightHid !== this.rightPosterHero) {
      this.rightPosterHero = rightHid;
      if (rightHid) this.rightPosterAlpha = Math.min(this.rightPosterAlpha, 0.12);
    }
  }

  setActive(on) {
    const wasActive = this.active;
    this.active = on;
    if (on) {
      if (!wasActive) {
        this.curtainOpen = 0.0;
        this.targetCurtainOpen = 1.0;
        this.transferring = false;
        this.onTransferDone = null;
        this.holdTimerSec = 0.0;
      }
      if (!this.rafId) {
        this.lastTs = performance.now();
        this._loop(this.lastTs);
      }
    } else {
      this.transferring = false;
      this.onTransferDone = null;
      this.holdTimerSec = 0.0;
      if (this.rafId) {
        cancelAnimationFrame(this.rafId);
        this.rafId = null;
      }
    }
  }

  updateDraftState(draft, viewerSeat, stagedHeroes = []) {
    this.draftData = draft;
    this.viewerSeat = viewerSeat;
    this.stagedHeroes = stagedHeroes || [];
    if (!draft) return;

    const p0Picks = draft.p0_picks || [];
    const p1Picks = draft.p1_picks || [];
    const myPending = draft.my_pending || [];

    const syncSide = (side, picks) => {
      const isMe = viewerSeat === side;
      const submitted = side === 0 ? draft.p0_submitted : draft.p1_submitted;
      const step = draft.step;
      const variant = side === 0 ? "A" : "B";

      for (let i = 0; i < 4; i++) {
        const key = `${side}:${i}`;
        let heroId = picks[i] || null;
        let isPreview = false;

        if (!heroId && isMe) {
          const slotStep = i === 0 ? "P1" : i === 1 ? "P2" : "P3";
          if (step === slotStep) {
            const pIdx = slotStep === "P3" ? i - 2 : 0;
            if (submitted && myPending[pIdx]) {
              heroId = myPending[pIdx];
              isPreview = true;
            } else if (!submitted && this.stagedHeroes[pIdx]) {
              heroId = this.stagedHeroes[pIdx];
              isPreview = true;
            }
          }
        }

        const existing = this.slots.get(key);
        if (!heroId) {
          this.slots.delete(key);
          continue;
        }
        if (!existing || existing.heroId !== heroId) {
          const entry = {
            heroId,
            variant,
            isPreview,
            spine: null,
            enterT: 0.0,
            flashT: isPreview ? 0.35 : 1.0,
          };
          this.slots.set(key, entry);
          this.spineCache.createHeroAnim(heroId, "combat", variant).then((inst) => {
            if (this.slots.get(key) === entry && inst) {
              inst.setAnimation(heroId === "abomination" ? "combat_human" : "combat", true);
              entry.spine = inst;
            }
          }).catch(() => {});
        } else {
          if (existing.isPreview && !isPreview) {
            existing.flashT = 1.0;
          }
          existing.isPreview = isPreview;
        }
      }
    };

    syncSide(0, p0Picks);
    syncSide(1, p1Picks);
  }

  /**
   * Holds briefly so both players can clearly see the final P3 picks, then smoothly
   * closes the velvet stage curtains before handing off to PartyBenchRenderer.
   */
  playTransitionToBench(onComplete, holdDelaySec = 2.6) {
    if (!this.active) {
      onComplete?.();
      return;
    }
    if (this.transferring) return;
    this.transferring = true;
    this.holdTimerSec = Math.max(0, holdDelaySec);
    this.targetCurtainOpen = this.holdTimerSec > 0 ? 1.0 : 0.0;
    this.onTransferDone = onComplete;
    if (!this.rafId) {
      this.lastTs = performance.now();
      this._loop(this.lastTs);
    }
  }

  _resize() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const rect = this.canvas.getBoundingClientRect();
    const w = Math.max(320, Math.round(rect.width * dpr));
    const h = Math.max(180, Math.round(rect.height * dpr));
    if (this.canvas.width !== w || this.canvas.height !== h) {
      this.canvas.width = w;
      this.canvas.height = h;
    }
    return { w: rect.width, h: rect.height, dpr };
  }

  _loop(ts) {
    if (!this.active) {
      this.rafId = null;
      return;
    }
    const dt = Math.min(0.05, Math.max(0.001, (ts - this.lastTs) / 1000));
    this.lastTs = ts;
    this.time += dt;

    // Smooth curtain motion: hold on P3 reveal first, then close curtains cleanly
    if (this.transferring) {
      if ((this.holdTimerSec || 0) > 0) {
        this.holdTimerSec = Math.max(0, this.holdTimerSec - dt);
        this.curtainOpen += (1.0 - this.curtainOpen) * Math.min(1, dt * 4.0);
      } else {
        this.curtainOpen = Math.max(0, this.curtainOpen - dt * 1.95);
        if (this.curtainOpen <= 0.005) {
          this.curtainOpen = 0;
          this.transferring = false;
          this.rafId = null;
          const cb = this.onTransferDone;
          this.onTransferDone = null;
          cb?.();
          return;
        }
      }
    } else {
      this.curtainOpen += (this.targetCurtainOpen - this.curtainOpen) * Math.min(1, dt * 3.8);
    }

    // Smooth fade-in for feathered background guild_header murals
    const targetL = this.leftPosterHero ? 0.44 : 0.0;
    const targetR = this.rightPosterHero ? 0.44 : 0.0;
    this.leftPosterAlpha += (targetL - this.leftPosterAlpha) * Math.min(1, dt * 4.5);
    this.rightPosterAlpha += (targetR - this.rightPosterAlpha) * Math.min(1, dt * 4.5);

    for (const entry of this.slots.values()) {
      entry.enterT = Math.min(1, entry.enterT + dt * 2.5);
      entry.flashT = Math.max(0, entry.flashT - dt * 1.6);
      if (entry.spine) entry.spine.update(dt);
    }

    for (const e of this.embers) {
      e.x += e.vx * dt;
      e.y += e.vy * dt;
      if (e.y < -0.05) { e.y = 1.05; e.x = Math.random(); }
      if (e.x < 0) e.x = 1;
      if (e.x > 1) e.x = 0;
    }

    this._render();
    this.rafId = requestAnimationFrame((t) => this._loop(t));
  }

  _render() {
    const { w, h, dpr } = this._resize();
    const ctx = this.ctx;
    ctx.save();
    ctx.scale(dpr, dpr);

    // 1. Arena loading_screen.arena_0.png backdrop
    ctx.fillStyle = "#080605";
    ctx.fillRect(0, 0, w, h);
    if (this.bgImg.complete && this.bgImg.naturalWidth > 0) {
      const iw = this.bgImg.naturalWidth;
      const ih = this.bgImg.naturalHeight;
      const sc = Math.max(w / iw, h / ih);
      const dw = iw * sc;
      const dh = ih * sc;
      ctx.save();
      ctx.filter = "brightness(0.46) contrast(1.14) sepia(0.16)";
      ctx.drawImage(this.bgImg, (w - dw) * 0.5, (h - dh) * 0.42, dw, dh);
      ctx.restore();
    }

    // 2. Feathered guild_header posters blended directly into the background (0% alpha at edges)
    const muralW = Math.min(460, w * 0.34);
    const muralH = Math.min(320, h * 0.78);
    if (this.leftPosterHero && this.leftPosterAlpha > 0.01) {
      drawFeatheredPosterMural(ctx, getGuildHeaderImg(this.leftPosterHero), w * 0.25, h * 0.46, muralW, muralH, this.leftPosterAlpha, false);
    }
    if (this.rightPosterHero && this.rightPosterAlpha > 0.01) {
      drawFeatheredPosterMural(ctx, getGuildHeaderImg(this.rightPosterHero), w * 0.75, h * 0.46, muralW, muralH, this.rightPosterAlpha, true);
    }

    // 3. Deep stage vignette & rear-center light haze (same mood as combat Last Stand)
    const floorY = h * 0.965; // Feet planted right ON TOP of the lower UI iron bar!
    const vg = ctx.createLinearGradient(0, 0, 0, h);
    vg.addColorStop(0, "rgba(7, 5, 4, 0.72)");
    vg.addColorStop(0.28, "rgba(8, 6, 5, 0.14)");
    vg.addColorStop(0.84, "rgba(10, 7, 5, 0.34)");
    vg.addColorStop(1, "rgba(5, 3, 3, 0.88)");
    ctx.fillStyle = vg;
    ctx.fillRect(0, 0, w, h);

    const flicker = 0.93 + 0.07 * Math.sin(this.time * 7.1) * Math.cos(this.time * 2.9);

    // Rear-center golden light source (matches combat final-stage rim light origin!)
    const centerGlow = ctx.createRadialGradient(w * 0.5, h * 0.46, 12, w * 0.5, h * 0.46, w * 0.36);
    centerGlow.addColorStop(0, `rgba(242, 182, 82, ${(0.24 * flicker).toFixed(3)})`);
    centerGlow.addColorStop(0.5, `rgba(178, 86, 36, ${(0.09 * flicker).toFixed(3)})`);
    centerGlow.addColorStop(1, "rgba(0, 0, 0, 0)");
    ctx.save();
    ctx.globalCompositeOperation = "screen";
    ctx.fillStyle = centerGlow;
    ctx.fillRect(0, 0, w, h);
    ctx.restore();

    // 4. Large combat-proportioned Spine heroes standing right on top of the lower UI bar
    const heroScale = Math.max(0.68, Math.min(0.92, (h / 390) * 0.82));
    const slotLabels = ["P1", "P2", "P3", "P3"];
    const leftXs = [w * 0.39, w * 0.295, w * 0.20, w * 0.105];
    const rightXs = [w * 0.61, w * 0.705, w * 0.80, w * 0.895];
    const activeStep = this.draftData?.step || "P1";

    for (let side = 0; side < 2; side++) {
      const xs = side === 0 ? leftXs : rightXs;
      const spotColor = side === 0 ? "rgba(235, 186, 98, ALPHA)" : "rgba(235, 118, 82, ALPHA)";

      // Draw outer-to-inner so front P1 hero overlaps cleanly in front
      for (let i = 3; i >= 0; i--) {
        const x = xs[i];
        const key = `${side}:${i}`;
        const entry = this.slots.get(key);
        const slotStep = slotLabels[i];
        const isActiveSlot = activeStep === slotStep && !entry;

        if (entry || isActiveSlot) {
          const intensity = (entry ? (entry.isPreview ? 0.55 : 0.95 + entry.flashT * 0.55) : 0.38) * flicker;
          drawSpotlight(ctx, x, floorY, 0, 74 * (h / 380), spotColor, intensity);
        }

        if (entry && entry.spine) {
          const ease = 1 - Math.pow(1 - entry.enterT, 3);
          const slideOffset = (1 - ease) * (side === 0 ? -70 : 70);
          const drawX = x + slideOffset;
          const alpha = (entry.isPreview ? 0.68 : 1.0) * ease;
          const flipX = side === 1;

          // EXACT combat final-stage directional rim-light shader!
          const worldToLight = drawX <= w * 0.5 ? 1.0 : -1.0;
          this._bloodScratch.rimStrength = Math.min(1.15, (0.88 + entry.flashT * 0.32) * flicker);
          this._bloodScratch.rimDirX = flipX ? -worldToLight : worldToLight;
          this._bloodScratch.rimDirY = -0.25;
          this._bloodScratch.rimR = 1.0;
          this._bloodScratch.rimG = 0.80;
          this._bloodScratch.rimB = 0.46;

          this._shadowScratch.alpha = 0.45 * alpha;
          this._shadowScratch.skewX = drawX <= w * 0.5 ? -0.22 : 0.22;

          entry.spine.draw(
            ctx,
            drawX,
            floorY,
            heroScale,
            flipX,
            alpha,
            entry.isPreview ? PREVIEW_FILTER : null,
            this._shadowScratch,
            this._bloodScratch
          );
        } else {
          // Subtle stone floor slot marker
          ctx.save();
          ctx.strokeStyle = isActiveSlot ? "rgba(232, 186, 86, 0.7)" : "rgba(128, 104, 78, 0.28)";
          ctx.lineWidth = isActiveSlot ? 2 : 1;
          ctx.beginPath();
          ctx.ellipse(x, floorY - 4, 42, 8, 0, 0, Math.PI * 2);
          ctx.stroke();
          ctx.font = "700 12px Georgia, serif";
          ctx.textAlign = "center";
          ctx.fillStyle = isActiveSlot ? "#f0c869" : "rgba(165, 146, 122, 0.5)";
          ctx.fillText(slotStep, x, floorY - 12);
          ctx.restore();
        }
      }
    }

    // 5. Floating warm dust embers
    ctx.save();
    for (const e of this.embers) {
      const px = e.x * w;
      const py = e.y * h;
      const pulse = 0.5 + 0.5 * Math.sin(this.time * 3.1 + e.phase);
      ctx.fillStyle = `rgba(248, 198, 112, ${(e.a * pulse * 0.65).toFixed(3)})`;
      ctx.beginPath();
      ctx.arc(px, py, e.r, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();

    // 6. Theatrical dark-crimson curtains
    drawStageCurtains(ctx, w, h, this.curtainOpen);

    ctx.restore();
  }
}

// ============================================================================
// 2. PARTY BENCH RENDERER (Single Big Depth Backdrop + Large Rim-Lit Heroes)
// ============================================================================
export class PartyBenchRenderer {
  constructor(canvas, sharedSpineCache = null) {
    this.canvas = canvas;
    this.ctx = canvas.getContext("2d");
    this.spineCache = sharedSpineCache || new SpineAssetCache();
    this.bgImg = loadImage("/api/game_asset/campaign/town/party_setup/background.png");
    this.focusImg = loadImage("/api/game_asset/campaign/town/party_setup/focused_hero.png");

    this.active = false;
    this.rafId = null;
    this.lastTs = 0;
    this.time = 0;

    // Seamless curtain-open animation when entering from Championship BP
    this.curtainOpen = 1.0;
    this.showCurtains = false;

    this.heroes = [];
    this.selectedSlot = 0;
    this.spines = [null, null, null, null];
    this.spineKeys = ["", "", "", ""];
    this.heroNameFn = (id) => id;

    // Smoothly fading background guild_header mural for the selected hero
    this.posterHero = null;
    this.posterAlpha = 0.0;

    this._bloodScratch = {
      amount: 0,
      seed: 0,
      deathsDoorPulse: 0,
      rimStrength: 0.88,
      rimDirX: 1.0,
      rimDirY: -0.25,
      rimR: 1.0,
      rimG: 0.80,
      rimB: 0.46,
    };
    this._shadowScratch = {
      alpha: 0.44,
      skewX: 0.14,
      scaleY: 0.22,
      offsetX: 0,
      offsetY: 2,
    };

    // Click & Press-and-Hold Drag state
    this.onSelect = null;
    this.onSwap = null;
    this.pointerDownSlot = -1;
    this.downX = 0;
    this.downY = 0;
    this.draggingSlot = -1;
    this.dragX = 0;
    this.hoverSlot = -1;
    this.dropTargetSlot = -1;
    this.holdTimer = null;

    this.embers = Array.from({ length: 24 }, () => ({
      x: Math.random(),
      y: Math.random(),
      r: 1.0 + Math.random() * 1.8,
      vx: (Math.random() - 0.5) * 0.012,
      vy: -0.010 - Math.random() * 0.018,
      a: 0.22 + Math.random() * 0.45,
      phase: Math.random() * Math.PI * 2,
    }));

    this._bindPointerEvents();
  }

  setCallbacks({ onSelect, onSwap, heroNameFn }) {
    this.onSelect = onSelect;
    this.onSwap = onSwap;
    if (heroNameFn) this.heroNameFn = heroNameFn;
  }

  /**
   * Called right after DraftStageRenderer finishes closing its curtains so the bench
   * seamlessly opens the exact same curtains onto the 4 drafted heroes!
   */
  enterFromCurtains() {
    this.curtainOpen = 0.0;
    this.showCurtains = true;
  }

  setActive(on) {
    this.active = on;
    if (on) {
      if (!this.rafId) {
        this.lastTs = performance.now();
        this._loop(this.lastTs);
      }
    } else {
      if (this.rafId) {
        cancelAnimationFrame(this.rafId);
        this.rafId = null;
      }
      this.showCurtains = false;
      this.curtainOpen = 1.0;
    }
  }

  updateParty(heroes, selectedSlot) {
    this.heroes = heroes || [];
    this.selectedSlot = selectedSlot ?? 0;

    const selHero = this.heroes[this.selectedSlot]?.hero_id || null;
    if (selHero !== this.posterHero) {
      this.posterHero = selHero;
      this.posterAlpha = 0.08;
    }

    for (let i = 0; i < 4; i++) {
      const h = this.heroes[i];
      if (!h) {
        this.spines[i] = null;
        this.spineKeys[i] = "";
        continue;
      }
      const key = `${h.hero_id}|${h.variant || "A"}`;
      if (this.spineKeys[i] !== key) {
        this.spineKeys[i] = key;
        const captureKey = key;
        this.spineCache.createHeroAnim(h.hero_id, "combat", h.variant || "A").then((inst) => {
          if (this.spineKeys[i] === captureKey && inst) {
            inst.setAnimation(h.hero_id === "abomination" ? "combat_human" : "combat", true);
            this.spines[i] = inst;
          }
        }).catch(() => {});
      }
    }
  }

  _slotXPositions(w) {
    // Visual left-to-right: Rank 4 (Back, left) -> Rank 1 (Front, right)
    return {
      3: w * 0.19,
      2: w * 0.395,
      1: w * 0.605,
      0: w * 0.81,
    };
  }

  _hitTestSlot(clientX, clientY) {
    const rect = this.canvas.getBoundingClientRect();
    const x = clientX - rect.left;
    const y = clientY - rect.top;
    if (y < 0 || y > rect.height) return -1;
    const pos = this._slotXPositions(rect.width);
    let best = -1;
    let bestDist = rect.width * 0.13;
    for (const idx of [3, 2, 1, 0]) {
      const d = Math.abs(x - pos[idx]);
      if (d < bestDist) {
        bestDist = d;
        best = idx;
      }
    }
    return best;
  }

  _bindPointerEvents() {
    this.canvas.addEventListener("pointerdown", (e) => {
      if (e.button !== 0) return;
      const slot = this._hitTestSlot(e.clientX, e.clientY);
      if (slot < 0) return;
      const rect = this.canvas.getBoundingClientRect();
      this.pointerDownSlot = slot;
      this.downX = e.clientX - rect.left;
      this.downY = e.clientY - rect.top;
      this.dragX = this.downX;
      this.dropTargetSlot = slot;
      this.canvas.setPointerCapture?.(e.pointerId);

      clearTimeout(this.holdTimer);
      this.holdTimer = setTimeout(() => {
        if (this.pointerDownSlot === slot && this.draggingSlot < 0) {
          this.draggingSlot = slot;
          this.canvas.style.cursor = "grabbing";
        }
      }, 160);
    });

    this.canvas.addEventListener("pointermove", (e) => {
      const rect = this.canvas.getBoundingClientRect();
      const x = e.clientX - rect.left;
      if (this.pointerDownSlot >= 0) {
        this.dragX = x;
        if (this.draggingSlot < 0 && Math.abs(x - this.downX) > 10) {
          clearTimeout(this.holdTimer);
          this.draggingSlot = this.pointerDownSlot;
          this.canvas.style.cursor = "grabbing";
        }
        if (this.draggingSlot >= 0) {
          const target = this._hitTestSlot(e.clientX, e.clientY);
          this.dropTargetSlot = target >= 0 ? target : this.draggingSlot;
        }
      } else {
        const hit = this._hitTestSlot(e.clientX, e.clientY);
        this.hoverSlot = hit;
        this.canvas.style.cursor = hit >= 0 ? "grab" : "default";
      }
    });

    const finishPointer = () => {
      clearTimeout(this.holdTimer);
      if (this.pointerDownSlot < 0) return;
      const from = this.pointerDownSlot;
      const wasDragging = this.draggingSlot >= 0;
      const target = this.dropTargetSlot;

      this.pointerDownSlot = -1;
      this.draggingSlot = -1;
      this.dropTargetSlot = -1;
      this.canvas.style.cursor = "grab";

      if (wasDragging && target >= 0 && target !== from) {
        this.onSwap?.(from, target);
      } else {
        this.onSelect?.(from);
      }
    };

    this.canvas.addEventListener("pointerup", finishPointer);
    this.canvas.addEventListener("pointercancel", finishPointer);
    this.canvas.addEventListener("pointerleave", () => {
      if (this.pointerDownSlot < 0) this.hoverSlot = -1;
    });
  }

  _resize() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const rect = this.canvas.getBoundingClientRect();
    const w = Math.max(320, Math.round(rect.width * dpr));
    const h = Math.max(180, Math.round(rect.height * dpr));
    if (this.canvas.width !== w || this.canvas.height !== h) {
      this.canvas.width = w;
      this.canvas.height = h;
    }
    return { w: rect.width, h: rect.height, dpr };
  }

  _loop(ts) {
    if (!this.active) return;
    const dt = Math.min(0.05, Math.max(0.001, (ts - this.lastTs) / 1000));
    this.lastTs = ts;
    this.time += dt;

    if (this.showCurtains) {
      this.curtainOpen = Math.min(1.0, this.curtainOpen + dt * 1.65);
      if (this.curtainOpen >= 0.999) {
        this.curtainOpen = 1.0;
        this.showCurtains = false;
      }
    }

    const targetPoster = this.posterHero ? 0.46 : 0.0;
    this.posterAlpha += (targetPoster - this.posterAlpha) * Math.min(1, dt * 4.2);

    for (let i = 0; i < 4; i++) {
      if (this.spines[i]) this.spines[i].update(dt);
    }
    for (const e of this.embers) {
      e.x += e.vx * dt;
      e.y += e.vy * dt;
      if (e.y < -0.05) { e.y = 1.05; e.x = Math.random(); }
      if (e.x < 0) e.x = 1;
      if (e.x > 1) e.x = 0;
    }

    this._render();
    this.rafId = requestAnimationFrame((t) => this._loop(t));
  }

  _render() {
    const { w, h, dpr } = this._resize();
    const ctx = this.ctx;
    ctx.save();
    ctx.scale(dpr, dpr);

    // 1. Single Big Depth Background: party_setup/background.png
    ctx.fillStyle = "#0a0706";
    ctx.fillRect(0, 0, w, h);
    if (this.bgImg.complete && this.bgImg.naturalWidth > 0) {
      const iw = this.bgImg.naturalWidth;
      const ih = this.bgImg.naturalHeight;
      const sc = Math.max(w / iw, h / ih);
      const dw = iw * sc;
      const dh = ih * sc;
      ctx.save();
      ctx.filter = "brightness(0.62) contrast(1.12)";
      ctx.drawImage(this.bgImg, (w - dw) * 0.5, (h - dh) * 0.56, dw, dh);
      ctx.restore();
    }

    // 2. Midground Depth Layer: Feathered guild_header poster of selected hero fading to 0% alpha!
    const pos = this._slotXPositions(w);
    const selX = pos[this.selectedSlot] ?? w * 0.5;
    if (this.posterHero && this.posterAlpha > 0.01) {
      // Anchor mural slightly toward the selected hero's side with smooth depth perspective
      const muralCx = w * 0.5 + (selX - w * 0.5) * 0.35;
      const muralW = Math.min(540, w * 0.44);
      const muralH = Math.min(340, h * 0.88);
      drawFeatheredPosterMural(ctx, getGuildHeaderImg(this.posterHero), muralCx, h * 0.44, muralW, muralH, this.posterAlpha, false);
    }

    // 3. Atmospheric BP-Style Stage Lighting & Rear-Center Golden Rim Glow
    const floorY = h * 0.965; // Feet planted right ON TOP of the lower UI bar!
    const flicker = 0.93 + 0.07 * Math.sin(this.time * 7.1) * Math.cos(this.time * 2.9);

    // BP-style dark vignette framing top & floor
    const vg = ctx.createLinearGradient(0, 0, 0, h);
    vg.addColorStop(0, "rgba(7, 5, 4, 0.72)");
    vg.addColorStop(0.28, "rgba(8, 6, 5, 0.14)");
    vg.addColorStop(0.84, "rgba(10, 7, 5, 0.34)");
    vg.addColorStop(1, "rgba(5, 3, 3, 0.88)");
    ctx.fillStyle = vg;
    ctx.fillRect(0, 0, w, h);

    // Rear-center golden light source (matching BP stage & combat final stage!)
    const centerGlow = ctx.createRadialGradient(w * 0.5, h * 0.44, 14, w * 0.5, h * 0.44, w * 0.42);
    centerGlow.addColorStop(0, `rgba(242, 182, 82, ${(0.26 * flicker).toFixed(3)})`);
    centerGlow.addColorStop(0.5, `rgba(178, 86, 36, ${(0.10 * flicker).toFixed(3)})`);
    centerGlow.addColorStop(1, "rgba(0, 0, 0, 0)");
    ctx.save();
    ctx.globalCompositeOperation = "screen";
    ctx.fillStyle = centerGlow;
    ctx.fillRect(0, 0, w, h);
    ctx.restore();

    // Overhead volumetric spotlights for every rank (stronger on selected hero)
    const focusIdx = this.draggingSlot >= 0 ? this.dropTargetSlot : this.selectedSlot;
    const fx = pos[focusIdx] ?? w * 0.5;
    for (const idx of [3, 2, 1, 0]) {
      const isFocus = idx === focusIdx;
      drawSpotlight(
        ctx,
        pos[idx],
        floorY,
        0,
        (isFocus ? 105 : 74) * (h / 340),
        "rgba(238, 186, 94, ALPHA)",
        (isFocus ? 1.05 : 0.62) * flicker
      );
    }

    if (this.focusImg.complete && this.focusImg.naturalWidth > 0) {
      const fw = Math.min(210, w * 0.22);
      const fh = fw * (this.focusImg.naturalHeight / this.focusImg.naturalWidth);
      ctx.save();
      ctx.globalAlpha = 0.88;
      ctx.drawImage(this.focusImg, fx - fw / 2, floorY - fh * 0.52, fw, fh);
      ctx.restore();
    }

    // 4. Large Combat-Scale Spine Heroes standing right on top of the lower UI bar
    const baseScale = Math.max(0.72, Math.min(0.94, (h / 360) * 0.84));

    const drawHeroSlot = (idx, isDragged) => {
      const hObj = this.heroes[idx];
      if (!hObj) return;
      const baseX = pos[idx];
      const drawX = isDragged ? Math.max(48, Math.min(w - 48, this.dragX)) : baseX;
      const isSelected = idx === this.selectedSlot;
      const isHovered = idx === this.hoverSlot;
      const isDropTarget = this.draggingSlot >= 0 && this.dropTargetSlot === idx && idx !== this.draggingSlot;
      const depthScale = baseScale * (isDragged ? 1.05 : isSelected ? 1.02 : 0.96);
      const drawY = isDragged ? floorY - 18 : floorY;

      if (isDropTarget) {
        ctx.save();
        ctx.strokeStyle = "#f4cb6b";
        ctx.lineWidth = 2.5;
        ctx.setLineDash([7, 5]);
        ctx.beginPath();
        ctx.ellipse(baseX, floorY - 4, 54, 12, 0, 0, Math.PI * 2);
        ctx.stroke();
        ctx.restore();
      }

      if (this.spines[idx]) {
        // Same BP-stage / combat final-stage directional golden rim-light shader!
        const worldToLight = drawX <= w * 0.5 ? 1.0 : -1.0;
        this._bloodScratch.rimStrength = (isDragged ? 1.12 : isSelected ? 1.0 : isHovered ? 0.92 : 0.82) * flicker;
        this._bloodScratch.rimDirX = worldToLight;
        this._bloodScratch.rimDirY = -0.25;
        this._bloodScratch.rimR = 1.0;
        this._bloodScratch.rimG = 0.80;
        this._bloodScratch.rimB = 0.46;

        this._shadowScratch.alpha = isDragged ? 0.24 : 0.46;
        this._shadowScratch.skewX = drawX <= w * 0.5 ? -0.20 : 0.20;

        this.spines[idx].draw(
          ctx,
          drawX,
          drawY,
          depthScale,
          false,
          isDragged ? 0.94 : 1.0,
          null,
          this._shadowScratch,
          this._bloodScratch
        );
      }

      // Subtle rank Roman numeral badge above hero's feet (right at UI seam)
      ctx.save();
      const rankLabel = idx === 0 ? "I · 前排" : idx === 3 ? "IV · 后排" : idx === 1 ? "II" : "III";
      ctx.font = "800 12px Georgia, serif";
      ctx.textAlign = "center";
      ctx.fillStyle = "rgba(8, 5, 4, 0.78)";
      const tagTxt = `${rankLabel} · ${this.heroNameFn(hObj.hero_id)}`;
      const tw = Math.max(76, ctx.measureText(tagTxt).width + 16);
      ctx.fillRect(baseX - tw / 2, floorY - 22, tw, 18);
      ctx.strokeStyle = isSelected ? "rgba(240, 194, 92, 0.85)" : "rgba(120, 95, 65, 0.45)";
      ctx.lineWidth = 1;
      ctx.strokeRect(baseX - tw / 2, floorY - 22, tw, 18);
      ctx.fillStyle = isSelected ? "#ffe7a8" : "#cbbba4";
      ctx.fillText(tagTxt, baseX, floorY - 9);
      ctx.restore();
    };

    // Draw unselected heroes first, then selected, then dragged on top
    for (const idx of [3, 2, 1, 0]) {
      if (idx !== this.draggingSlot && idx !== this.selectedSlot) drawHeroSlot(idx, false);
    }
    if (this.selectedSlot >= 0 && this.selectedSlot !== this.draggingSlot) {
      drawHeroSlot(this.selectedSlot, false);
    }
    if (this.draggingSlot >= 0) {
      drawHeroSlot(this.draggingSlot, true);
    }

    // Floating warm dust embers
    ctx.save();
    for (const e of this.embers) {
      const px = e.x * w;
      const py = e.y * h;
      const pulse = 0.5 + 0.5 * Math.sin(this.time * 2.9 + e.phase);
      ctx.fillStyle = `rgba(248, 198, 112, ${(e.a * pulse * 0.6).toFixed(3)})`;
      ctx.beginPath();
      ctx.arc(px, py, e.r, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();

    // Subtle control hint at top-right
    ctx.save();
    ctx.font = "600 11px Georgia, serif";
    ctx.textAlign = "right";
    ctx.fillStyle = "rgba(218, 200, 170, 0.72)";
    ctx.fillText("点击角色切换技能/饰品 · 长按左右拖动换位", w - 14, 18);
    ctx.restore();

    // Opening velvet curtains when entering seamlessly from Championship BP
    if (this.showCurtains) {
      drawStageCurtains(ctx, w, h, this.curtainOpen);
    }

    ctx.restore();
  }
}
