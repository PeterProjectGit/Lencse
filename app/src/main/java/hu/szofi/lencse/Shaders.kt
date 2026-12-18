package hu.szofi.lencse

/**
 * Minden GLSL egy helyen. A filterkönyvtár (FILTERS) ugyanaz az élő előnézetben (kamera-OES textúra)
 * és a kész fotón (sima 2D textúra) – ezért pontosan azt kapod a képen, amit a kijelzőn láttál.
 *
 * Koordináták: `iuv` = a kép saját, álló helyzetű koordinátája (0..1, bal alsó sarok az origó).
 */
object Shaders {

    const val VS = """#version 300 es
layout(location=0) in vec2 aPos;
out vec2 vUv;
uniform vec4 uQuad; // NDC: x0,y0,x1,y1
void main(){
    vec2 p = mix(uQuad.xy, uQuad.zw, aPos);
    vUv = aPos;
    gl_Position = vec4(p, 0.0, 1.0);
}"""

    // ---------------------------------------------------------------- forrás-fejlécek
    const val HEAD_OES = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uCam;
uniform mat4 uTexM;
uniform float uCrop;
vec3 SRC(vec2 u){
    vec2 t = 0.5 + (u - 0.5) / uCrop;
    return texture(uCam, (uTexM * vec4(t, 0.0, 1.0)).xy).rgb;
}
"""

    const val HEAD_2D = """#version 300 es
precision highp float;
uniform sampler2D uCam;
uniform float uCrop;
uniform mat2 uRot;        // EXIF-forgatás: kimenet → forráskép
vec3 SRC(vec2 u){
    vec2 t = 0.5 + (u - 0.5) / uCrop;
    t = 0.5 + uRot * (t - 0.5);
    return texture(uCam, vec2(t.x, 1.0 - t.y)).rgb;
}
"""

    // ---------------------------------------------------------------- közös segédfüggvények
    const val COMMON = """
const float TAU = 6.28318530718;
uniform float uTime;
float luma(vec3 c){ return dot(c, vec3(0.299, 0.587, 0.114)); }
vec3 hsv2rgb(vec3 c){
    vec3 p = abs(fract(c.xxx + vec3(0.0, 2.0/3.0, 1.0/3.0)) * 6.0 - 3.0);
    return c.z * mix(vec3(1.0), clamp(p - 1.0, 0.0, 1.0), c.y);
}
vec3 rgb2hsv(vec3 c){
    vec4 K = vec4(0.0, -1.0/3.0, 2.0/3.0, -1.0);
    vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
    vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
    float d = q.x - min(q.w, q.y);
    return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + 1e-10)), d / (q.x + 1e-10), q.x);
}
float hash12(vec2 p){ vec3 p3 = fract(vec3(p.xyx) * 0.1031); p3 += dot(p3, p3.yzx + 33.33); return fract((p3.x + p3.y) * p3.z); }
float vnoise(vec2 p){
    vec2 i = floor(p), f = fract(p); vec2 u = f*f*(3.0-2.0*f);
    return mix(mix(hash12(i), hash12(i+vec2(1,0)), u.x), mix(hash12(i+vec2(0,1)), hash12(i+vec2(1,1)), u.x), u.y);
}
// teljes szivárvány-paletta (iq-féle koszinusz paletta)
vec3 rainbow(float x){ return 0.5 + 0.5 * cos(TAU * (x + vec3(0.0, 0.333, 0.667))); }
// „soha ne legyen csupa zöld”: a zöld-domináns tónusokat cián/sárga felé húzzuk
vec3 deGreen(vec3 c){
    float m = max(c.r, c.b);
    float over = max(0.0, c.g - m);
    c.g -= over * 0.55; c.b += over * 0.25; c.r += over * 0.15;
    return c;
}
mat2 rot(float a){ float s = sin(a), c = cos(a); return mat2(c, -s, s, c); }
"""

    // ---------------------------------------------------------------- filterek
    const val FILTERS = """
uniform vec2 uPx;          // egy „virtuális pixel” a kép-koordinátákban (felbontásfüggetlen)
uniform vec3 uCal;         // árnyék-kalibráció: R, B eltolás (0..255), knee
uniform float uSat, uCon, uFade, uVig, uGrain, uHal, uGlow, uAmt;
uniform vec3 uSh, uHi, uWb, uBw;
uniform int uTrip;         // -1: normál filter, 0..: trip filter

vec3 calib(vec3 c){
    float l = luma(c) * 255.0;
    float k = max(0.0, 1.0 - l / uCal.z);
    c.r -= uCal.x * k / 255.0; c.b -= uCal.y * k / 255.0;
    return c;
}

vec3 normalLook(vec2 u){
    vec3 c = SRC(u);
    if (uAmt < 0.001) return c;                 // Natúr: semmi feldolgozás
    vec3 o = calib(c) * uWb;
    if (uHal > 0.0) {                           // halation: piros fényudvar a csúcsfények körül (Cinestill)
        vec3 h = vec3(0.0); float r = 9.0;
        for (int i = 0; i < 8; i++) {
            float a = float(i) * 0.785398;
            vec3 s = SRC(u + vec2(cos(a), sin(a)) * uPx * r);
            h += max(s - 0.72, 0.0);
        }
        o += vec3(1.0, 0.28, 0.12) * luma(h) * uHal;
    }
    if (uGlow > 0.0) {                          // lágy álomfény
        vec3 g = (SRC(u + vec2(uPx.x * 7.0, 0.0)) + SRC(u - vec2(uPx.x * 7.0, 0.0)) +
                  SRC(u + vec2(0.0, uPx.y * 7.0)) + SRC(u - vec2(0.0, uPx.y * 7.0))) * 0.25;
        o = mix(o, max(o, g), uGlow);
    }
    float l = luma(o);
    if (dot(uBw, uBw) > 0.0) o = vec3(dot(o, uBw));
    else o = vec3(l) + (o - vec3(l)) * uSat;
    float t = clamp(l, 0.0, 1.0);
    o += (uSh * (1.0 - t) * (1.0 - t) + uHi * t * t) / 255.0;
    o = clamp(o, 0.0, 1.0);
    vec3 s = o * o * (3.0 - 2.0 * o);
    o = o + (s - o) * clamp((uCon - 1.0) * 2.2, -1.0, 1.0);
    o = uFade / 255.0 + o * (1.0 - uFade / 255.0);
    vec2 d = u - 0.5;
    o *= 1.0 - uVig * dot(d, d) * 2.0;
    float n = hash12(floor(u / uPx) + fract(uTime) * 91.0);
    o += (n - 0.5) * uGrain / 128.0;
    return mix(c, clamp(o, 0.0, 1.0), uAmt);
}

// ---- trip filterek: „fotó egy másik univerzumból”
vec3 sobel(vec2 u, out float mag, out float ang){
    float tl = luma(SRC(u + uPx * vec2(-2.0, 2.0))), t = luma(SRC(u + uPx * vec2(0.0, 2.0))), tr = luma(SRC(u + uPx * vec2(2.0, 2.0)));
    float l = luma(SRC(u + uPx * vec2(-2.0, 0.0))), r = luma(SRC(u + uPx * vec2(2.0, 0.0)));
    float bl = luma(SRC(u + uPx * vec2(-2.0, -2.0))), b = luma(SRC(u + uPx * vec2(0.0, -2.0))), br = luma(SRC(u + uPx * vec2(2.0, -2.0)));
    float gx = -tl - 2.0*l - bl + tr + 2.0*r + br;
    float gy = -bl - 2.0*b - br + tl + 2.0*t + tr;
    mag = length(vec2(gx, gy)); ang = atan(gy, gx);
    return vec3(gx, gy, 0.0);
}

vec3 ironbow(float x){
    x = clamp(x, 0.0, 1.0);
    vec3 c = mix(vec3(0.02, 0.0, 0.08), vec3(0.35, 0.0, 0.55), smoothstep(0.0, 0.25, x));
    c = mix(c, vec3(0.9, 0.05, 0.35), smoothstep(0.2, 0.45, x));
    c = mix(c, vec3(1.0, 0.45, 0.0), smoothstep(0.42, 0.68, x));
    c = mix(c, vec3(1.0, 0.92, 0.2), smoothstep(0.65, 0.88, x));
    return mix(c, vec3(1.0), smoothstep(0.88, 1.0, x));
}

vec3 tripLook(vec2 u, int id){
    float t = uTime;
    if (id == 0) {                                   // HŐKAMERA
        vec3 c = (SRC(u) * 2.0 + SRC(u + uPx * 3.0) + SRC(u - uPx * 3.0)) * 0.25;
        float m, a; sobel(u, m, a);
        return ironbow(pow(luma(c), 0.85) + m * 0.35 + 0.04 * sin(t * 1.7 + u.y * 9.0));
    }
    if (id == 1) {                                   // AEROCHROME (infravörös film)
        vec3 c = SRC(u);
        vec3 o = vec3(c.g * 1.15 + c.r * 0.15, c.r * 0.75 + c.b * 0.1, c.b * 0.95 + c.g * 0.12);
        float l = luma(o);
        o = vec3(l) + (o - vec3(l)) * 1.45;
        o.b += (1.0 - l) * 0.06;
        vec3 s = clamp(o, 0.0, 1.0); return s + (s * s * (3.0 - 2.0 * s) - s) * 0.35;
    }
    if (id == 2) {                                   // AURA: neon szivárvány-körvonalak
        float m, a; sobel(u, m, a);
        vec3 c = SRC(u);
        vec3 base = vec3(luma(c)) * vec3(0.18, 0.12, 0.3) + c * 0.22;
        vec3 neon = hsv2rgb(vec3(fract(a / TAU + luma(c) * 0.8 + t * 0.08), 0.9, 1.0));
        return base + neon * smoothstep(0.06, 0.45, m) * 1.6;
    }
    if (id == 3) {                                   // FOLYÉKONY: olvadó tér, olajfolt-színek
        vec2 w = u;
        w += 0.010 * vec2(sin(w.y * 23.0 + t * 1.3 + sin(w.x * 9.0 + t)), cos(w.x * 19.0 - t * 1.1 + sin(w.y * 7.0)));
        w += 0.006 * vec2(sin(w.y * 61.0 - t * 2.0), sin(w.x * 53.0 + t * 1.7));
        vec3 c = SRC(w);
        float l = luma(c);
        vec3 slick = rainbow(l * 1.7 + t * 0.06 + w.x * 0.6);
        return mix(c, slick * (0.35 + l * 0.9), 0.5);
    }
    if (id == 4) {                                   // KALEIDOSZKÓP
        vec2 p = u - 0.5;
        float r = length(p), a = atan(p.y, p.x) + t * 0.12;
        float seg = TAU / 6.0;
        a = mod(a, seg); a = abs(a - seg * 0.5);
        vec2 q = 0.5 + vec2(cos(a), sin(a)) * r * (1.0 + 0.04 * sin(t * 0.8 + r * 12.0));
        vec3 c = SRC(q);
        float l = luma(c);
        return vec3(l) + (c - vec3(l)) * 1.5 + rainbow(r * 2.0 - t * 0.1) * 0.12;
    }
    if (id == 5) {                                   // HOLO: holografikus irizálás
        float m, a; vec3 g = sobel(u, m, a);
        vec3 c = SRC(u);
        float l = luma(c);
        vec3 film = rainbow(l * 2.4 + dot(normalize(vec3(-g.xy * 3.0, 1.0)), vec3(0.4, 0.5, 0.75)) * 1.6 + t * 0.05);
        return c * 0.55 + film * (0.25 + l * 0.65);
    }
    if (id == 6) {                                   // SZOLARIZÁCIÓ
        vec3 c = SRC(u);
        vec3 s = 1.0 - abs(c * 2.0 - 1.0);
        float l = luma(c);
        return mix(s, s * rainbow(l * 1.3 - t * 0.04) * 1.6, 0.6);
    }
    if (id == 7) {                                   // FRAKTÁLBŐR: pszichedelikus kontúrsávok
        vec3 c = SRC(u);
        float l = luma(c) + 0.03 * sin(u.x * 40.0 + t) * sin(u.y * 37.0 - t);
        float bands = l * 9.0 + t * 0.35;
        float seam = smoothstep(0.0, 0.12, abs(fract(bands) - 0.5) * 2.0);
        vec3 col = rainbow(floor(bands) * 0.13 + t * 0.03);
        return mix(c * 0.3, col, 0.8) * mix(0.25, 1.0, seam);
    }
    if (id == 8) {                                   // KROMASZELLEM
        vec2 dir = vec2(cos(t * 0.6), sin(t * 0.6)) * (8.0 + 5.0 * sin(t * 1.3));
        vec3 c;
        c.r = SRC(u + dir * uPx).r;
        c.g = SRC(u).g;
        c.b = SRC(u - dir * uPx).b;
        vec3 echo = SRC(u + vec2(0.0, uPx.y * 26.0 * sin(t)));
        c = max(c, echo * vec3(0.5, 0.2, 0.9) * 0.8);
        float l = luma(c);
        c = vec3(l) + (c - vec3(l)) * 1.7;
        return c * (0.92 + 0.08 * sin(u.y / uPx.y * 1.2));
    }
    // 9: NEGATÍV UNIVERZUM
    vec3 c = SRC(u);
    vec3 h = rgb2hsv(c);
    h.x = fract(h.x + 0.5 + 0.05 * sin(t * 0.4));
    h.y = clamp(h.y * 1.5 + 0.15, 0.0, 1.0);
    h.z = pow(1.0 - h.z * 0.92, 1.3);
    return hsv2rgb(h);
}

vec3 grade(vec2 u){
    if (uTrip >= 0) return clamp(tripLook(u, uTrip), 0.0, 1.0);
    return normalLook(u);
}
"""

    // ---------------------------------------------------------------- normál előnézet + videó
    val FS_PREVIEW = HEAD_OES + COMMON + FILTERS + """
in vec2 vUv;
out vec4 o;
uniform vec2 uCover;      // a téglalap → kép kivágás („cover”)
uniform vec4 uRect;       // képpontban: x, y, w, h (a kerekítéshez)
uniform float uRadius;
uniform sampler2D uSnap;  // kimerevített kép lencseváltáskor
uniform float uFreeze;    // 0..1
uniform float uSnapZoom;
void main(){
    vec2 u = 0.5 + (vUv - 0.5) * uCover;
    vec3 c = grade(u);
    if (uFreeze > 0.0) {
        vec2 su = 0.5 + (vUv - 0.5) / uSnapZoom;
        vec3 s = texture(uSnap, su).rgb;
        c = mix(c, s, uFreeze);
    }
    // lekerekített sarkok, élsimítással
    vec2 p = vUv * uRect.zw;
    vec2 q = abs(p - uRect.zw * 0.5) - (uRect.zw * 0.5 - uRadius);
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uRadius;
    float a = clamp(0.5 - d, 0.0, 1.0);
    o = vec4(c * a, a);
}"""

    /** Kép kicsinyítése (QR-olvasóhoz, kimerevítéshez) – szűrő nélkül, opcionális elmosással. */
    val FS_COPY = HEAD_OES + """
in vec2 vUv;
out vec4 o;
uniform vec2 uCover;
uniform float uBlur;
void main(){
    vec2 u = 0.5 + (vUv - 0.5) * uCover;
    vec3 c = SRC(u);
    if (uBlur > 0.0) {
        vec2 d = vec2(uBlur);
        c = (c * 2.0 + SRC(u + d) + SRC(u - d) + SRC(u + vec2(d.x, -d.y)) + SRC(u + vec2(-d.x, d.y))) / 6.0;
    }
    o = vec4(c, 1.0);
}"""

    /** Kész fotó feldolgozása a GPU-n (2D textúra). */
    val FS_STILL = HEAD_2D + COMMON + FILTERS + """
in vec2 vUv;
out vec4 o;
void main(){ o = vec4(grade(vUv), 1.0); }"""

    // ---------------------------------------------------------------- TRIP: fraktál-univerzum
    const val SCENES = """
uniform float uHue;        // paletta-forgatás (exponáláskor rúg egyet)
// zöldmentes szivárvány: cián → kék → ibolya → magenta → piros → narancs → sárga, és vissza
vec3 pal(float x){
    float t = abs(fract(x + uHue) * 2.0 - 1.0);
    float h = mix(0.49, 1.14, t);
    float v = 0.82 + 0.18 * sin(x * 9.0);
    return hsv2rgb(vec3(fract(h), 0.92, v));
}

vec3 sceneSpiral(vec2 p, float t){                 // Mandelbrot „csikóhal-völgy”, lassan lélegző zoom
    float z = exp(-4.3 - 1.7 * (0.5 - 0.5 * cos(t * 0.045)));
    vec2 c = vec2(-0.7436439, 0.1318259) + rot(t * 0.025) * p * z * 0.35;
    vec2 w = vec2(0.0); float n = 0.0; float trap = 1e9;
    for (int i = 0; i < 300; i++) {
        w = vec2(w.x * w.x - w.y * w.y, 2.0 * w.x * w.y) + c;
        float m = dot(w, w);
        trap = min(trap, abs(w.x + 0.1) * 0.7 + abs(w.y) * 0.3);
        if (m > 256.0) break;
        n += 1.0;
    }
    if (n > 299.0) return vec3(0.03, 0.01, 0.07) + pal(trap * 0.6 + t * 0.02) * 0.18;
    float sn = n - log2(log2(dot(w, w))) + 4.0;
    vec3 col = pal(sn * 0.045 + t * 0.018);
    col *= 0.45 + 0.55 * smoothstep(0.0, 1.0, sin(sn * 0.35) * 0.5 + 0.5);
    col += pal(trap * 1.5 + 0.3) * exp(-trap * 6.0) * 0.6;
    return col;
}

vec3 sceneJulia(vec2 p, float t){                  // csavarodó Julia (romanesco/göndör spirálok)
    vec2 c = 0.7885 * vec2(cos(t * 0.06 + 2.2), sin(t * 0.06 + 2.2));
    vec2 w = rot(t * 0.03) * p * 0.62;
    float n = 0.0; float trap = 1e9; float trap2 = 1e9;
    for (int i = 0; i < 110; i++) {
        w = vec2(w.x * w.x - w.y * w.y, 2.0 * w.x * w.y) + c;
        float m = dot(w, w);
        trap = min(trap, m); trap2 = min(trap2, abs(w.y));
        if (m > 64.0) break;
        n += 1.0;
    }
    float sn = n - log2(log2(max(dot(w, w), 1.0001)));
    vec3 col = pal(sqrt(trap) * 1.4 + sn * 0.06 + t * 0.015);
    col = mix(col, pal(trap2 * 3.0 + 0.5), exp(-trap2 * 12.0) * 0.75);
    col *= 0.35 + 0.65 * smoothstep(1.0, 14.0, sn);
    return col;
}

vec3 sceneMelt(vec2 p, float t){                   // olvadó, csíkos pszichedelikus Julia
    vec2 c = vec2(-0.8 + 0.03 * sin(t * 0.09), 0.156 + 0.03 * cos(t * 0.07));
    vec2 w = rot(-t * 0.02) * p * 0.6;
    float n = 0.0;
    for (int i = 0; i < 90; i++) {
        w = vec2(w.x * w.x - w.y * w.y, 2.0 * w.x * w.y) + c;
        if (dot(w, w) > 64.0) break;
        n += 1.0;
    }
    float sn = n - log2(log2(max(dot(w, w), 1.0001)));
    float b = fract(sn * 0.32 - t * 0.2);
    vec3 col = pal(sn * 0.085 - t * 0.05);
    col *= smoothstep(0.0, 0.08, b) * (0.6 + 0.4 * b);
    if (n > 89.0) col = pal(t * 0.03 + length(w) * 0.2) * 0.15;
    return col;
}

vec3 sceneKali(vec2 p, float t){                   // tollas, kaleidoszkópos Kali-fraktál
    vec2 z = rot(t * 0.02) * p * 1.6;
    float a = atan(z.y, z.x); float r = length(z);
    a = abs(mod(a + t * 0.04, TAU / 6.0) - TAU / 12.0);
    z = vec2(cos(a), sin(a)) * r;
    vec2 k = vec2(0.62 + 0.06 * sin(t * 0.07), 0.55 + 0.05 * cos(t * 0.05));
    float acc = 0.0; float mn = 1e9;
    for (int i = 0; i < 16; i++) {
        z = abs(z) / dot(z, z) - k;
        float d = length(z);
        acc += exp(-d * 3.0);
        mn = min(mn, d);
    }
    vec3 col = pal(acc * 0.09 + mn * 0.6 + t * 0.02);
    return col * (0.3 + 0.7 * smoothstep(0.0, 4.0, acc)) + pal(mn + 0.5) * exp(-mn * 8.0) * 0.8;
}

vec3 sceneAura(vec2 p, float t){                   // lágy, áramló szivárvány-köd
    vec2 q = p;
    q += 0.4 * vec2(vnoise(p * 1.3 + t * 0.07), vnoise(p * 1.3 - t * 0.06 + 7.0));
    q += 0.25 * vec2(sin(q.y * 2.3 + t * 0.21), cos(q.x * 2.1 - t * 0.18));
    float h = atan(q.y, q.x) / TAU + length(q) * 0.35 + t * 0.02;
    vec3 col = pal(h);
    float f = vnoise(q * 3.0 + t * 0.1);
    return col * (0.55 + 0.45 * f);
}


// ---- Űrhajó / Katedrális: végtelen Menger-szivacs folyosó, amiben előre repülsz (raymarching)
float sdBox3(vec3 p, vec3 b){ vec3 q = abs(p) - b; return length(max(q, 0.0)) + min(max(q.x, max(q.y, q.z)), 0.0); }
float mapHall(vec3 p, out float trap){
    p = mod(p + 1.0, 2.0) - 1.0;
    float d = sdBox3(p, vec3(1.0));
    float s = 1.0; trap = 1e9;
    for (int m = 0; m < 4; m++) {
        vec3 a = mod(p * s, 2.0) - 1.0;
        s *= 3.0;
        vec3 r = abs(1.0 - 3.0 * abs(a));
        float da = max(r.x, r.y), db = max(r.y, r.z), dc = max(r.z, r.x);
        d = max(d, (min(da, min(db, dc)) - 1.0) / s);
        trap = min(trap, dot(r, r));
    }
    return d;
}
vec3 sceneHall(vec2 p, float t, float hueOff, float speed, float roll){
    vec3 dir = normalize(vec3(p * 0.85, 1.0));
    dir.xy = rot(t * roll) * dir.xy;
    dir.xz = rot(0.18 * sin(t * 0.07)) * dir.xz;
    dir.yz = rot(0.12 * sin(t * 0.05 + 1.0)) * dir.yz;
    vec3 ro = vec3(0.08 * sin(t * 0.11), 0.06 * cos(t * 0.09), t * speed);
    float tt = 0.0, trap = 0.0; int i;
    vec3 glow = vec3(0.0);
    for (i = 0; i < 64; i++) {
        vec3 q = ro + dir * tt;
        float d = mapHall(q, trap);
        float g = 0.004 / (0.004 + d * d * 60.0);
        glow += pal(trap * 0.12 + tt * 0.08 + hueOff + t * 0.02) * g * 0.06 * exp(-tt * 0.18);
        if (d < 0.0015 * tt || tt > 14.0) break;
        tt += d * 0.92;
    }
    vec3 c = pal(trap * 0.15 + tt * 0.07 + hueOff + t * 0.02);
    float ao = 1.0 - float(i) / 64.0;
    float fog = exp(-tt * 0.16);
    vec3 col = c * ao * ao * fog * 1.1 + vec3(0.35, 0.06, 0.45) * (1.0 - fog) * 0.6 + glow;
    return 1.0 - exp(-col * 1.6);
}

// ---- Csillagköd: térfogati Kali-fraktál, amin keresztül repülsz
vec3 sceneNebula(vec2 p, float t, float tile, float fk, float con, float hue){
    vec3 dir = normalize(vec3(p * 0.9, 1.0));
    dir.xz = rot(0.35 * sin(t * 0.031)) * dir.xz;
    dir.yz = rot(0.25 * sin(t * 0.023 + 1.3)) * dir.yz;
    dir.xy = rot(t * 0.02) * dir.xy;
    vec3 from = vec3(1.0, 0.5, 0.5) + vec3(0.13, 0.07, 1.0) * t * 0.055;
    float s = 0.1, fade = 1.0;
    vec3 acc = vec3(0.0);
    for (int r = 0; r < 14; r++) {
        vec3 q = from + s * dir * 0.5;
        q = abs(vec3(tile) - mod(q, vec3(tile * 2.0)));
        float pa = 0.0, a = 0.0;
        for (int i = 0; i < 13; i++) {
            q = abs(q) / dot(q, q) - fk;
            float l = length(q);
            a += abs(l - pa);
            pa = l;
        }
        a = min(a * a * a * con, 2.5);
        acc += pal(s * 1.9 + log(1.0 + a) * 0.22 + hue + t * 0.012) * a * fade;
        fade *= 0.8;
        s += 0.1;
    }
    return 1.0 - exp(-acc * 0.6);
}

vec3 scene(int id, vec2 p, float t){
    if (id == 0) return sceneHall(p, t, 0.0, 0.35, 0.05);
    if (id == 1) return sceneHall(p.yx, t * 0.8 + 40.0, 0.45, 0.28, -0.035);
    if (id == 2) return sceneNebula(p, t, 1.0, 0.56, 0.0002, 0.0);
    return sceneNebula(p.yx, t * 1.2 + 25.0, 1.3, 0.62, 0.0002, 0.5);
}
"""

    val FS_TRIP = HEAD_OES + COMMON + FILTERS + SCENES + """
in vec2 vUv;
out vec4 o;
uniform vec2 uRes;               // képernyő px
uniform vec4 uWin;               // előnézet-ablak px: középx, középy, félszél, félmag
uniform vec2 uCover;
uniform int uSceneA, uSceneB;
uniform float uMix;              // jelenet-átúszás
uniform vec4 uShut;              // exponáló: x, y, sugár, lenyomás(0..1)
uniform vec3 uBurst;             // exponálás-hullám: x, y, eltelt idő (s)
uniform sampler2D uProbe;        // exponáló alatti háttérszín (időben simítva)
uniform int uProbeMode;          // 1: csak a mintavételi pontokat számoljuk
uniform float uSceneT;
uniform int uBgPass;             // 1: csak a háttér (fél felbontású FBO-ba)
uniform float uBgScale;
uniform sampler2D uBg;
vec3 bgTex(vec2 px){ return texture(uBg, px / uRes).rgb; }

vec2 toP(vec2 px){ return (px - uRes * 0.5) / min(uRes.x, uRes.y) * 2.0; }

vec3 background(vec2 px){
    vec2 p0 = toP(px);
    // exponálás-örvény (a képernyő koordinátáiban, az exponálóból indul)
    vec2 bo = toP(uBurst.xy);
    float bt = uBurst.z;
    float env = exp(-bt * 1.3) * smoothstep(0.0, 0.06, bt);
    float dist = length(p0 - bo);
    vec2 pw = bo + rot(env * 3.0 * exp(-dist * 0.6)) * (p0 - bo) * (1.0 - 0.12 * env);
    // lassú forgás + „lélegzés”
    vec2 p = rot(uSceneT * 0.015) * pw * (1.0 + 0.05 * sin(uSceneT * 0.13));
    vec3 c = scene(uSceneA, p, uSceneT);
    if (uMix > 0.001) c = mix(c, scene(uSceneB, p, uSceneT), uMix);
    // szivárványhullám: több, egymást követő gyűrű, forgó színekkel
    float ang = atan(p0.y - bo.y, p0.x - bo.x);
    float ring = 0.0;
    for (int k = 0; k < 3; k++) {
        float front = (bt - float(k) * 0.16) * 3.2;
        ring += exp(-pow((dist - front) * 2.6, 2.0)) * step(0.0, front) * (1.0 - float(k) * 0.25);
    }
    ring *= env;
    vec3 rb = hsv2rgb(vec3(fract(ang / TAU * 2.0 + dist * 1.2 - bt * 2.5), 1.0, 1.0));
    c = mix(c, rb, clamp(ring * 1.3, 0.0, 0.92));
    c += rb * env * 0.18;
    return c;
}

void main(){
    vec2 px = gl_FragCoord.xy;
    if (uBgPass == 1) { o = vec4(background(gl_FragCoord.xy / uBgScale), 1.0); return; }
    if (uProbeMode == 1) {
        // 4 mintavételi pont az exponáló körül → a főmenet átlagolja
        float i = floor(px.x);
        vec2 off = vec2(cos(i * 1.5708), sin(i * 1.5708)) * uShut.z * 1.35;
        o = vec4(background(uShut.xy + off), 0.12);
        return;
    }
    vec2 rel = px - uWin.xy;
    float ang = atan(rel.y, rel.x);
    float r0 = min(uWin.z, uWin.w) * 0.16;
    // élő, alakváltó ablakkeret
    float morph = (sin(ang * 5.0 + uSceneT * 0.9) * 0.5 + sin(ang * 9.0 - uSceneT * 1.3) * 0.3 + vnoise(vec2(ang * 3.0, uSceneT * 0.4)) * 0.6) * min(uWin.z, uWin.w) * 0.035;
    vec2 q = abs(rel) - (uWin.zw - r0);
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r0 + morph;

    vec3 col;
    float band = min(uWin.z, uWin.w) * 0.12;
    if (d < 0.0) {
        // ablak: a kamera a trip-filterrel, a szélén fénytöréssel
        vec2 wuv = (rel / uWin.zw) * 0.5 + 0.5;
        float edge = clamp(1.0 + d / band, 0.0, 1.0);
        vec2 nrm = normalize(rel + 1e-4);
        vec2 refr = -nrm * edge * edge * 0.035;
        vec2 u = 0.5 + (wuv - 0.5) * uCover;
        vec3 cam;
        if (edge > 0.01) {
            cam.r = grade(u + refr * 1.25).r;
            cam.g = grade(u + refr).g;
            cam.b = grade(u + refr * 0.75).b;
        } else cam = grade(u);
        // a fraktál „átüt” a képen: halvány színfátyol, a szélen a valódi fraktál
        vec3 veil = pal(dot(px / uRes, vec2(0.7, 0.45)) + uSceneT * 0.03);
        col = cam + veil * 0.07;
        if (edge > 0.02) col += bgTex(px) * 0.5 * edge * edge * edge;
        col += hsv2rgb(vec3(fract(ang / TAU + uSceneT * 0.05), 0.85, 1.0)) * exp(d / 3.0) * 0.9;
    } else {
        col = bgTex(px);
        // fényudvar az ablak körül
        col += hsv2rgb(vec3(fract(ang / TAU + uSceneT * 0.05), 0.8, 1.0)) * exp(-d / 10.0) * 0.55;
        col *= 0.75 + 0.25 * smoothstep(0.0, band * 2.0, d);
    }

    // exponáló gomb: mindig az alatta lévő háttér ellentétes színe
    vec2 sr = px - uShut.xy;
    float sd = length(sr);
    float R = uShut.z * (1.0 - 0.1 * uShut.w);
    if (sd < R * 1.6) {
        vec3 under = (texelFetch(uProbe, ivec2(0, 0), 0).rgb + texelFetch(uProbe, ivec2(1, 0), 0).rgb +
                      texelFetch(uProbe, ivec2(2, 0), 0).rgb + texelFetch(uProbe, ivec2(3, 0), 0).rgb) * 0.25;
        vec3 hv = rgb2hsv(under);
        float ch = fract(hv.x + 0.5);
        // a zöld tartományt kihagyjuk: cián vagy sárga felé toljuk, amelyik messzebb van a háttértől
        if (ch > 0.19 && ch < 0.46) ch = (abs(hv.x - 0.5) > abs(hv.x - 0.14)) ? 0.5 : 0.14;
        vec3 comp = hsv2rgb(vec3(ch, 1.0, 1.0));
        // ha a háttér nagyon fakó/szürke, akkor is legyen élénk és ütős: forgó színt kap
        if (hv.y < 0.25) comp = hsv2rgb(vec3(fract(uSceneT * 0.1), 1.0, 1.0));
        float lu = luma(under);
        float ringW = R * 0.11;
        float fill = clamp(R * 0.78 - sd, 0.0, 1.0);
        float ring = clamp(ringW - abs(sd - R * 0.92), 0.0, 1.0);
        float halo = exp(-max(sd - R, 0.0) / (R * 0.18)) * step(R * 0.92, sd);
        vec3 ringCol = lu > 0.5 ? vec3(0.02) : vec3(1.0);
        float sw = 0.5 + 0.5 * sin(atan(sr.y, sr.x) * 3.0 - uSceneT * 2.0 + sd / R * 4.0);
        vec3 fillCol = comp * (0.88 + 0.12 * sw);
        col = mix(col, comp, halo * 0.55);
        col = mix(col, ringCol, ring);
        col = mix(col, fillCol, fill);
    }
    o = vec4(col, 1.0);
}"""

    // ---------------------------------------------------------------- LÁMPA (fehér + RGB-folyam)
    val FS_LIGHT = "#version 300 es\nprecision highp float;\n" + COMMON + """
in vec2 vUv;
out vec4 o;
uniform vec2 uRes;
uniform float uWhite;        // fehér szint (fényerő-tárcsa)
uniform int uModeA;          // jelenlegi mód: 0 fehér, 1 RGB
uniform float uP;            // átmenet 0..1 (rugó)
uniform vec3 uHole;          // a „lyuk”-gomb: x, y, sugár (px)
uniform float uHoleZoom;     // a lyukon át kisebb léptékben látszik a másik oldal

vec3 rgbFlow(vec2 px){
    vec2 p = (px - uRes * 0.5) / min(uRes.x, uRes.y) * 1.6;
    float t = uTime;
    vec2 q = p;
    q += 0.55 * vec2(sin(q.y * 1.1 + t * 0.31), cos(q.x * 0.9 - t * 0.27));
    q += 0.30 * vec2(sin(q.y * 1.9 - t * 0.43 + q.x), sin(q.x * 1.7 + t * 0.37));
    float f = sin(q.x * 1.3 + t * 0.21) + sin(q.y * 1.05 - t * 0.17 + q.x * 0.4) + 0.7 * sin(length(q) * 1.6 - t * 0.25);
    float h = f * 0.3 + t * 0.03;   // atan nélkül: lágy, áramló foltok, nincs „örvényközép”
    return hsv2rgb(vec3(fract(h), 1.0, 1.0));
}

vec3 modeCol(int m, vec2 px){ return m == 0 ? vec3(uWhite) : rgbFlow(px) * mix(0.55, 1.0, uWhite); }

void main(){
    vec2 px = gl_FragCoord.xy;
    int mA = uModeA; int mB = 1 - uModeA;
    vec2 hc = uHole.xy; float hr = uHole.z;
    float e = uP * uP * (3.0 - 2.0 * uP);
    float maxR = length(uRes) + hr;
    float R = mix(hr, maxR, e);
    float zB = mix(uHoleZoom, 1.0, e);
    vec2 pB = hc + (px - hc) * zB;           // a másik világ: kifelé „rázoomolunk”
    float dh = length(px - hc);
    vec3 col = dh < R ? modeCol(mB, pB) : modeCol(mA, px);
    // a reveal-perem lágy, fényes
    col += vec3(1.0) * exp(-abs(dh - R) / 6.0) * 0.25 * (1.0 - e) * step(0.001, uP);
    // a gomb maga: mindig a „túloldal”; átmenet közben átfordul
    if (dh < hr) {
        vec2 ph = hc + (px - hc) * uHoleZoom;
        vec3 inB = modeCol(mB, ph), inA = modeCol(mA, ph);
        vec3 hole = mix(inB, inA, e);
        float aa = clamp(hr - dh, 0.0, 1.0);
        col = mix(col, hole, aa);
    }
    float ring = clamp(2.5 - abs(dh - hr), 0.0, 1.0);
    float lum = dh < R ? (mB == 0 ? 1.0 : 0.4) : (mA == 0 ? 1.0 : 0.4);
    col = mix(col, lum > 0.7 ? vec3(0.12, 0.1, 0.16) : vec3(1.0), ring * 0.85);
    o = vec4(col, 1.0);
}"""

    // ---------------------------------------------------------------- normál mód háttér
    val FS_BG = "#version 300 es\nprecision mediump float;\nin vec2 vUv;\nout vec4 o;\nuniform vec2 uRes;\n" + """
void main(){
    vec2 p = vUv;
    vec3 c = vec3(0.027, 0.024, 0.043);
    c += vec3(0.10, 0.03, 0.16) * smoothstep(0.9, 0.0, distance(p, vec2(0.15, 1.05))) * 0.6;
    c += vec3(0.02, 0.07, 0.12) * smoothstep(0.9, 0.0, distance(p, vec2(0.95, -0.05))) * 0.6;
    o = vec4(c, 1.0);
}"""
}
