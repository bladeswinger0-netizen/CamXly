// Multi-frame RAW engine: sharpness gate, pyramid tile alignment with sub-pixel
// refinement, ghost-rejecting merge (optionally onto a 2x grid), edge-directed
// demosaic, colour matrix, guided-filter local tone mapping and sharpening.
// Self-contained C++17, no external libraries.
#include "e70_core.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <functional>
#include <thread>
#include <vector>

namespace e70 {
namespace {

// Colour at position (y&1)*2 + (x&1): 0=R 1=G 2=B
const int CFA_COLOR[4][4] = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};

void parallel_for(int n, const std::function<void(int, int)>& fn) {
    unsigned hw = std::thread::hardware_concurrency();
    int nt = (int)std::max(1u, std::min(8u, hw));
    if (n < 8) nt = 1;
    int chunk = (n + nt - 1) / nt;
    std::vector<std::thread> th;
    for (int t = 1; t < nt; t++) {
        int a = t * chunk, b = std::min(n, a + chunk);
        if (a < b) th.emplace_back(fn, a, b);
    }
    fn(0, std::min(n, chunk));
    for (auto& t : th) t.join();
}

inline int refl(int i, int n) {
    if (i < 0) i = -i;
    if (i >= n) i = 2 * n - 2 - i;
    return i < 0 ? 0 : (i >= n ? n - 1 : i);
}
inline int clampi(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }
inline float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

struct Img {
    int w = 0, h = 0;
    std::vector<float> d;  // planar R,G,B
    void alloc(int ww, int hh) { w = ww; h = hh; d.assign((size_t)ww * hh * 3, 0.f); }
    float* c(int k) { return d.data() + (size_t)k * w * h; }
    const float* c(int k) const { return d.data() + (size_t)k * w * h; }
};

// ---------------------------------------------------------------- load
void loadMosaic(const uint16_t* fr, const Params& p, const float wb[3], std::vector<float>& m, float gain = 1.f) {
    m.assign((size_t)p.cw * p.ch, 0.f);
    float inv[4];
    for (int i = 0; i < 4; i++) inv[i] = 1.f / std::max(1, p.white - p.black[i]);
    const int* cc = CFA_COLOR[p.cfa];
    parallel_for(p.ch, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            int sy = p.y0 + y;
            for (int x = 0; x < p.cw; x++) {
                int sx = p.x0 + x;
                int pos = ((sy & 1) << 1) | (sx & 1);
                float v = ((float)fr[(size_t)sy * p.rowStride + sx] - p.black[pos]) * inv[pos];
                if (p.shade) {
                    float fx = (p.w > 1 ? (float)sx / (p.w - 1) : 0.f) * (p.sgw - 1);
                    float fy = (p.h > 1 ? (float)sy / (p.h - 1) : 0.f) * (p.sgh - 1);
                    int ix = clampi((int)fx, 0, std::max(0, p.sgw - 2));
                    int iy = clampi((int)fy, 0, std::max(0, p.sgh - 2));
                    int ix1 = std::min(ix + 1, p.sgw - 1), iy1 = std::min(iy + 1, p.sgh - 1);
                    float tx = fx - ix, ty = fy - iy;
                    auto G = [&](int gx, int gy) { return p.shade[((size_t)gy * p.sgw + gx) * 4 + pos]; };
                    float g = (G(ix, iy) * (1 - tx) + G(ix1, iy) * tx) * (1 - ty) +
                              (G(ix, iy1) * (1 - tx) + G(ix1, iy1) * tx) * ty;
                    v *= g;
                }
                v *= wb[cc[pos]] * gain;
                m[(size_t)y * p.cw + x] = clampf(v, 0.f, 8.f);
            }
        }
    });
}

// ---------------------------------------------------------------- demosaic
void demosaic(const std::vector<float>& m, int w, int h, int cfa, Img& out) {
    out.alloc(w, h);
    const int* cc = CFA_COLOR[cfa];
    float* G = out.c(1);
    auto M = [&](int x, int y) { return m[(size_t)refl(y, h) * w + refl(x, w)]; };
    auto col = [&](int x, int y) { return cc[((y & 1) << 1) | (x & 1)]; };
    // Pass 1: green, Hamilton-Adams edge directed
    parallel_for(h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                float c = M(x, y);
                float g;
                if (col(x, y) == 1) g = c;
                else {
                    float gl = M(x - 1, y), gr = M(x + 1, y), gu = M(x, y - 1), gd = M(x, y + 1);
                    float hh = 2 * c - M(x - 2, y) - M(x + 2, y);
                    float vv = 2 * c - M(x, y - 2) - M(x, y + 2);
                    float dh = std::fabs(gl - gr) + std::fabs(hh);
                    float dv = std::fabs(gu - gd) + std::fabs(vv);
                    float ghv = (gl + gr) * 0.5f + hh * 0.25f;
                    float gvv = (gu + gd) * 0.5f + vv * 0.25f;
                    g = dh < dv ? ghv : (dv < dh ? gvv : (ghv + gvv) * 0.5f);
                }
                G[(size_t)y * w + x] = clampf(g, 0.f, 8.f);
            }
    });
    // Pass 2: red and blue by interpolating colour differences
    auto Gd = [&](int x, int y) { return G[(size_t)refl(y, h) * w + refl(x, w)]; };
    parallel_for(h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                int k = col(x, y);
                float g = G[(size_t)y * w + x];
                for (int ch = 0; ch < 3; ch += 2) {
                    float v;
                    if (k == ch) v = M(x, y);
                    else if (k == 1) {
                        float diff;
                        if (col(x + 1, y) == ch)
                            diff = ((M(x - 1, y) - Gd(x - 1, y)) + (M(x + 1, y) - Gd(x + 1, y))) * 0.5f;
                        else
                            diff = ((M(x, y - 1) - Gd(x, y - 1)) + (M(x, y + 1) - Gd(x, y + 1))) * 0.5f;
                        v = g + diff;
                    } else {
                        float diff = ((M(x - 1, y - 1) - Gd(x - 1, y - 1)) + (M(x + 1, y - 1) - Gd(x + 1, y - 1)) +
                                      (M(x - 1, y + 1) - Gd(x - 1, y + 1)) + (M(x + 1, y + 1) - Gd(x + 1, y + 1))) * 0.25f;
                        v = g + diff;
                    }
                    out.c(ch)[(size_t)y * w + x] = clampf(v, 0.f, 8.f);
                }
                out.c(1)[(size_t)y * w + x] = g;
            }
    });
}

// ---------------------------------------------------------------- alignment
struct Plane {
    int w = 0, h = 0;
    std::vector<float> d;
};

Plane binLuma(const std::vector<float>& m, int cw, int ch) {
    Plane p;
    p.w = cw / 2; p.h = ch / 2;
    p.d.resize((size_t)p.w * p.h);
    parallel_for(p.h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < p.w; x++) {
                size_t i = (size_t)(2 * y) * cw + 2 * x;
                p.d[(size_t)y * p.w + x] = (m[i] + m[i + 1] + m[i + cw] + m[i + cw + 1]) * 0.25f;
            }
    });
    return p;
}

Plane halve(const Plane& s) {
    Plane p;
    p.w = std::max(1, s.w / 2); p.h = std::max(1, s.h / 2);
    p.d.resize((size_t)p.w * p.h);
    for (int y = 0; y < p.h; y++)
        for (int x = 0; x < p.w; x++) {
            int x0 = std::min(2 * x, s.w - 1), x1 = std::min(2 * x + 1, s.w - 1);
            int y0 = std::min(2 * y, s.h - 1), y1 = std::min(2 * y + 1, s.h - 1);
            p.d[(size_t)y * p.w + x] = (s.d[(size_t)y0 * s.w + x0] + s.d[(size_t)y0 * s.w + x1] +
                                        s.d[(size_t)y1 * s.w + x0] + s.d[(size_t)y1 * s.w + x1]) * 0.25f;
        }
    return p;
}

constexpr int TILE = 16;
constexpr int LEVELS = 3;

struct Flow {
    int tx = 0, ty = 0;
    std::vector<float> dx, dy;  // binned-pixel units at level 0
};

struct Pyr {
    Plane l[LEVELS];
};

Pyr buildPyr(const std::vector<float>& mosaic, int cw, int ch) {
    Pyr p;
    p.l[0] = binLuma(mosaic, cw, ch);
    for (int i = 1; i < LEVELS; i++) p.l[i] = halve(p.l[i - 1]);
    return p;
}

float sad(const Plane& r, const Plane& f, int x0, int y0, int ox, int oy, float bail) {
    float s = 0.f;
    int ye = std::min(y0 + TILE, r.h), xe = std::min(x0 + TILE, r.w);
    for (int y = y0; y < ye; y++) {
        const float* rr = &r.d[(size_t)y * r.w];
        int fy = clampi(y + oy, 0, f.h - 1);
        const float* ff = &f.d[(size_t)fy * f.w];
        for (int x = x0; x < xe; x++) {
            int fx = clampi(x + ox, 0, f.w - 1);
            s += std::fabs(rr[x] - ff[fx]);
        }
        if (s > bail) return s;
    }
    return s;
}

Flow alignFrame(const Pyr& ref, const Pyr& frm) {
    Flow up;  // flow of the coarser level, in that level's pixels
    for (int lv = LEVELS - 1; lv >= 0; lv--) {
        const Plane& R = ref.l[lv];
        const Plane& F = frm.l[lv];
        Flow cur;
        cur.tx = (R.w + TILE - 1) / TILE;
        cur.ty = (R.h + TILE - 1) / TILE;
        cur.dx.assign((size_t)cur.tx * cur.ty, 0.f);
        cur.dy.assign((size_t)cur.tx * cur.ty, 0.f);
        int radius = lv == LEVELS - 1 ? 4 : 2;
        parallel_for(cur.ty, [&](int a, int b) {
            for (int j = a; j < b; j++)
                for (int i = 0; i < cur.tx; i++) {
                    float ix = 0.f, iy = 0.f;
                    if (up.tx > 0) {
                        // centre of this tile in the coarser level's tile coordinates
                        float fx = ((i * TILE + TILE * 0.5f) * 0.5f) / TILE - 0.5f;
                        float fy = ((j * TILE + TILE * 0.5f) * 0.5f) / TILE - 0.5f;
                        int x0 = clampi((int)std::floor(fx), 0, up.tx - 1), x1 = std::min(x0 + 1, up.tx - 1);
                        int y0 = clampi((int)std::floor(fy), 0, up.ty - 1), y1 = std::min(y0 + 1, up.ty - 1);
                        float tx = clampf(fx - x0, 0.f, 1.f), ty = clampf(fy - y0, 0.f, 1.f);
                        auto S = [&](const std::vector<float>& v, int xx, int yy) { return v[(size_t)yy * up.tx + xx]; };
                        ix = 2.f * ((S(up.dx, x0, y0) * (1 - tx) + S(up.dx, x1, y0) * tx) * (1 - ty) +
                                    (S(up.dx, x0, y1) * (1 - tx) + S(up.dx, x1, y1) * tx) * ty);
                        iy = 2.f * ((S(up.dy, x0, y0) * (1 - tx) + S(up.dy, x1, y0) * tx) * (1 - ty) +
                                    (S(up.dy, x0, y1) * (1 - tx) + S(up.dy, x1, y1) * tx) * ty);
                    }
                    int cx = (int)std::lround(ix), cy = (int)std::lround(iy);
                    int px = i * TILE, py = j * TILE;
                    float best = 1e30f;
                    int bx = cx, by = cy;
                    for (int dy = -radius; dy <= radius; dy++)
                        for (int dx = -radius; dx <= radius; dx++) {
                            float s = sad(R, F, px, py, cx + dx, cy + dy, best);
                            // tiny bias toward the predicted vector keeps flat areas stable
                            s += 0.0005f * (std::abs(dx) + std::abs(dy));
                            if (s < best) { best = s; bx = cx + dx; by = cy + dy; }
                        }
                    float fx = (float)bx, fy = (float)by;
                    if (lv == 0) {  // parabolic sub-pixel refinement
                        float c0 = sad(R, F, px, py, bx, by, 1e30f);
                        float xm = sad(R, F, px, py, bx - 1, by, 1e30f), xp = sad(R, F, px, py, bx + 1, by, 1e30f);
                        float ym = sad(R, F, px, py, bx, by - 1, 1e30f), yp = sad(R, F, px, py, bx, by + 1, 1e30f);
                        float dxn = xm - 2 * c0 + xp, dyn = ym - 2 * c0 + yp;
                        if (dxn > 1e-9f) fx += clampf((xm - xp) / (2 * dxn), -0.5f, 0.5f);
                        if (dyn > 1e-9f) fy += clampf((ym - yp) / (2 * dyn), -0.5f, 0.5f);
                    }
                    cur.dx[(size_t)j * cur.tx + i] = fx;
                    cur.dy[(size_t)j * cur.tx + i] = fy;
                }
        });
        up = std::move(cur);
    }
    return up;
}

// ---------------------------------------------------------------- sampling
inline void bilin(const Img& im, float x, float y, float* o) {
    x = clampf(x, 0.f, (float)(im.w - 1));
    y = clampf(y, 0.f, (float)(im.h - 1));
    int x0 = (int)x, y0 = (int)y;
    int x1 = std::min(x0 + 1, im.w - 1), y1 = std::min(y0 + 1, im.h - 1);
    float tx = x - x0, ty = y - y0;
    size_t N = (size_t)im.w * im.h;
    for (int k = 0; k < 3; k++) {
        const float* c = im.d.data() + k * N;
        o[k] = (c[(size_t)y0 * im.w + x0] * (1 - tx) + c[(size_t)y0 * im.w + x1] * tx) * (1 - ty) +
               (c[(size_t)y1 * im.w + x0] * (1 - tx) + c[(size_t)y1 * im.w + x1] * tx) * ty;
    }
}

inline void cubicW(float t, float* w) {
    // Catmull-Rom
    float t2 = t * t, t3 = t2 * t;
    w[0] = -0.5f * t3 + t2 - 0.5f * t;
    w[1] = 1.5f * t3 - 2.5f * t2 + 1.f;
    w[2] = -1.5f * t3 + 2.f * t2 + 0.5f * t;
    w[3] = 0.5f * t3 - 0.5f * t2;
}

inline void bicubic(const Img& im, float x, float y, float* o) {
    x = clampf(x, 0.f, (float)(im.w - 1));
    y = clampf(y, 0.f, (float)(im.h - 1));
    int x0 = (int)x, y0 = (int)y;
    float wx[4], wy[4];
    cubicW(x - x0, wx);
    cubicW(y - y0, wy);
    size_t N = (size_t)im.w * im.h;
    int xs[4], ys[4];
    for (int i = 0; i < 4; i++) { xs[i] = clampi(x0 - 1 + i, 0, im.w - 1); ys[i] = clampi(y0 - 1 + i, 0, im.h - 1); }
    for (int k = 0; k < 3; k++) {
        const float* c = im.d.data() + k * N;
        float acc = 0.f;
        for (int j = 0; j < 4; j++) {
            float r = 0.f;
            for (int i = 0; i < 4; i++) r += c[(size_t)ys[j] * im.w + xs[i]] * wx[i];
            acc += r * wy[j];
        }
        o[k] = std::max(0.f, acc);
    }
}

// Flow (sensor pixels) at window position (xr, yr)
inline void flowAt(const Flow& f, float xr, float yr, float& dx, float& dy) {
    float bx = (xr + 0.5f) * 0.5f - 0.5f, by = (yr + 0.5f) * 0.5f - 0.5f;  // binned px
    float fx = (bx - (TILE * 0.5f - 0.5f)) / TILE, fy = (by - (TILE * 0.5f - 0.5f)) / TILE;
    int x0 = clampi((int)std::floor(fx), 0, f.tx - 1), x1 = std::min(x0 + 1, f.tx - 1);
    int y0 = clampi((int)std::floor(fy), 0, f.ty - 1), y1 = std::min(y0 + 1, f.ty - 1);
    float tx = clampf(fx - x0, 0.f, 1.f), ty = clampf(fy - y0, 0.f, 1.f);
    auto S = [&](const std::vector<float>& v, int xx, int yy) { return v[(size_t)yy * f.tx + xx]; };
    dx = 2.f * ((S(f.dx, x0, y0) * (1 - tx) + S(f.dx, x1, y0) * tx) * (1 - ty) +
                (S(f.dx, x0, y1) * (1 - tx) + S(f.dx, x1, y1) * tx) * ty);
    dy = 2.f * ((S(f.dy, x0, y0) * (1 - tx) + S(f.dy, x1, y0) * tx) * (1 - ty) +
                (S(f.dy, x0, y1) * (1 - tx) + S(f.dy, x1, y1) * tx) * ty);
}

// ---------------------------------------------------------------- filters
void boxBlur(std::vector<float>& a, int w, int h, int r) {
    if (r <= 0) return;
    std::vector<float> t((size_t)w * h);
    float inv = 1.f / (2 * r + 1);
    for (int y = 0; y < h; y++) {
        const float* s = &a[(size_t)y * w];
        float* d = &t[(size_t)y * w];
        float acc = 0.f;
        for (int i = -r; i <= r; i++) acc += s[refl(i, w)];
        for (int x = 0; x < w; x++) {
            d[x] = acc * inv;
            acc += s[refl(x + r + 1, w)] - s[refl(x - r, w)];
        }
    }
    for (int x = 0; x < w; x++) {
        float acc = 0.f;
        for (int i = -r; i <= r; i++) acc += t[(size_t)refl(i, h) * w + x];
        for (int y = 0; y < h; y++) {
            a[(size_t)y * w + x] = acc * inv;
            acc += t[(size_t)refl(y + r + 1, h) * w + x] - t[(size_t)refl(y - r, h) * w + x];
        }
    }
}

// Self-guided filter (He et al.)
void guidedSelf(std::vector<float>& I, int w, int h, int r, float eps) {
    size_t N = (size_t)w * h;
    std::vector<float> mean(I), sq(N);
    for (size_t i = 0; i < N; i++) sq[i] = I[i] * I[i];
    boxBlur(mean, w, h, r);
    boxBlur(sq, w, h, r);
    std::vector<float> a(N), b(N);
    for (size_t i = 0; i < N; i++) {
        float var = std::max(0.f, sq[i] - mean[i] * mean[i]);
        a[i] = var / (var + eps);
        b[i] = mean[i] * (1.f - a[i]);
    }
    boxBlur(a, w, h, r);
    boxBlur(b, w, h, r);
    for (size_t i = 0; i < N; i++) I[i] = a[i] * I[i] + b[i];
}

inline float srgbEnc(float v) {
    v = clampf(v, 0.f, 1.f);
    return v <= 0.0031308f ? 12.92f * v : 1.055f * std::pow(v, 1.f / 2.4f) - 0.055f;
}

inline float shoulder(float x) {
    const float k = 0.7f, s = 0.42f;
    return x < k ? x : k + s * (1.f - std::exp(-(x - k) / s));
}


// ---------------------------------------------------------------- 3D LUT looks (restrained, optional)
inline float smooth01(float x) { x = clampf(x, 0.f, 1.f); return x * x * (3.f - 2.f * x); }

// Colour look in encoded (gamma) space; Natural never reaches here.
void lookApply(int look, float& r, float& g, float& b) {
    float y = 0.299f * r + 0.587f * g + 0.114f * b;
    auto curve = [&](float x, float amt) { return x + amt * (smooth01(x) - x); };
    if (look == 1) {            // Rich: gentle S-curve and a little more colour
        r = curve(r, 0.18f); g = curve(g, 0.18f); b = curve(b, 0.18f);
        float y2 = 0.299f * r + 0.587f * g + 0.114f * b;
        const float sat = 1.10f;
        r = y2 + (r - y2) * sat; g = y2 + (g - y2) * sat; b = y2 + (b - y2) * sat;
    } else if (look == 2) {     // Film: soft blacks, soft highlights, teal shadows and warm highlights
        r = curve(r, 0.10f); g = curve(g, 0.10f); b = curve(b, 0.10f);
        float sh = 1.f - smooth01(y * 1.8f), hi = smooth01((y - 0.5f) * 2.f);
        r += -0.010f * sh + 0.012f * hi;
        g += 0.002f * sh;
        b += 0.012f * sh - 0.012f * hi;
        const float lo = 0.014f, top = 0.988f;
        r = lo + r * (top - lo); g = lo + g * (top - lo); b = lo + b * (top - lo);
        float y2 = 0.299f * r + 0.587f * g + 0.114f * b;
        const float sat = 0.95f;
        r = y2 + (r - y2) * sat; g = y2 + (g - y2) * sat; b = y2 + (b - y2) * sat;
    }
    r = clampf(r, 0.f, 1.f); g = clampf(g, 0.f, 1.f); b = clampf(b, 0.f, 1.f);
}

constexpr int LUTN = 17;
struct Lut {
    std::vector<float> d;  // [b][g][r][3]
    void build(int look) {
        d.resize((size_t)LUTN * LUTN * LUTN * 3);
        for (int bi = 0; bi < LUTN; bi++)
            for (int gi = 0; gi < LUTN; gi++)
                for (int ri = 0; ri < LUTN; ri++) {
                    float r = ri / (float)(LUTN - 1), g = gi / (float)(LUTN - 1), b = bi / (float)(LUTN - 1);
                    lookApply(look, r, g, b);
                    size_t k = (((size_t)bi * LUTN + gi) * LUTN + ri) * 3;
                    d[k] = r; d[k + 1] = g; d[k + 2] = b;
                }
    }
    void apply(float& r, float& g, float& b) const {   // trilinear interpolation
        float fr = clampf(r, 0.f, 1.f) * (LUTN - 1), fg = clampf(g, 0.f, 1.f) * (LUTN - 1), fb = clampf(b, 0.f, 1.f) * (LUTN - 1);
        int r0 = std::min((int)fr, LUTN - 2), g0 = std::min((int)fg, LUTN - 2), b0 = std::min((int)fb, LUTN - 2);
        float tr = fr - r0, tg = fg - g0, tb = fb - b0;
        float o[3] = {0.f, 0.f, 0.f};
        for (int db = 0; db < 2; db++)
            for (int dg = 0; dg < 2; dg++)
                for (int dr = 0; dr < 2; dr++) {
                    float w = (dr ? tr : 1 - tr) * (dg ? tg : 1 - tg) * (db ? tb : 1 - tb);
                    size_t k = (((size_t)(b0 + db) * LUTN + (g0 + dg)) * LUTN + (r0 + dr)) * 3;
                    o[0] += w * d[k]; o[1] += w * d[k + 1]; o[2] += w * d[k + 2];
                }
        r = o[0]; g = o[1]; b = o[2];
    }
};

}  // namespace

int process(const uint16_t* const* frames, int n, const Params& p, uint8_t* out, int* refIndexOut) {
    if (n < 1 || !frames || !out) return -1;
    if (p.cw < 64 || p.ch < 64 || (p.cw & 1) || (p.ch & 1) || (p.x0 & 1) || (p.y0 & 1)) return -2;
    if (p.x0 < 0 || p.y0 < 0 || p.x0 + p.cw > p.w || p.y0 + p.ch > p.h) return -3;
    if (p.scale < 1 || p.scale > 2) return -4;

    float wb[3];
    float nG = std::max(1e-3f, p.neutral[1]);
    for (int k = 0; k < 3; k++) wb[k] = nG / std::max(1e-3f, p.neutral[k]);

    // 1. mosaics and pyramids, sharpness gate
    std::vector<Pyr> pyr(n);
    std::vector<double> sharp(n, 0.0);
    {
        std::vector<float> mosaic;
        for (int i = 0; i < n; i++) {
            loadMosaic(frames[i], p, wb, mosaic, p.frameGain ? p.frameGain[i] : 1.f);
            pyr[i] = buildPyr(mosaic, p.cw, p.ch);
            const Plane& L = pyr[i].l[0];
            double s = 0.0;
            for (int y = 1; y < L.h - 1; y++)
                for (int x = 1; x < L.w - 1; x++) {
                    float lap = 4 * L.d[(size_t)y * L.w + x] - L.d[(size_t)y * L.w + x - 1] - L.d[(size_t)y * L.w + x + 1] -
                                L.d[(size_t)(y - 1) * L.w + x] - L.d[(size_t)(y + 1) * L.w + x];
                    s += (double)lap * lap;
                }
            sharp[i] = s;
        }
    }
    // HDR: frames with gain > 1.5 are short exposures (highlight protection); they never act as reference
    auto isShort = [&](int i) { return p.frameGain && p.frameGain[i] > 1.5f; };
    int shortIdx = -1;
    for (int i = 0; i < n; i++) if (isShort(i)) { shortIdx = i; break; }
    int nLong = 0;
    for (int i = 0; i < n; i++) if (!isShort(i)) nLong++;
    if (nLong < 1) return -5;
    int refIdx = -1;
    for (int i = 0; i < n; i++) if (!isShort(i) && (refIdx < 0 || sharp[i] > sharp[refIdx])) refIdx = i;
    if (refIndexOut) *refIndexOut = refIdx;
    std::vector<int> use;
    use.push_back(refIdx);
    for (int i = 0; i < n; i++)
        if (i != refIdx && !isShort(i) && sharp[i] >= 0.75 * sharp[refIdx]) use.push_back(i);
    // if the gate removed too many, take the next sharpest ones
    if ((int)use.size() < std::min(nLong, std::max(1, p.minFrames))) {
        std::vector<int> rest;
        for (int i = 0; i < n; i++) if (!isShort(i) && std::find(use.begin(), use.end(), i) == use.end()) rest.push_back(i);
        std::sort(rest.begin(), rest.end(), [&](int a, int b) { return sharp[a] > sharp[b]; });
        for (int i : rest) {
            if ((int)use.size() >= std::min(nLong, p.minFrames)) break;
            use.push_back(i);
        }
    }

    // 2. alignment of every used frame to the reference
    std::vector<Flow> flows(use.size());
    for (size_t k = 1; k < use.size(); k++) flows[k] = alignFrame(pyr[refIdx], pyr[use[k]]);
    // flows[0] stays empty (reference)

    const int s = p.scale;
    const int OW = p.cw * s, OH = p.ch * s;
    const size_t ON = (size_t)OW * OH;

    // 3. reference demosaic and output-grid reference
    Img refImg;
    {
        std::vector<float> mosaic;
        loadMosaic(frames[refIdx], p, wb, mosaic);
        demosaic(mosaic, p.cw, p.ch, p.cfa, refImg);
    }
    Img acc;
    acc.alloc(OW, OH);
    std::vector<float> wsum(ON, 1.f);
    if (s == 1) {
        acc.d = refImg.d;
    } else {
        parallel_for(OH, [&](int a, int b) {
            for (int Y = a; Y < b; Y++)
                for (int X = 0; X < OW; X++) {
                    float v[3];
                    bicubic(refImg, (X + 0.5f) / s - 0.5f, (Y + 0.5f) / s - 0.5f, v);
                    for (int k = 0; k < 3; k++) acc.c(k)[(size_t)Y * OW + X] = v[k];
                }
        });
    }
    Img refOut;
    if (s == 2) { refOut.d = acc.d; refOut.w = OW; refOut.h = OH; }
    const Img& cmp = (s == 1) ? refImg : refOut;

    // 4. merge the other frames
    const bool haveNoise = p.noiseS > 0.f || p.noiseO > 0.f;
    const float wbVar = (wb[0] * wb[0] + 2.f * wb[1] * wb[1] + wb[2] * wb[2]) * 0.25f;
    for (size_t k = 1; k < use.size(); k++) {
        Img frm;
        {
            std::vector<float> mosaic;
            loadMosaic(frames[use[k]], p, wb, mosaic);
            demosaic(mosaic, p.cw, p.ch, p.cfa, frm);
        }
        const Flow& fl = flows[k];
        parallel_for(OH, [&](int a, int b) {
            for (int Y = a; Y < b; Y++)
                for (int X = 0; X < OW; X++) {
                    float xr = (X + 0.5f) / s - 0.5f, yr = (Y + 0.5f) / s - 0.5f;
                    float dx, dy;
                    flowAt(fl, xr, yr, dx, dy);
                    float v[3];
                    if (s == 1) bilin(frm, xr + dx, yr + dy, v);
                    else bicubic(frm, xr + dx, yr + dy, v);
                    size_t i = (size_t)Y * OW + X;
                    float r0 = cmp.c(0)[i], r1 = cmp.c(1)[i], r2 = cmp.c(2)[i];
                    float d0 = v[0] - r0, d1 = v[1] - r1, d2 = v[2] - r2;
                    float dd = (d0 * d0 + d1 * d1 + d2 * d2) * (1.f / 3.f);
                    float lr = 0.3f * r0 + 0.6f * r1 + 0.1f * r2;
                    float sig2 = 0.006f * 0.006f + 0.004f * std::max(0.f, lr);
                    if (haveNoise) sig2 = std::max(2.f * (p.noiseS * std::max(0.f, lr) + p.noiseO) * wbVar, 0.5f * sig2);
                    float w = std::exp(-dd / (2.f * 4.f * sig2));  // tolerate about 2 sigma
                    acc.c(0)[i] += w * v[0];
                    acc.c(1)[i] += w * v[1];
                    acc.c(2)[i] += w * v[2];
                    wsum[i] += w;
                }
        });
    }
    refOut.d.clear(); refOut.d.shrink_to_fit();
    refImg.d.clear(); refImg.d.shrink_to_fit();
    parallel_for(OH, [&](int a, int b) {
        for (int Y = a; Y < b; Y++)
            for (int X = 0; X < OW; X++) {
                size_t i = (size_t)Y * OW + X;
                float inv = 1.f / wsum[i];
                for (int c = 0; c < 3; c++) acc.c(c)[i] *= inv;
            }
    });
    wsum.clear(); wsum.shrink_to_fit();

    // 4b. HDR highlight recovery: where the long-exposure merge is (nearly) clipped, take the aligned short frame
    int hdrUsed = 0;
    if (shortIdx >= 0) {
        Flow sfl = alignFrame(pyr[refIdx], pyr[shortIdx]);
        Img sfr;
        {
            std::vector<float> mosaic;
            loadMosaic(frames[shortIdx], p, wb, mosaic, p.frameGain[shortIdx]);
            demosaic(mosaic, p.cw, p.ch, p.cfa, sfr);
        }
        parallel_for(OH, [&](int a, int b) {
            for (int Y = a; Y < b; Y++)
                for (int X = 0; X < OW; X++) {
                    size_t i = (size_t)Y * OW + X;
                    float m = std::max(acc.c(0)[i] / wb[0], std::max(acc.c(1)[i] / wb[1], acc.c(2)[i] / wb[2]));
                    float t = clampf((m - 0.80f) / 0.18f, 0.f, 1.f);
                    float hl = t * t * (3.f - 2.f * t);
                    if (hl <= 0.f) continue;
                    float xr = (X + 0.5f) / s - 0.5f, yr = (Y + 0.5f) / s - 0.5f;
                    float dx, dy, v[3];
                    flowAt(sfl, xr, yr, dx, dy);
                    if (s == 1) bilin(sfr, xr + dx, yr + dy, v); else bicubic(sfr, xr + dx, yr + dy, v);
                    for (int c = 0; c < 3; c++) acc.c(c)[i] += (v[c] - acc.c(c)[i]) * hl;
                }
        });
        hdrUsed = 1;
    }

    // 5. colour: camera (white balanced) -> XYZ D50 -> linear sRGB
    static const float XYZ2SRGB_D50[9] = {3.1341359f, -1.6173860f, -0.4906622f,
                                          -0.9787955f, 1.9162544f, 0.0334429f,
                                          0.0719554f, -0.2289768f, 1.4053860f};
    static const float XYZ2P3_D50[9] = {2.4039341f, -0.9900304f, -0.3976136f,
                                        -0.8422700f, 1.7989580f, 0.0160456f,
                                        0.0481938f, -0.0973852f, 1.2736714f};
    const float* XYZ2SRGB = p.gamut == 1 ? XYZ2P3_D50 : XYZ2SRGB_D50;
    float M[9];
    if (p.hasFm) {
        for (int r = 0; r < 3; r++)
            for (int c = 0; c < 3; c++) {
                float v = 0.f;
                for (int k = 0; k < 3; k++) v += XYZ2SRGB[r * 3 + k] * p.fm[k * 3 + c];
                M[r * 3 + c] = v / nG;  // balanced = wb-applied / nG
            }
    } else {
        for (int i = 0; i < 9; i++) M[i] = (i % 4 == 0) ? 1.f / nG : 0.f;
    }
    float evScale = std::exp2(p.evBias);
    float* R = acc.c(0);
    float* G = acc.c(1);
    float* B = acc.c(2);
    std::vector<float> L(ON);
    parallel_for(OH, [&](int a, int b) {
        for (int Y = a; Y < b; Y++)
            for (int X = 0; X < OW; X++) {
                size_t i = (size_t)Y * OW + X;
                float r = R[i], g = G[i], bb = B[i];
                float lr = (M[0] * r + M[1] * g + M[2] * bb) * evScale;
                float lg = (M[3] * r + M[4] * g + M[5] * bb) * evScale;
                float lb = (M[6] * r + M[7] * g + M[8] * bb) * evScale;
                R[i] = std::max(0.f, lr); G[i] = std::max(0.f, lg); B[i] = std::max(0.f, lb);
                L[i] = 0.2126f * R[i] + 0.7152f * G[i] + 0.0722f * B[i];
            }
    });

    if (p.toneMap) {
        // gentle auto exposure toward a mid-grey key
        double sumLog = 0.0; size_t cnt = 0;
        for (size_t i = 0; i < ON; i += 7) { sumLog += std::log(std::max(1e-4f, L[i])); cnt++; }
        float key = (float)std::exp(sumLog / std::max<size_t>(1, cnt));
        float ae = std::pow(clampf(0.18f / std::max(1e-4f, key), 0.6f, 2.0f), 0.7f);
        for (size_t i = 0; i < ON; i++) { R[i] *= ae; G[i] *= ae; B[i] *= ae; L[i] *= ae; }

        // guided-filter local tone mapping on log luminance, computed at 1/4 resolution
        const int f = 4;
        int lw = std::max(2, OW / f), lh = std::max(2, OH / f);
        std::vector<float> low((size_t)lw * lh, 0.f);
        for (int y = 0; y < lh; y++)
            for (int x = 0; x < lw; x++) {
                float acc2 = 0.f; int c2 = 0;
                for (int dy = 0; dy < f; dy++)
                    for (int dx = 0; dx < f; dx++) {
                        int yy = std::min(OH - 1, y * f + dy), xx = std::min(OW - 1, x * f + dx);
                        acc2 += std::log2(std::max(1e-4f, L[(size_t)yy * OW + xx])); c2++;
                    }
                low[(size_t)y * lw + x] = acc2 / c2;
            }
        guidedSelf(low, lw, lh, std::max(2, 16 / f * (OW >= 3000 ? 2 : 1)), 0.05f);
        const float pivot = std::log2(0.25f);
        parallel_for(OH, [&](int a, int b) {
            for (int Y = a; Y < b; Y++)
                for (int X = 0; X < OW; X++) {
                    size_t i = (size_t)Y * OW + X;
                    float gx = clampf((X + 0.5f) / f - 0.5f, 0.f, (float)(lw - 1));
                    float gy = clampf((Y + 0.5f) / f - 0.5f, 0.f, (float)(lh - 1));
                    int x0 = (int)gx, y0 = (int)gy, x1 = std::min(x0 + 1, lw - 1), y1 = std::min(y0 + 1, lh - 1);
                    float tx = gx - x0, ty = gy - y0;
                    float base = (low[(size_t)y0 * lw + x0] * (1 - tx) + low[(size_t)y0 * lw + x1] * tx) * (1 - ty) +
                                 (low[(size_t)y1 * lw + x0] * (1 - tx) + low[(size_t)y1 * lw + x1] * tx) * ty;
                    float logL = std::log2(std::max(1e-4f, L[i]));
                    float detail = logL - base;
                    float nb = pivot + (base - pivot) * 0.68f;
                    float L2 = std::exp2(nb + detail * 1.12f);
                    float Lf = shoulder(L2);
                    float hdrL = L[i];
                    float ratio = clampf(Lf / std::max(1e-4f, L[i]), 0.f, 6.f);
                    float r = R[i] * ratio, g = G[i] * ratio, bb = B[i] * ratio;
                    const float sat = 1.08f;
                    r = Lf + (r - Lf) * sat; g = Lf + (g - Lf) * sat; bb = Lf + (bb - Lf) * sat;
                    R[i] = std::max(0.f, r); G[i] = std::max(0.f, g); B[i] = std::max(0.f, bb);
                    L[i] = hdrL / std::max(1e-4f, Lf);   // HDR/SDR luminance ratio, used for the gain map
                }
        });
        if (p.gainOut) {
            // 1/4-resolution Ultra HDR gain map: log2 boost clamped to 0..2 stops, stored as 0..255
            const int gw = OW / 4, gh = OH / 4;
            parallel_for(gh, [&](int a, int b) {
                for (int y = a; y < b; y++)
                    for (int x = 0; x < gw; x++) {
                        float acc3 = 0.f;
                        for (int dy = 0; dy < 4; dy++)
                            for (int dx = 0; dx < 4; dx++)
                                acc3 += clampf(std::log2(std::max(1e-3f, L[(size_t)(y * 4 + dy) * OW + x * 4 + dx])) - 0.35f, 0.f, 2.f);
                        uint8_t v = (uint8_t)(clampf(acc3 / 16.f / 2.f, 0.f, 1.f) * 255.f + 0.5f);
                        uint8_t* o = p.gainOut + ((size_t)y * gw + x) * 4;
                        o[0] = o[1] = o[2] = v; o[3] = 255;
                    }
            });
        }
    }
    L.clear(); L.shrink_to_fit();

    // 6. gamma encode, luma-only sharpening, write RGBA
    std::vector<float> Y(ON);
    parallel_for(OH, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < OW; x++) {
                size_t i = (size_t)y * OW + x;
                R[i] = srgbEnc(R[i]); G[i] = srgbEnc(G[i]); B[i] = srgbEnc(B[i]);
                Y[i] = 0.299f * R[i] + 0.587f * G[i] + 0.114f * B[i];
            }
    });
    // Noise level of the merged result in the encoded domain (per pixel, from the sensor model).
    const float neff = std::sqrt((float)std::max<size_t>(1, use.size()));
    const bool nm = haveNoise;
    auto sigmaEnc = [&](float y) {
        // y is encoded luma; go to linear, apply the noise model, come back: noise std in encoded units
        float lin = std::pow(clampf(y, 0.002f, 1.f), 2.2f);
        float var = nm ? (p.noiseS * lin + p.noiseO) * wbVar : (0.00004f + 0.0015f * lin);
        float sl = std::sqrt(std::max(var, 1e-9f)) / neff * 1.35f;  // after merge, with some tone-map lift
        return std::pow(lin + sl, 1.f / 2.2f) - std::pow(lin, 1.f / 2.2f);
    };
    const float dn = std::max(0.f, p.denoise);

    // 6a. chroma denoise at 1/4 resolution with a joint (luma + chroma) bilateral filter, so colour
    // never bleeds across edges; each full-res pixel then blends toward it only where it is noise-like.
    if (dn > 0.f) {
        const int f = 4;
        int lw = std::max(2, OW / f), lh = std::max(2, OH / f);
        std::vector<float> ly((size_t)lw * lh), cb((size_t)lw * lh), cr((size_t)lw * lh);
        parallel_for(lh, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < lw; x++) {
                    float sy = 0.f, sb = 0.f, sr = 0.f; int c2 = 0;
                    for (int dy = 0; dy < f; dy++)
                        for (int dx = 0; dx < f; dx++) {
                            int yy = std::min(OH - 1, y * f + dy), xx = std::min(OW - 1, x * f + dx);
                            size_t i = (size_t)yy * OW + xx;
                            sy += Y[i]; sb += B[i] - Y[i]; sr += R[i] - Y[i]; c2++;
                        }
                    size_t k = (size_t)y * lw + x;
                    ly[k] = sy / c2; cb[k] = sb / c2; cr[k] = sr / c2;
                }
        });
        std::vector<float> fb(cb), fr(cr);
        parallel_for(lh, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < lw; x++) {
                    size_t k = (size_t)y * lw + x;
                    float sg = sigmaEnc(ly[k]);
                    float tc = std::max(0.010f, 2.5f * sg * dn), tcc = 1.f / (2.f * tc * tc);
                    float ty = std::max(0.02f, 5.f * sg * dn), tyy = 1.f / (2.f * ty * ty);
                    float ab = 0.f, ar = 0.f, aw = 0.f;
                    for (int dy = -3; dy <= 3; dy++)
                        for (int dx = -3; dx <= 3; dx++) {
                            int yy = clampi(y + dy, 0, lh - 1), xx = clampi(x + dx, 0, lw - 1);
                            size_t j = (size_t)yy * lw + xx;
                            float db = cb[j] - cb[k], dr = cr[j] - cr[k], dl = ly[j] - ly[k];
                            float w = std::exp(-(db * db + dr * dr) * tcc - dl * dl * tyy);
                            ab += w * cb[j]; ar += w * cr[j]; aw += w;
                        }
                    fb[k] = ab / aw; fr[k] = ar / aw;
                }
        });
        parallel_for(OH, [&](int a, int b) {
            for (int y = a; y < b; y++) {
                float gy = clampf((y + 0.5f) / f - 0.5f, 0.f, (float)(lh - 1));
                int y0 = (int)gy, y1 = std::min(y0 + 1, lh - 1); float ty = gy - y0;
                for (int x = 0; x < OW; x++) {
                    size_t i = (size_t)y * OW + x;
                    float gx = clampf((x + 0.5f) / f - 0.5f, 0.f, (float)(lw - 1));
                    int x0 = (int)gx, x1 = std::min(x0 + 1, lw - 1); float tx = gx - x0;
                    auto S = [&](const std::vector<float>& v) {
                        return (v[(size_t)y0 * lw + x0] * (1 - tx) + v[(size_t)y0 * lw + x1] * tx) * (1 - ty) +
                               (v[(size_t)y1 * lw + x0] * (1 - tx) + v[(size_t)y1 * lw + x1] * tx) * ty;
                    };
                    float lb = S(fb), lr2 = S(fr);
                    float cbp = B[i] - Y[i], crp = R[i] - Y[i];
                    float thr = std::max(0.010f, 3.f * sigmaEnc(Y[i]) * dn);
                    float diff = std::max(std::fabs(cbp - lb), std::fabs(crp - lr2));
                    float wgt = 1.f - clampf((diff - thr) / (1.5f * thr), 0.f, 1.f);
                    wgt *= clampf(0.5f + 0.4f * dn, 0.f, 0.95f);
                    float nb = cbp + (lb - cbp) * wgt, nr = crp + (lr2 - crp) * wgt;
                    float yy = Y[i];
                    B[i] = yy + nb; R[i] = yy + nr;
                    G[i] = (yy - 0.299f * R[i] - 0.114f * B[i]) / 0.587f;
                }
            }
        });
    }

    Lut lut;
    const bool useLut = p.look == 1 || p.look == 2;
    if (useLut) lut.build(p.look);

    // 6b. luma denoise in flat areas + sharpening of real edges
    std::vector<float> blur(Y);
    int rad = s == 2 ? 2 : 1;
    boxBlur(blur, OW, OH, rad);
    boxBlur(blur, OW, OH, rad);
    float amt = p.sharpen * (s == 2 ? 1.2f : 1.0f);
    parallel_for(OH, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < OW; x++) {
                size_t i = (size_t)y * OW + x;
                float d = Y[i] - blur[i];
                float ad = std::fabs(d);
                float sg = sigmaEnc(Y[i]);
                float lo = std::max(0.0015f, 1.0f * sg * std::max(dn, 0.25f));
                float hi = lo + std::max(0.010f, 4.0f * sg * std::max(dn, 0.25f));
                float core = clampf((ad - lo) / (hi - lo), 0.f, 1.f);       // 0 = noise-like, 1 = real detail
                float flat = (1.f - core);
                float smooth = dn > 0.f ? -d * flat * clampf(0.7f * dn, 0.f, 0.9f) : 0.f;  // pull noise toward local mean
                float delta = smooth + d * amt * core;
                uint8_t* o = out + i * 4;
                float fr = clampf(R[i] + delta, 0.f, 1.f), fg = clampf(G[i] + delta, 0.f, 1.f), fb = clampf(B[i] + delta, 0.f, 1.f);
                if (useLut) lut.apply(fr, fg, fb);
                o[0] = (uint8_t)(fr * 255.f + 0.5f);
                o[1] = (uint8_t)(fg * 255.f + 0.5f);
                o[2] = (uint8_t)(fb * 255.f + 0.5f);
                o[3] = 255;
            }
    });
    return (int)use.size() + hdrUsed;
}

}  // namespace e70
