/**
 * 3D Cylindrical Arena Background Renderer (WebGL).
 * Maps the 1920x720 Darkest Dungeon arena texture onto the interior of a 3D cylinder:
 *  - Curved cylindrical arena wall
 *  - Flat circular pit floor at y = 0
 * Uses Camera-Space Projective UV Baking from the reference static battle camera (MVP_REF):
 *  - In the static battle view, the 3D cylinder + floor matches the native 1920x720 image 1:1 with ZERO stretching!
 *  - When the camera moves (Battle Intro crane sweep or Skill Close-Up zoom/yaw/tilt), the curved wall
 *    and flat floor deform in authentic 3D perspective!
 */

const CYL_RADIUS = 1.95;
const CYL_HEIGHT = 1.65;
const CYL_HALF_ARC = 1.32;

// Reference static battle camera (used both for UV projection baking and as the neutral battle pose)
const REF_EYE_Y = 0.44;
const REF_EYE_Z = 1.05;
const REF_PITCH = -0.055;
const REF_FOV_Y = 0.68;
const REF_ASPECT = 1920 / 720;

const VERT_SRC = `
attribute vec3 aPos;
attribute vec2 aUv;
attribute float aKind; // 0.0 = wall, 1.0 = floor
uniform mat4 uMvp;
varying vec2 vUv;
varying float vKind;
varying vec3 vWorldPos;
void main() {
  vUv = aUv;
  vKind = aKind;
  vWorldPos = aPos;
  gl_Position = uMvp * vec4(aPos, 1.0);
}`;

const FRAG_SRC = `
precision mediump float;
uniform sampler2D uTex;
uniform float uBlurAmount;
uniform float uShadowDim;
varying vec2 vUv;
varying float vKind;
varying vec3 vWorldPos;

void main() {
  vec2 uv = clamp(vUv, vec2(0.001), vec2(0.999));
  vec3 col;
  if (uBlurAmount > 0.004) {
    // 9-tap 1D horizontal X-axis motion blur along cylinder azimuth / floor X
    float stepU = 0.0055 * uBlurAmount;
    col = texture2D(uTex, uv).rgb * 0.227027;
    col += texture2D(uTex, vec2(clamp(uv.x + stepU * 1.3846, 0.001, 0.999), uv.y)).rgb * 0.316216;
    col += texture2D(uTex, vec2(clamp(uv.x - stepU * 1.3846, 0.001, 0.999), uv.y)).rgb * 0.316216;
    col += texture2D(uTex, vec2(clamp(uv.x + stepU * 3.2308, 0.001, 0.999), uv.y)).rgb * 0.070270;
    col += texture2D(uTex, vec2(clamp(uv.x - stepU * 3.2308, 0.001, 0.999), uv.y)).rgb * 0.070270;
  } else {
    col = texture2D(uTex, uv).rgb;
  }

  // Dramatic Deathblow background dark-crimson blood shadow tint
  if (uShadowDim > 0.005) {
    vec3 crimsonShadow = col * vec3(0.56, 0.08, 0.09) + vec3(0.06, 0.004, 0.006);
    col = mix(col, crimsonShadow, uShadowDim);
  }

  gl_FragColor = vec4(col, 1.0);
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

function createProgram(gl) {
  const vs = compileShader(gl, gl.VERTEX_SHADER, VERT_SRC);
  const fs = compileShader(gl, gl.FRAGMENT_SHADER, FRAG_SRC);
  if (!vs || !fs) return null;
  const p = gl.createProgram();
  gl.attachShader(p, vs);
  gl.attachShader(p, fs);
  gl.bindAttribLocation(p, 0, "aPos");
  gl.bindAttribLocation(p, 1, "aUv");
  gl.bindAttribLocation(p, 2, "aKind");
  gl.linkProgram(p);
  gl.deleteShader(vs);
  gl.deleteShader(fs);
  if (!gl.getProgramParameter(p, gl.LINK_STATUS)) {
    gl.deleteProgram(p);
    return null;
  }
  return p;
}

function makePerspective(out, fovY, aspect, near, far) {
  const f = 1.0 / Math.tan(fovY * 0.5);
  const nf = 1.0 / (near - far);
  out.fill(0);
  out[0] = f / aspect;
  out[5] = f;
  out[10] = (far + near) * nf;
  out[11] = -1;
  out[14] = 2 * far * near * nf;
  return out;
}

function mulMat4(out, a, b) {
  for (let col = 0; col < 4; col++) {
    const b0 = b[col * 4], b1 = b[col * 4 + 1], b2 = b[col * 4 + 2], b3 = b[col * 4 + 3];
    out[col * 4] = a[0] * b0 + a[4] * b1 + a[8] * b2 + a[12] * b3;
    out[col * 4 + 1] = a[1] * b0 + a[5] * b1 + a[9] * b2 + a[13] * b3;
    out[col * 4 + 2] = a[2] * b0 + a[6] * b1 + a[10] * b2 + a[14] * b3;
    out[col * 4 + 3] = a[3] * b0 + a[7] * b1 + a[11] * b2 + a[15] * b3;
  }
  return out;
}

function makeViewMatrix(out, eyeX, eyeY, eyeZ, yaw, pitch, roll) {
  const cy = Math.cos(-yaw), sy = Math.sin(-yaw);
  const cp = Math.cos(-pitch), sp = Math.sin(-pitch);
  const cr = Math.cos(-roll), sr = Math.sin(-roll);

  const r00 = cr * cy - sr * sp * sy;
  const r01 = -sr * cp;
  const r02 = cr * sy + sr * sp * cy;

  const r10 = sr * cy + cr * sp * sy;
  const r11 = cr * cp;
  const r12 = sr * sy - cr * sp * cy;

  const r20 = -cp * sy;
  const r21 = sp;
  const r22 = cp * cy;

  out[0] = r00; out[4] = r01; out[8] = r02;
  out[1] = r10; out[5] = r11; out[9] = r12;
  out[2] = r20; out[6] = r21; out[10] = r22;
  out[3] = 0; out[7] = 0; out[11] = 0;
  out[12] = -(r00 * eyeX + r01 * eyeY + r02 * eyeZ);
  out[13] = -(r10 * eyeX + r11 * eyeY + r12 * eyeZ);
  out[14] = -(r20 * eyeX + r21 * eyeY + r22 * eyeZ);
  out[15] = 1;
  return out;
}

// Project a 3D world point through MVP_REF to get its exact 1:1 native screen UV
function projectRefUv(mvpRef, x, y, z) {
  const cx = mvpRef[0] * x + mvpRef[4] * y + mvpRef[8] * z + mvpRef[12];
  const cy = mvpRef[1] * x + mvpRef[5] * y + mvpRef[9] * z + mvpRef[13];
  const cw = mvpRef[3] * x + mvpRef[7] * y + mvpRef[11] * z + mvpRef[15];
  const invW = cw > 0.0001 ? 1.0 / cw : 1.0;
  return [
    (cx * invW) * 0.5 + 0.5,
    0.5 - (cy * invW) * 0.5,
  ];
}

export class Arena3DBackground {
  constructor() {
    this.canvas = document.createElement("canvas");
    this.canvas.width = 1280;
    this.canvas.height = 480;
    this.gl = this.canvas.getContext("webgl", {
      alpha: false,
      antialias: false,
      depth: true,
      stencil: false,
      preserveDrawingBuffer: false,
      powerPreference: "high-performance",
    });
    this.ready = false;
    if (!this.gl) return;

    const gl = this.gl;
    this.program = createProgram(gl);
    if (!this.program) return;

    this.uMvp = gl.getUniformLocation(this.program, "uMvp");
    this.uTex = gl.getUniformLocation(this.program, "uTex");
    this.uBlurAmount = gl.getUniformLocation(this.program, "uBlurAmount");
    this.uShadowDim = gl.getUniformLocation(this.program, "uShadowDim");

    this._proj = new Float32Array(16);
    this._view = new Float32Array(16);
    this._mvp = new Float32Array(16);

    const { vertices, indices } = this._buildArenaGeometry();
    this.indexCount = indices.length;

    this.vbo = gl.createBuffer();
    gl.bindBuffer(gl.ARRAY_BUFFER, this.vbo);
    gl.bufferData(gl.ARRAY_BUFFER, vertices, gl.STATIC_DRAW);

    this.ibo = gl.createBuffer();
    gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, this.ibo);
    gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, indices, gl.STATIC_DRAW);

    this.tex = gl.createTexture();
    this.hasTexture = false;
    gl.bindTexture(gl.TEXTURE_2D, this.tex);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);

    gl.enable(gl.DEPTH_TEST);
    gl.depthFunc(gl.LEQUAL);
    gl.clearColor(0.025, 0.012, 0.016, 1.0);

    this.canvas.addEventListener("webglcontextlost", (e) => {
      e.preventDefault();
      this.ready = false;
    });

    this.ready = true;
  }

  _buildArenaGeometry() {
    // Compute reference static camera MVP_REF so baked UVs are 100% distortion-free at neutral pose!
    const refProj = makePerspective(new Float32Array(16), REF_FOV_Y, REF_ASPECT, 0.08, 12.0);
    const refView = makeViewMatrix(new Float32Array(16), 0, REF_EYE_Y, REF_EYE_Z, 0, REF_PITCH, 0);
    const mvpRef = mulMat4(new Float32Array(16), refProj, refView);

    const verts = [];
    const indices = [];
    const segsU = 48;
    const wallRings = 10;
    const floorRings = 10;

    // 1. Curved Cylindrical Inner Wall (y from 0 up to CYL_HEIGHT, wrapping around z = -CYL_RADIUS)
    const wallBaseIdx = 0;
    for (let r = 0; r <= wallRings; r++) {
      const tv = r / wallRings;
      const y = CYL_HEIGHT * (1.0 - tv);
      for (let s = 0; s <= segsU; s++) {
        const tu = s / segsU;
        const theta = (tu - 0.5) * 2.0 * CYL_HALF_ARC;
        const x = Math.sin(theta) * CYL_RADIUS;
        const z = -Math.cos(theta) * CYL_RADIUS;
        const [u, v] = projectRefUv(mvpRef, x, y, z);
        verts.push(x, y, z, u, v, 0.0);
      }
    }
    const stride = segsU + 1;
    for (let r = 0; r < wallRings; r++) {
      for (let s = 0; s < segsU; s++) {
        const a = wallBaseIdx + r * stride + s;
        const b = a + 1;
        const c = a + stride;
        const d = c + 1;
        indices.push(a, c, b, b, c, d);
      }
    }

    // 2. Flat Perspective Pit Floor (y = 0, from curved cylinder wall base forward to front edge)
    const floorBaseIdx = verts.length / 6;
    for (let r = 0; r <= floorRings; r++) {
      const tr = r / floorRings;
      for (let s = 0; s <= segsU; s++) {
        const tu = s / segsU;
        const theta = (tu - 0.5) * 2.0 * CYL_HALF_ARC;
        const backX = Math.sin(theta) * CYL_RADIUS;
        const backZ = -Math.cos(theta) * CYL_RADIUS;
        const frontX = (tu - 0.5) * 2.0 * (CYL_RADIUS * 1.15);
        const frontZ = 0.92;
        const x = backX + (frontX - backX) * tr;
        const z = backZ + (frontZ - backZ) * tr;
        const [u, v] = projectRefUv(mvpRef, x, 0.0, z);
        verts.push(x, 0.0, z, u, v, 1.0);
      }
    }
    for (let r = 0; r < floorRings; r++) {
      for (let s = 0; s < segsU; s++) {
        const a = floorBaseIdx + r * stride + s;
        const b = a + 1;
        const c = a + stride;
        const d = c + 1;
        indices.push(a, c, b, b, c, d);
      }
    }

    return {
      vertices: new Float32Array(verts),
      indices: new Uint16Array(indices),
    };
  }

  setImage(img) {
    if (!this.ready || !img) return;
    const gl = this.gl;
    gl.bindTexture(gl.TEXTURE_2D, this.tex);
    gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, img);
    this.hasTexture = true;
  }

  render(opts = {}) {
    if (!this.ready || !this.hasTexture) return null;
    const gl = this.gl;

    const camZoom = opts.camZoom ?? 1.0;
    const camTilt = opts.camTilt ?? 0.0;
    const camOffsetX = opts.camOffsetX ?? 0.0;
    const camOffsetY = opts.camOffsetY ?? 0.0;
    const introT = opts.introT ?? 0.0;
    const blurAmount = opts.blurAmount ?? 0.0;
    const shadowDim = opts.shadowDim ?? 0.0;

    // At neutral static pose (camZoom=1, camTilt=0, camOffset=0, introT=0), this equals MVP_REF -> 1:1 native image!
    // Battle Intro starts from a dramatic top-down overhead crane shot swooping down into the cylindrical pit!
    const zoomDelta = Math.max(0, camZoom - 1.0);
    const eyeX = camOffsetX * 0.36 + Math.sin(introT * Math.PI) * 0.10;
    const eyeY = REF_EYE_Y - camOffsetY * 0.12 + introT * 1.18;
    const eyeZ = REF_EYE_Z - zoomDelta * 0.56 + introT * 0.52;
    const yaw = -camOffsetX * 0.09 - introT * 0.04;
    const pitch = REF_PITCH - camOffsetY * 0.06 - introT * 0.66;
    const roll = camTilt;
    const fovY = Math.max(0.44, REF_FOV_Y - zoomDelta * 0.20 + introT * 0.16);

    makePerspective(this._proj, fovY, REF_ASPECT, 0.08, 12.0);
    makeViewMatrix(this._view, eyeX, eyeY, eyeZ, yaw, pitch, roll);
    mulMat4(this._mvp, this._proj, this._view);

    gl.viewport(0, 0, this.canvas.width, this.canvas.height);
    gl.clear(gl.COLOR_BUFFER_BIT | gl.DEPTH_BUFFER_BIT);

    gl.useProgram(this.program);
    gl.bindBuffer(gl.ARRAY_BUFFER, this.vbo);
    gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 24, 0);
    gl.enableVertexAttribArray(0);
    gl.vertexAttribPointer(1, 2, gl.FLOAT, false, 24, 12);
    gl.enableVertexAttribArray(1);
    gl.vertexAttribPointer(2, 1, gl.FLOAT, false, 24, 20);
    gl.enableVertexAttribArray(2);
    gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, this.ibo);

    gl.activeTexture(gl.TEXTURE0);
    gl.bindTexture(gl.TEXTURE_2D, this.tex);
    gl.uniform1i(this.uTex, 0);
    gl.uniformMatrix4fv(this.uMvp, false, this._mvp);
    gl.uniform1f(this.uBlurAmount, blurAmount);
    gl.uniform1f(this.uShadowDim, shadowDim);

    gl.drawElements(gl.TRIANGLES, this.indexCount, gl.UNSIGNED_SHORT, 0);
    return this.canvas;
  }
}

export function createArena3DBackground() {
  const bg = new Arena3DBackground();
  return bg.ready ? bg : null;
}
