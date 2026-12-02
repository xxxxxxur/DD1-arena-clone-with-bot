/**
 * High-performance WebGL Post-Processing Pipeline for Darkest Dungeon: The Butcher's Circus.
 * - Bloom: 1/4-resolution soft-knee bright-pass + 2-iteration separable X/Y 9-tap Gaussian blur (5 tiny passes)
 * - Radial Chromatic Aberration (CA): subtle gothic edge dispersion, dynamically boosted on impact/crit/shake
 * - Film Grain / Noise: luminance-weighted animated organic film grain
 * Presents directly to the visible WebGL canvas with zero readback to Canvas2D.
 */

const VERT_SRC = `
attribute vec2 aPos;
varying vec2 vUv;
void main() {
  vUv = aPos * 0.5 + 0.5;
  gl_Position = vec4(aPos, 0.0, 1.0);
}`;

// Pass 1: 1/4-res soft-knee bright-pass extraction
const BRIGHT_FRAG_SRC = `
precision mediump float;
uniform sampler2D uTex;
uniform float uThreshold;
uniform float uKnee;
varying vec2 vUv;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  float br = max(c.r, max(c.g, c.b));
  float soft = clamp(br - uThreshold + uKnee, 0.0, 2.0 * uKnee);
  soft = (soft * soft) / max(0.0001, 4.0 * uKnee);
  float contrib = max(soft, br - uThreshold) / max(br, 0.0001);
  gl_FragColor = vec4(c * contrib, 1.0);
}`;

// Pass 2/3/4/5: Separable 1D Gaussian blur (X or Y axis via uDir)
// Uses exact Darkest Dungeon 5-tap hardware-bilinear-interpolated 9-tap Gaussian kernel
const BLUR_FRAG_SRC = `
precision mediump float;
uniform sampler2D uTex;
uniform vec2 uDir;
varying vec2 vUv;
void main() {
  vec3 sum = texture2D(uTex, vUv).rgb * 0.2270270270;
  vec2 off1 = uDir * 1.3846153846;
  vec2 off2 = uDir * 3.2307692308;
  sum += texture2D(uTex, vUv + off1).rgb * 0.3162162162;
  sum += texture2D(uTex, vUv - off1).rgb * 0.3162162162;
  sum += texture2D(uTex, vUv + off2).rgb * 0.0702702703;
  sum += texture2D(uTex, vUv - off2).rgb * 0.0702702703;
  gl_FragColor = vec4(sum, 1.0);
}`;

// Final Pass: Radial Chromatic Aberration + Soft-Additive Bloom + Film Grain + Deathblow B&W/Crimson Freeze
const COMPOSITE_FRAG_SRC = `
precision mediump float;
uniform sampler2D uScene;
uniform sampler2D uBloom;
uniform float uBloomIntensity;
uniform float uCaAmount;
uniform float uGrainAmount;
uniform float uDeathblowMix;
uniform float uBwMix;
uniform float uTime;
varying vec2 vUv;

float hash12(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}

void main() {
  // Pure Radial Chromatic Aberration expanding outward from screen center (zero at center, dramatic prism split toward edges)
  vec2 fromCenter = vUv - 0.5;
  float r2 = dot(fromCenter, fromCenter);
  float burst = max(0.0, uCaAmount - 0.010);
  vec2 caShift = fromCenter * (r2 * uCaAmount + burst * 0.48);

  vec3 col;
  if (uCaAmount > 0.0001) {
    // Authentic CMYK print-plate misregistration (Cyan, Magenta, Yellow plates shifted radially; Key black anchored!)
    vec2 shiftC = caShift * vec2(1.0, 0.32);
    vec2 shiftM = vec2(-caShift.x * 0.85, caShift.y * 0.72);
    vec2 shiftY = vec2(caShift.x * 0.22, -caShift.y * 1.05);

    vec3 sC = texture2D(uScene, clamp(vUv + shiftC, 0.0, 1.0)).rgb;
    vec3 sM = texture2D(uScene, clamp(vUv + shiftM, 0.0, 1.0)).rgb;
    vec3 sY = texture2D(uScene, clamp(vUv + shiftY, 0.0, 1.0)).rgb;
    vec3 sK = texture2D(uScene, vUv).rgb;

    float kC = 1.0 - max(sC.r, max(sC.g, sC.b));
    float kM = 1.0 - max(sM.r, max(sM.g, sM.b));
    float kY = 1.0 - max(sY.r, max(sY.g, sY.b));
    float K  = 1.0 - max(sK.r, max(sK.g, sK.b));

    float C = (1.0 - sC.r - kC) / max(0.001, 1.0 - kC);
    float M = (1.0 - sM.g - kM) / max(0.001, 1.0 - kM);
    float Y = (1.0 - sY.b - kY) / max(0.001, 1.0 - kY);

    col = (1.0 - vec3(C, M, Y)) * (1.0 - K);
  } else {
    col = texture2D(uScene, vUv).rgb;
  }

  // Spray-painted / airbrushed stipple Bloom (cohesive bright core, grainy aerosol-stippled outer halo!)
  vec3 bloom = texture2D(uBloom, vUv).rgb;
  if (uBloomIntensity > 0.0005) {
    float bLuma = dot(bloom, vec3(0.299, 0.587, 0.114));
    float sp1 = hash12(floor(gl_FragCoord.xy * 0.42));
    float sp2 = hash12(floor(gl_FragCoord.xy * 0.21) + vec2(17.3, 31.7));
    float sprayGrain = sp1 * 0.62 + sp2 * 0.38;
    float sprayMask = mix(0.42, 1.34, smoothstep(0.16, 0.78, sprayGrain + bLuma * 0.58));
    col += bloom * sprayMask * uBloomIntensity * (1.0 - col * (0.25 - uDeathblowMix * 0.20));
  }

  // Deathblow 3-Tone Impact-Frame Polish: keep black attacker pure black, push white highlights pure white & reds vivid!
  if (uDeathblowMix > 0.005) {
    float luma = dot(col, vec3(0.299, 0.587, 0.114));
    float hi = smoothstep(0.62, 0.95, luma);
    vec3 impact = col + vec3(0.28, 0.28, 0.30) * hi;
    col = mix(col, impact, uDeathblowMix);
  }

  // Luminance-weighted animated Film Grain
  if (uGrainAmount > 0.0001) {
    float n = hash12(gl_FragCoord.xy + vec2(fract(uTime * 1.37) * 251.0, fract(uTime * 2.13) * 197.0)) - 0.5;
    float luma = dot(col, vec3(0.299, 0.587, 0.114));
    float mask = 1.0 - smoothstep(0.55, 1.0, luma) * 0.55;
    col += n * uGrainAmount * mask;
  }

  // Smooth fade to dramatic high-contrast black-and-white (match-ending Deathblow outro)
  if (uBwMix > 0.005) {
    float bwLuma = dot(col, vec3(0.299, 0.587, 0.114));
    float bwContrast = clamp((bwLuma - 0.5) * 1.18 + 0.46, 0.0, 1.0);
    col = mix(col, vec3(bwContrast), uBwMix);
  }

  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}`;

function compileShader(gl, type, src) {
  const s = gl.createShader(type);
  gl.shaderSource(s, src);
  gl.compileShader(s);
  if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) {
    gl.deleteShader(s);
    return null;
  }
  return s;
}

function createProgram(gl, vertSrc, fragSrc) {
  const vs = compileShader(gl, gl.VERTEX_SHADER, vertSrc);
  const fs = compileShader(gl, gl.FRAGMENT_SHADER, fragSrc);
  if (!vs || !fs) return null;
  const prog = gl.createProgram();
  gl.attachShader(prog, vs);
  gl.attachShader(prog, fs);
  gl.bindAttribLocation(prog, 0, "aPos");
  gl.linkProgram(prog);
  gl.deleteShader(vs);
  gl.deleteShader(fs);
  if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
    gl.deleteProgram(prog);
    return null;
  }
  return prog;
}

function createRenderTarget(gl, w, h) {
  const tex = gl.createTexture();
  gl.bindTexture(gl.TEXTURE_2D, tex);
  gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, w, h, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);

  const fbo = gl.createFramebuffer();
  gl.bindFramebuffer(gl.FRAMEBUFFER, fbo);
  gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, tex, 0);
  gl.bindFramebuffer(gl.FRAMEBUFFER, null);
  return { fbo, tex, w, h };
}

export class PostProcessor {
  constructor(canvas) {
    this.canvas = canvas;
    this.gl = canvas.getContext("webgl", {
      alpha: false,
      antialias: false,
      depth: false,
      stencil: false,
      preserveDrawingBuffer: false,
      powerPreference: "high-performance",
    });
    this.ready = false;
    if (!this.gl) return;

    const gl = this.gl;
    this.progBright = createProgram(gl, VERT_SRC, BRIGHT_FRAG_SRC);
    this.progBlur = createProgram(gl, VERT_SRC, BLUR_FRAG_SRC);
    this.progComp = createProgram(gl, VERT_SRC, COMPOSITE_FRAG_SRC);
    if (!this.progBright || !this.progBlur || !this.progComp) return;

    // Cache uniform locations
    this.uBright = {
      tex: gl.getUniformLocation(this.progBright, "uTex"),
      threshold: gl.getUniformLocation(this.progBright, "uThreshold"),
      knee: gl.getUniformLocation(this.progBright, "uKnee"),
    };
    this.uBlur = {
      tex: gl.getUniformLocation(this.progBlur, "uTex"),
      dir: gl.getUniformLocation(this.progBlur, "uDir"),
    };
    this.uComp = {
      scene: gl.getUniformLocation(this.progComp, "uScene"),
      bloom: gl.getUniformLocation(this.progComp, "uBloom"),
      bloomIntensity: gl.getUniformLocation(this.progComp, "uBloomIntensity"),
      caAmount: gl.getUniformLocation(this.progComp, "uCaAmount"),
      grainAmount: gl.getUniformLocation(this.progComp, "uGrainAmount"),
      deathblowMix: gl.getUniformLocation(this.progComp, "uDeathblowMix"),
      bwMix: gl.getUniformLocation(this.progComp, "uBwMix"),
      time: gl.getUniformLocation(this.progComp, "uTime"),
    };

    // Full-screen triangle strip quad
    const vbo = gl.createBuffer();
    gl.bindBuffer(gl.ARRAY_BUFFER, vbo);
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]), gl.STATIC_DRAW);
    gl.enableVertexAttribArray(0);
    gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0);

    // Scene texture (uploaded from 2D canvas once per frame)
    this.sceneTex = gl.createTexture();
    gl.bindTexture(gl.TEXTURE_2D, this.sceneTex);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);

    this.fboA = null;
    this.fboB = null;
    this._bw = 0;
    this._bh = 0;

    canvas.addEventListener("webglcontextlost", (e) => {
      e.preventDefault();
      this.ready = false;
    });

    this.ready = true;
  }

  _ensureTargets(w, h) {
    const bw = Math.max(64, w >> 2);
    const bh = Math.max(64, h >> 2);
    if (this._bw === bw && this._bh === bh && this.fboA && this.fboB) return;
    const gl = this.gl;
    if (this.fboA) {
      gl.deleteFramebuffer(this.fboA.fbo);
      gl.deleteTexture(this.fboA.tex);
    }
    if (this.fboB) {
      gl.deleteFramebuffer(this.fboB.fbo);
      gl.deleteTexture(this.fboB.tex);
    }
    this.fboA = createRenderTarget(gl, bw, bh);
    this.fboB = createRenderTarget(gl, bw, bh);
    this._bw = bw;
    this._bh = bh;
  }

  render(sourceCanvas, opts = {}) {
    if (!this.ready) return false;
    const gl = this.gl;
    const w = sourceCanvas.width;
    const h = sourceCanvas.height;
    if (w <= 0 || h <= 0) return false;

    if (this.canvas.width !== w || this.canvas.height !== h) {
      this.canvas.width = w;
      this.canvas.height = h;
    }
    this._ensureTargets(w, h);

    const threshold = opts.bloomThreshold ?? 0.56;
    const knee = opts.bloomKnee ?? 0.28;
    const bloomIntensity = opts.bloomIntensity ?? 0.42;
    const caAmount = opts.caAmount ?? 0.0065;
    const grainAmount = opts.grainAmount ?? 0.032;
    const deathblowMix = opts.deathblowMix ?? 0.0;
    const bwMix = opts.bwMix ?? 0.0;
    const time = opts.time ?? 0;

    // Upload 2D scene canvas to GPU texture (flipped Y so vUv=(0,0) is bottom-left)
    gl.activeTexture(gl.TEXTURE0);
    gl.bindTexture(gl.TEXTURE_2D, this.sceneTex);
    gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, true);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, sourceCanvas);

    if (bloomIntensity > 0.0005) {
      const bw = this._bw;
      const bh = this._bh;
      const invBw = 1.0 / bw;
      const invBh = 1.0 / bh;

      // Pass 1: Bright-pass + 1/4 downsample -> fboA
      gl.bindFramebuffer(gl.FRAMEBUFFER, this.fboA.fbo);
      gl.viewport(0, 0, bw, bh);
      gl.useProgram(this.progBright);
      gl.uniform1i(this.uBright.tex, 0);
      gl.uniform1f(this.uBright.threshold, threshold);
      gl.uniform1f(this.uBright.knee, knee);
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

      // 2-iteration separable X/Y Gaussian blur (H1 -> V1 -> H2 -> V2) on 1/4-res FBOs
      gl.useProgram(this.progBlur);
      gl.uniform1i(this.uBlur.tex, 0);

      // Iteration 1 - Horizontal X (fboA -> fboB)
      gl.bindFramebuffer(gl.FRAMEBUFFER, this.fboB.fbo);
      gl.bindTexture(gl.TEXTURE_2D, this.fboA.tex);
      gl.uniform2f(this.uBlur.dir, invBw, 0.0);
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

      // Iteration 1 - Vertical Y (fboB -> fboA)
      gl.bindFramebuffer(gl.FRAMEBUFFER, this.fboA.fbo);
      gl.bindTexture(gl.TEXTURE_2D, this.fboB.tex);
      gl.uniform2f(this.uBlur.dir, 0.0, invBh);
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

      // Iteration 2 - Horizontal X wider stride (fboA -> fboB)
      gl.bindFramebuffer(gl.FRAMEBUFFER, this.fboB.fbo);
      gl.bindTexture(gl.TEXTURE_2D, this.fboA.tex);
      gl.uniform2f(this.uBlur.dir, invBw * 1.65, 0.0);
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

      // Iteration 2 - Vertical Y wider stride (fboB -> fboA)
      gl.bindFramebuffer(gl.FRAMEBUFFER, this.fboA.fbo);
      gl.bindTexture(gl.TEXTURE_2D, this.fboB.tex);
      gl.uniform2f(this.uBlur.dir, 0.0, invBh * 1.65);
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
    }

    // Final Composite: Radial CA + Bloom + Film Grain -> visible canvas
    gl.bindFramebuffer(gl.FRAMEBUFFER, null);
    gl.viewport(0, 0, w, h);
    gl.useProgram(this.progComp);
    gl.activeTexture(gl.TEXTURE0);
    gl.bindTexture(gl.TEXTURE_2D, this.sceneTex);
    gl.uniform1i(this.uComp.scene, 0);
    gl.activeTexture(gl.TEXTURE1);
    gl.bindTexture(gl.TEXTURE_2D, this.fboA.tex);
    gl.uniform1i(this.uComp.bloom, 1);
    gl.uniform1f(this.uComp.bloomIntensity, bloomIntensity);
    gl.uniform1f(this.uComp.caAmount, caAmount);
    gl.uniform1f(this.uComp.grainAmount, grainAmount);
    gl.uniform1f(this.uComp.deathblowMix, deathblowMix);
    gl.uniform1f(this.uComp.bwMix, bwMix);
    gl.uniform1f(this.uComp.time, time);
    gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

    return true;
  }
}

export function createPostProcessor(canvas) {
  const pp = new PostProcessor(canvas);
  return pp.ready ? pp : null;
}
