// Draw a posed skeleton in slot order, batching its textured triangles by blend mode.
// The caller composites the result with its Canvas2D camera and lighting.
let shared;

export function getSpineBatch() {
  if (shared === undefined) {
    const canvas = document.createElement("canvas");
    const gl = canvas.getContext("webgl", {
      alpha: true,
      premultipliedAlpha: true,
      antialias: false,
      depth: false,
      stencil: false,
      powerPreference: "high-performance",
    });
    shared = gl ? new SpineBatch(canvas, gl) : null;
    canvas.addEventListener("webglcontextlost", () => {
      if (shared) shared.ready = false;
      shared = null;
    });
  }
  return shared;
}

// Multiply two 3x3 row-major matrices: out = b * a
function mulMat3(b, a) {
  return [
    b[0] * a[0] + b[1] * a[3] + b[2] * a[6],
    b[0] * a[1] + b[1] * a[4] + b[2] * a[7],
    b[0] * a[2] + b[1] * a[5] + b[2] * a[8],
    b[3] * a[0] + b[4] * a[3] + b[5] * a[6],
    b[3] * a[1] + b[4] * a[4] + b[5] * a[7],
    b[3] * a[2] + b[4] * a[5] + b[5] * a[8],
    b[6] * a[0] + b[7] * a[3] + b[8] * a[6],
    b[6] * a[1] + b[7] * a[4] + b[8] * a[7],
    b[6] * a[2] + b[7] * a[5] + b[8] * a[8],
  ];
}

// Build a WebGL column-major 3x3 color matrix + RGB offset matching W3C CSS Filter Effects
// applied in order: brightness -> contrast -> sepia -> hueRotate.
export function createColorFilter({ brightness = 1, contrast = 1, sepia = 0, hueRotate = 0 } = {}) {
  let m = [brightness, 0, 0, 0, brightness, 0, 0, 0, brightness];
  let o = [0, 0, 0];

  if (contrast !== 1) {
    const c = contrast;
    const off = 0.5 * (1 - c);
    m = [m[0] * c, m[1] * c, m[2] * c, m[3] * c, m[4] * c, m[5] * c, m[6] * c, m[7] * c, m[8] * c];
    o = [o[0] * c + off, o[1] * c + off, o[2] * c + off];
  }

  if (sepia > 0) {
    const inv = 1 - Math.min(1, sepia);
    const sm = [
      0.393 + 0.607 * inv, 0.769 - 0.769 * inv, 0.189 - 0.189 * inv,
      0.349 - 0.349 * inv, 0.686 + 0.314 * inv, 0.168 - 0.168 * inv,
      0.272 - 0.272 * inv, 0.534 - 0.534 * inv, 0.131 + 0.869 * inv,
    ];
    const no = [
      sm[0] * o[0] + sm[1] * o[1] + sm[2] * o[2],
      sm[3] * o[0] + sm[4] * o[1] + sm[5] * o[2],
      sm[6] * o[0] + sm[7] * o[1] + sm[8] * o[2],
    ];
    m = mulMat3(sm, m);
    o = no;
  }

  if (hueRotate !== 0) {
    const rad = (hueRotate * Math.PI) / 180;
    const c = Math.cos(rad);
    const s = Math.sin(rad);
    const hm = [
      0.213 + c * 0.787 - s * 0.213, 0.715 - c * 0.715 - s * 0.715, 0.072 - c * 0.072 + s * 0.928,
      0.213 - c * 0.213 + s * 0.143, 0.715 + c * 0.285 + s * 0.140, 0.072 - c * 0.072 - s * 0.283,
      0.213 - c * 0.213 - s * 0.787, 0.715 - c * 0.715 + s * 0.715, 0.072 + c * 0.928 + s * 0.072,
    ];
    const no = [
      hm[0] * o[0] + hm[1] * o[1] + hm[2] * o[2],
      hm[3] * o[0] + hm[4] * o[1] + hm[5] * o[2],
      hm[6] * o[0] + hm[7] * o[1] + hm[8] * o[2],
    ];
    m = mulMat3(hm, m);
    o = no;
  }

  // Convert row-major m to WebGL column-major mat3
  return {
    matrix: new Float32Array([
      m[0], m[3], m[6],
      m[1], m[4], m[7],
      m[2], m[5], m[8],
    ]),
    offset: new Float32Array(o),
  };
}

const SHADOW_FILTER = {
  matrix: new Float32Array(9),
  offset: new Float32Array([0.025, 0.012, 0.016]),
};

const VERTEX_SIZE = 10;
const NO_STAIN = -2048;

class SpineBatch {
  constructor(canvas, gl) {
    this.canvas = canvas;
    this.gl = gl;
    this.textures = new WeakMap();
    this._boundTex = null;
    this.vertices = new Float32Array(16384);
    this._vboCapacity = this.vertices.byteLength;
    this._groupFirst = new Int32Array(128);
    this._groupCount = new Int32Array(128);
    this._groupAdditive = new Uint8Array(128);
    this._filterActive = false;

    const program = gl.createProgram();
    for (const [type, source] of [
      [gl.VERTEX_SHADER, `attribute vec2 pos, uv, stainUV;
        attribute vec4 color;
        uniform vec4 bounds;
        uniform vec2 imageSize;
        varying vec2 tex;
        varying vec4 tint;
        varying vec2 localPos;
        varying vec2 stainPos;
        void main() {
          vec2 p = (pos - bounds.xy) / bounds.zw;
          gl_Position = vec4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);
          tex = uv / imageSize;
          stainPos = stainUV;
          tint = color;
          localPos = pos;
        }`],
      [gl.FRAGMENT_SHADER, `precision mediump float;
        uniform sampler2D atlas;
        uniform float useFilter;
        uniform float shadowFade;
        uniform float bloodAmount;
        uniform float bloodSeed;
        uniform float deathsDoorPulse;
        uniform float rimStrength;
        uniform vec2 rimDir;
        uniform vec3 rimColor;
        uniform vec2 texelSize;
        uniform mat3 colorMatrix;
        uniform vec3 colorOffset;
        varying vec2 tex;
        varying vec4 tint;
        varying vec2 localPos;
        varying vec2 stainPos;

        float bHash(vec2 p) {
          vec3 p3 = fract(vec3(p.xyx) * 0.1031);
          p3 += dot(p3, p3.yzx + 33.33);
          return fract((p3.x + p3.y) * p3.z);
        }

        float bNoise(vec2 p) {
          vec2 i = floor(p);
          vec2 f = fract(p);
          vec2 u = f * f * (3.0 - 2.0 * f);
          return mix(
            mix(bHash(i), bHash(i + vec2(1.0, 0.0)), u.x),
            mix(bHash(i + vec2(0.0, 1.0)), bHash(i + vec2(1.0, 1.0)), u.x),
            u.y
          );
        }

        void main() {
          vec4 pixel = texture2D(atlas, tex);
          if (shadowFade > 0.5) {
            float dist = clamp(-localPos.y / 360.0, 0.0, 1.0);
            float penumbra = mix(1.0, 0.26, pow(dist, 0.85));
            float a = pixel.a * tint.a * penumbra;
            gl_FragColor = vec4(colorOffset * a, a);
            return;
          }

          float a = pixel.a * tint.a;
          if (a <= 0.0) {
            gl_FragColor = vec4(0.0);
            return;
          }

          vec3 rgb;
          if (useFilter > 0.5 || bloodAmount > 0.01 || deathsDoorPulse > 0.01 || rimStrength > 0.01) {
            rgb = (pixel.rgb / pixel.a) * tint.rgb;
            if (bloodAmount > 0.01 && pixel.a > 0.25 && stainPos.x > ${NO_STAIN / 2}.0) {
              // Sample the untrimmed attachment, so the stain deforms with its artwork.
              float alphaGate = smoothstep(0.25, 0.85, pixel.a);
              vec2 bp = stainPos;
              vec2 sp = bp * 0.011 + vec2(bloodSeed * 17.3, bloodSeed * 9.7);
              float nLarge = bNoise(sp) * 0.68 + bNoise(sp * 2.15 + 4.1) * 0.32;
              float nCluster = bNoise(bp * 0.052 + vec2(bloodSeed * 11.3, 3.7));
              float nFine = bNoise(bp * 0.11 + bloodSeed * 5.3);

              // Multi-scale spray-paint grain in attachment space
              float grainFine = bNoise(bp * 0.19 + vec2(bloodSeed * 43.1, bloodSeed * 19.7));
              float grainMed  = bHash(floor(bp * 0.16) + vec2(bloodSeed * 13.7, bloodSeed * 29.3));
              float sprayDither = (grainFine - 0.5) * 0.26 + (grainMed - 0.5) * 0.16;

              float macroField = nLarge * 0.68 + nCluster * 0.22 + nFine * 0.10;
              float amt = clamp(bloodAmount, 0.0, 1.5);
              float amt01 = clamp(amt, 0.0, 1.0);

              // Layer 1: Soft airbrush overspray mist + bold spray-paint spatter halo
              float mistThresh = mix(0.73, 0.47, amt01) - max(0.0, amt - 1.0) * 0.16;
              float softMist = smoothstep(mistThresh - 0.06, mistThresh + 0.16, macroField) * 0.46;
              float stippleDots = smoothstep(mistThresh - 0.02, mistThresh + 0.07, macroField + sprayDither);
              float sprayMask = clamp(softMist + stippleDots * 0.88, 0.0, 1.0) * alphaGate;
              if (sprayMask > 0.005) {
                vec3 sprayBlood = rgb * vec3(0.56, 0.16, 0.18) + vec3(0.18, 0.012, 0.016);
                rgb = mix(rgb, sprayBlood, sprayMask * (0.50 + 0.26 * amt01));
              }

              // Layer 2: Dense coagulated spray core + bolder aerosol spatter beads
              float darkThresh = mix(0.78, 0.57, amt01) - max(0.0, amt - 1.0) * 0.14;
              float coreMask = smoothstep(darkThresh, darkThresh + 0.055, macroField + (grainFine - 0.5) * 0.20);
              float beadMask = step(0.76, grainMed) * smoothstep(mistThresh - 0.07, mistThresh + 0.07, macroField);
              float darkMask = clamp(coreMask + beadMask * 0.78, 0.0, 1.0) * alphaGate;
              if (darkMask > 0.005) {
                vec3 darkBlood = mix(vec3(0.15, 0.006, 0.010), vec3(0.34, 0.018, 0.024), grainFine * 0.65 + nFine * 0.35);
                rgb = mix(rgb, darkBlood, darkMask * (0.88 + 0.10 * amt01));
              }
            }
            if (deathsDoorPulse > 0.01) {
              // Death's Door subtle pulsing dark-crimson vein rim glow along the sprite silhouette edge
              vec2 off = texelSize * 3.0;
              float aMin = min(
                min(texture2D(atlas, tex + vec2(off.x, 0.0)).a, texture2D(atlas, tex - vec2(off.x, 0.0)).a),
                min(texture2D(atlas, tex + vec2(0.0, off.y)).a, texture2D(atlas, tex - vec2(0.0, off.y)).a)
              );
              float edge = clamp(1.0 - aMin, 0.0, 1.0);
              float veinNoise = 0.65 + 0.35 * bNoise(localPos * 0.055);
              vec3 veinGlow = vec3(0.62, 0.025, 0.04) * veinNoise;
              rgb = mix(rgb, rgb * vec3(0.92, 0.72, 0.74) + veinGlow * 0.75, edge * deathsDoorPulse * 0.78);
              // Subtle overall heartbeat crimson breath tint
              rgb += vec3(0.08, 0.0, 0.005) * deathsDoorPulse * 0.35;
            }
            if (rimStrength > 0.01) {
              // Crisp directional rim light along the partial edge facing the rear-center light source
              vec2 nDir = normalize(rimDir);
              vec2 rOff1 = nDir * texelSize * 3.8;
              vec2 rOff2 = nDir * texelSize * 8.0;
              float aNear = texture2D(atlas, clamp(tex + rOff1, 0.0, 1.0)).a;
              float aFar = texture2D(atlas, clamp(tex + rOff2, 0.0, 1.0)).a;
              float rimEdge = clamp(1.0 - min(aNear, aFar), 0.0, 1.0);
              // Restrict rim glow strictly to the light-facing side of the character body
              vec2 fromBody = localPos - vec2(0.0, -175.0);
              float sideDot = dot(normalize(fromBody + vec2(0.0001)), vec2(nDir.x, -nDir.y));
              float sideMask = smoothstep(-0.04, 0.48, sideDot);
              rgb *= (1.0 - rimStrength * 0.22);
              rgb += rimColor * rimEdge * sideMask * rimStrength * 1.25;
            }
            if (useFilter > 0.5) {
              rgb = clamp(colorMatrix * rgb + colorOffset, 0.0, 1.0);
            }
            gl_FragColor = vec4(rgb * a, a);
          } else {
            gl_FragColor = vec4(pixel.rgb * tint.rgb, pixel.a) * tint.a;
          }
        }`]
    ]) {
      const shader = gl.createShader(type);
      gl.shaderSource(shader, source);
      gl.compileShader(shader);
      gl.attachShader(program, shader);
      gl.deleteShader(shader);
    }
    gl.linkProgram(program);
    this.ready = gl.getProgramParameter(program, gl.LINK_STATUS);
    if (!this.ready) return;
    gl.useProgram(program);
    this.bounds = gl.getUniformLocation(program, "bounds");
    this.imageSize = gl.getUniformLocation(program, "imageSize");
    this.useFilterLoc = gl.getUniformLocation(program, "useFilter");
    this.shadowFadeLoc = gl.getUniformLocation(program, "shadowFade");
    this.bloodAmountLoc = gl.getUniformLocation(program, "bloodAmount");
    this.bloodSeedLoc = gl.getUniformLocation(program, "bloodSeed");
    this.deathsDoorPulseLoc = gl.getUniformLocation(program, "deathsDoorPulse");
    this.rimStrengthLoc = gl.getUniformLocation(program, "rimStrength");
    this.rimDirLoc = gl.getUniformLocation(program, "rimDir");
    this.rimColorLoc = gl.getUniformLocation(program, "rimColor");
    this.texelSizeLoc = gl.getUniformLocation(program, "texelSize");
    this.colorMatrixLoc = gl.getUniformLocation(program, "colorMatrix");
    this.colorOffsetLoc = gl.getUniformLocation(program, "colorOffset");
    gl.uniform1f(this.useFilterLoc, 0.0);
    gl.uniform1f(this.shadowFadeLoc, 0.0);
    gl.uniform1f(this.bloodAmountLoc, 0.0);
    gl.uniform1f(this.bloodSeedLoc, 0.0);
    gl.uniform1f(this.deathsDoorPulseLoc, 0.0);
    gl.uniform1f(this.rimStrengthLoc, 0.0);
    gl.uniform2f(this.rimDirLoc, 1.0, -0.3);
    gl.uniform3f(this.rimColorLoc, 1.0, 0.80, 0.46);

    gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
    gl.bufferData(gl.ARRAY_BUFFER, this._vboCapacity, gl.DYNAMIC_DRAW);
    for (const [name, size, offset] of [["pos", 2, 0], ["uv", 2, 8], ["color", 4, 16], ["stainUV", 2, 32]]) {
      const loc = gl.getAttribLocation(program, name);
      gl.enableVertexAttribArray(loc);
      gl.vertexAttribPointer(loc, size, gl.FLOAT, false, VERTEX_SIZE * 4, offset);
    }
    gl.pixelStorei(gl.UNPACK_PREMULTIPLY_ALPHA_WEBGL, true);
    gl.enable(gl.BLEND);
    gl.enable(gl.SCISSOR_TEST);
  }

  _growGroups(needed) {
    const nextCap = Math.max(this._groupFirst.length * 2, needed);
    const nf = new Int32Array(nextCap);
    const nc = new Int32Array(nextCap);
    const na = new Uint8Array(nextCap);
    nf.set(this._groupFirst);
    nc.set(this._groupCount);
    na.set(this._groupAdditive);
    this._groupFirst = nf;
    this._groupCount = nc;
    this._groupAdditive = na;
  }

  draw(ctx, rig, x, y, scale, flip, alpha, colorFilter = null, shadow = null, blood = null) {
    if (!this.ready) return false;
    const gl = this.gl;
    let used = 0;
    let left = Infinity, top = Infinity, right = -Infinity, bottom = -Infinity;
    let numGroups = 0;
    let verts = this.vertices;

    const drawOrder = rig.drawOrder;
    const slots = rig.slots;
    for (let di = 0; di < drawOrder.length; di++) {
      const slot = slots[drawOrder[di]];
      if (!slot.attachment || slot.color[3] < 0.005) continue;
      const att = rig._getAttachment(slot.data.name, slot.attachment);
      if (!att || att.type === "boundingbox") continue;
      const region = rig._findRegion(att, slot.attachment);
      if (!region) continue;
      const quad = att.type === "region";
      const geom = quad ? rig._regionGeometry(slot, att, region) : rig._meshGeometry(slot, att, region);
      if (!geom) continue;
      const indices = quad ? QUAD : att.triangles;
      const idxLen = indices.length;
      const required = used + idxLen * VERTEX_SIZE;
      if (required > verts.length) {
        const larger = new Float32Array(Math.max(verts.length * 2, required));
        larger.set(verts);
        verts = this.vertices = larger;
      }
      const isAdd = slot.additive ? 1 : 0;
      const canStain = !isAdd && !/^shadow(?:_|$)/.test(slot.data.name);
      if (numGroups === 0 || this._groupAdditive[numGroups - 1] !== isAdd) {
        if (numGroups >= this._groupFirst.length) this._growGroups(numGroups + 1);
        this._groupFirst[numGroups] = used / VERTEX_SIZE;
        this._groupCount[numGroups] = 0;
        this._groupAdditive[numGroups] = isAdd;
        numGroups++;
      }
      this._groupCount[numGroups - 1] += idxLen;

      const worldXY = geom.worldXY;
      const texXY = geom.texXY;
      const trimTop = (region.origH || region.h) - region.h - region.offsetY;
      const c0 = slot.color[0], c1 = slot.color[1], c2 = slot.color[2], c3 = slot.color[3];
      for (let k = 0; k < idxLen; k++) {
        const i = indices[k] << 1;
        const vx = worldXY[i];
        const vy = worldXY[i + 1];
        if (vx < left) left = vx;
        if (vx > right) right = vx;
        if (vy < top) top = vy;
        if (vy > bottom) bottom = vy;
        verts[used++] = vx;
        verts[used++] = vy;
        const tx = texXY[i], ty = texXY[i + 1];
        verts[used++] = tx;
        verts[used++] = ty;
        verts[used++] = c0;
        verts[used++] = c1;
        verts[used++] = c2;
        verts[used++] = c3;
        // Undo atlas packing/rotation and restore the original trim offsets.
        const u = tx - region.x, v = ty - region.y;
        verts[used++] = canStain ? region.offsetX + (region.rotate ? region.w - v : u) : NO_STAIN;
        verts[used++] = canStain ? trimTop + (region.rotate ? u : v) : NO_STAIN;
      }
    }
    if (!used) return true;

    left = Math.floor(left) - 1;
    top = Math.floor(top) - 1;
    const w = Math.ceil(right) - left + 1;
    const h = Math.ceil(bottom) - top + 1;
    if (w <= 0 || h <= 0) return true;

    const matrix = ctx.getTransform();
    let density = Math.min(2, Math.max(0.5, scale * Math.hypot(matrix.a, matrix.b)));
    // Keep oversized FX on the fast WebGL path by capping density to fit 2048px
    const maxDensity = Math.min(2048 / w, 2048 / h);
    if (density > maxDensity) density = maxDensity;
    const pw = Math.max(1, Math.min(2048, Math.ceil(w * density)));
    const ph = Math.max(1, Math.min(2048, Math.ceil(h * density)));

    if (this.canvas.width < pw) this.canvas.width = Math.min(2048, Math.ceil(pw / 128) * 128);
    if (this.canvas.height < ph) this.canvas.height = Math.min(2048, Math.ceil(ph / 128) * 128);

    gl.viewport(0, this.canvas.height - ph, pw, ph);
    gl.scissor(0, this.canvas.height - ph, pw, ph);
    gl.clear(gl.COLOR_BUFFER_BIT);

    let tex = this.textures.get(rig.image);
    if (!tex) {
      tex = gl.createTexture();
      gl.bindTexture(gl.TEXTURE_2D, tex);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, rig.image);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
      this.textures.set(rig.image, tex);
      this._boundTex = tex;
    } else if (this._boundTex !== tex) {
      gl.bindTexture(gl.TEXTURE_2D, tex);
      this._boundTex = tex;
    }

    gl.uniform2f(this.imageSize, rig.image.width, rig.image.height);
    gl.uniform2f(this.texelSizeLoc, 1.0 / Math.max(1, rig.image.width), 1.0 / Math.max(1, rig.image.height));
    gl.uniform4f(this.bounds, left, top, w, h);

    if (verts.byteLength > this._vboCapacity) {
      this._vboCapacity = verts.byteLength;
      gl.bufferData(gl.ARRAY_BUFFER, this._vboCapacity, gl.DYNAMIC_DRAW);
    }
    gl.bufferSubData(gl.ARRAY_BUFFER, 0, verts.subarray(0, used));

    // Optional accurate ground-projected silhouette shadow pass with 3D penumbra fade
    // (reuses uploaded VBO & texture — zero extra skinning!)
    if (shadow && shadow.alpha > 0.01) {
      gl.uniform1f(this.shadowFadeLoc, 1.0);
      gl.uniform3fv(this.colorOffsetLoc, SHADOW_FILTER.offset);
      for (let g = 0; g < numGroups; g++) {
        if (this._groupAdditive[g]) continue; // skip additive glow slots in cast shadow
        gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_ALPHA);
        gl.drawArrays(gl.TRIANGLES, this._groupFirst[g], this._groupCount[g]);
      }
      ctx.save();
      ctx.translate(x + (shadow.offsetX || 0), y + (shadow.offsetY || 0));
      ctx.transform(1, 0, shadow.skewX || 0, shadow.scaleY ?? 0.28, 0, 0);
      ctx.scale(flip ? -scale : scale, scale);
      ctx.globalAlpha *= alpha * shadow.alpha;
      ctx.drawImage(this.canvas, 0, 0, pw, ph, left, top, w, h);
      ctx.restore();
      gl.uniform1f(this.shadowFadeLoc, 0.0);
      gl.clear(gl.COLOR_BUFFER_BIT);
    }

    if (blood && blood.amount > 0.01) {
      gl.uniform1f(this.bloodAmountLoc, Math.min(1.5, blood.amount));
      gl.uniform1f(this.bloodSeedLoc, blood.seed || 0.0);
    } else {
      gl.uniform1f(this.bloodAmountLoc, 0.0);
    }
    gl.uniform1f(this.deathsDoorPulseLoc, blood && blood.deathsDoorPulse ? blood.deathsDoorPulse : 0.0);
    if (blood && blood.rimStrength > 0.01) {
      gl.uniform1f(this.rimStrengthLoc, blood.rimStrength);
      gl.uniform2f(this.rimDirLoc, blood.rimDirX ?? 1.0, blood.rimDirY ?? -0.35);
      gl.uniform3f(
        this.rimColorLoc,
        blood.rimR ?? 1.0,
        blood.rimG ?? 0.80,
        blood.rimB ?? 0.46
      );
    } else {
      gl.uniform1f(this.rimStrengthLoc, 0.0);
    }

    if (colorFilter) {
      if (!this._filterActive) {
        gl.uniform1f(this.useFilterLoc, 1.0);
        this._filterActive = true;
      }
      gl.uniformMatrix3fv(this.colorMatrixLoc, false, colorFilter.matrix);
      gl.uniform3fv(this.colorOffsetLoc, colorFilter.offset);
    } else if (this._filterActive) {
      gl.uniform1f(this.useFilterLoc, 0.0);
      this._filterActive = false;
    }

    for (let g = 0; g < numGroups; g++) {
      gl.blendFunc(gl.ONE, this._groupAdditive[g] ? gl.ONE : gl.ONE_MINUS_SRC_ALPHA);
      gl.drawArrays(gl.TRIANGLES, this._groupFirst[g], this._groupCount[g]);
    }

    ctx.save();
    ctx.translate(x, y);
    ctx.scale(flip ? -scale : scale, scale);
    ctx.globalAlpha *= alpha;
    ctx.drawImage(this.canvas, 0, 0, pw, ph, left, top, w, h);
    ctx.restore();
    return true;
  }
}

const QUAD = [0, 1, 2, 2, 3, 0];
