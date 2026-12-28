#include "ultra_raw_vivid.h"
#include "ultra_raw_types.h"

#include <algorithm>
#include <cmath>
#include <vector>

namespace ultraraw {
namespace {

// Colour: chroma gain vs source chroma |CbCr|/2, calibrated from three stacked vivo Gallery edits of
// Sony photos (2026-12-08). Their luma curves were dropped: together they pushed 210..255 into 251..254.
static const float kVividChroma[64] = {1.400f,1.400f,1.400f,1.400f,1.400f,1.342f,1.278f,1.204f,1.163f,1.139f,1.143f,1.157f,1.170f,1.166f,1.170f,1.167f,1.166f,1.175f,1.188f,1.199f,1.206f,1.210f,1.208f,1.202f,1.195f,1.188f,1.179f,1.164f,1.140f,1.114f,1.090f,1.071f,1.058f,1.053f,1.051f,1.050f,1.050f,1.052f,1.053f,1.052f,1.048f,1.041f,1.032f,1.025f,1.018f,1.011f,1.006f,1.003f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f};
static const float kVivid2Chroma[64] = {1.127f,1.116f,1.085f,1.103f,1.139f,1.164f,1.182f,1.204f,1.171f,1.134f,1.100f,1.091f,1.100f,1.116f,1.132f,1.135f,1.123f,1.106f,1.087f,1.068f,1.060f,1.061f,1.067f,1.073f,1.077f,1.078f,1.073f,1.064f,1.049f,1.032f,1.016f,1.000f,0.984f,0.974f,0.970f,0.967f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f};
static const float kVivid3Chroma[64] = {1.114f,1.101f,1.082f,1.061f,1.062f,1.079f,1.100f,1.127f,1.160f,1.174f,1.175f,1.173f,1.169f,1.162f,1.157f,1.155f,1.153f,1.152f,1.151f,1.148f,1.146f,1.143f,1.140f,1.137f,1.134f,1.133f,1.133f,1.136f,1.143f,1.147f,1.143f,1.141f,1.132f,1.119f,1.107f,1.097f,1.079f,1.063f,1.049f,1.034f,1.022f,1.015f,1.010f,1.006f,1.003f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f};
constexpr float kVividSat = 1.08f;
constexpr float kGainR = 0.985f, kGainB = 1.010f; // Temperature -5

// Tone: output level of the local average brightness, for clean (ISO <= 800) and noisy (>= 2800) photos.
constexpr int kKnots = 10;
const float kToneIn[kKnots] = {0, 10, 20, 40, 80, 120, 160, 200, 230, 255};
const float kToneClean[kKnots] = {4, 14, 32, 66, 124, 173, 209, 234, 247, 254};
// Daylight: the sky and the shade were already balanced in linear light, see balanceDaylight().
const float kToneDay[kKnots] = {2, 10, 21, 44, 90, 139, 187, 225, 244, 254};
constexpr float kWoodHueShift = 7.0f; // degrees
constexpr float kSkinNone = 0.3f, kSkinFull = 0.7f; // confidence of the skin mask
// Share of the photo that must be skin. An orange spray can passes for skin on up to 1.8%; people measured 11% and more.
constexpr float kSkinShare = 0.03f;
constexpr float kSkinHueShift = 5.0f, kSkinCalm = 0.18f; // against vivo: hue 28 -> 22 degrees, saturation 56 -> 45%
constexpr float kGreySkyChroma = 8.0f, kBlueSkyChroma = 45.0f, kCloudChroma = 0.6f, kSkyHueShift = 0.07f;
const float kToneNoisy[kKnots] = {3, 11, 25, 55, 115, 168, 207, 233, 247, 254};
// Luma the Gallery edits gave at the knots; their chroma is scaled when the new tone is darker.
const float kGalleryLuma[kKnots] = {15.6f, 23.3f, 41.1f, 73.8f, 129.0f, 188.1f, 231.1f, 246.5f, 253.8f, 254.0f};

// Tone for wide dark areas in scenes with a lot of darkness, e.g. an unlit room next to a lit wall.
const float kToneOpen[kKnots] = {5, 42, 64, 90, 130, 173, 209, 234, 247, 254};
// Same for bursts taken with the dark-scene exposure: they hold enough light to keep black black.
const float kToneOpenDark[kKnots] = {3, 14, 36, 78, 128, 173, 209, 234, 247, 254};
constexpr float kOpenDetail = 1.4f, kOpenDetailDark = 0.0f; // extra detail contrast in opened shadows
constexpr float kDarkLevel = 9.0f; // local average below this counts as dark
// Dim scenes: only what is dark itself is opened, not the brighter floor or wall beside it (a halo).
constexpr float kOpenSelfFull = 10.0f, kOpenSelfNone = 36.0f;

// Tone and colour for dim night scenes, where the curves above lift the midtones into a grey haze
// and push colours past the detail inside them.
const float kToneNight[kKnots] = {1, 6, 17, 46, 98, 150, 200, 235, 248, 254};
constexpr float kNightMedianFull = 66.0f, kNightMedianNone = 82.0f; // scene median luma
// How much of the colour gain is taken back. Near-greys lose half, so a tinted white does not get more
// tinted; real colours gain a little instead (negative) and are made deeper, to look rich, not bright.
constexpr float kNightGreyCut = 0.5f, kNightColourCut = -0.15f, kNightDepth = 0.17f;
// Veil (stray light, raised noise floor): how far the darkest 1% sits above a normal night black.
constexpr float kDimGentle = 0.65f; // dim scenes: how far the opening moves from kToneOpen to kToneOpenDark
constexpr float kNightBlack = 12.0f, kMaxVeil = 12.0f, kVeilReach = 140.0f;
constexpr float kNightShadowGrey = 0.75f; // colour removed in the deepest shadows, where it is sensor cast

constexpr float kDetailGain = 1.35f; // contrast of folds and texture around the local average
constexpr int kBaseScale = 4;        // the local average is computed at 1/4 size
constexpr int kBaseRadius = 12;
constexpr float kEdgeEps = 60.0f;    // variance above which an edge is kept in the average (no halo)

float clampf(float v, float lo, float hi) { return std::max(lo, std::min(hi, v)); }

float smooth(float lo, float hi, float v) {
    const float t = clampf((v - lo) / (hi - lo), 0.0f, 1.0f);
    return t * t * (3.0f - 2.0f * t);
}

float lookup(const float* table, int size, float pos) {
    const float p = clampf(pos, 0.0f, static_cast<float>(size - 1));
    const int i = std::min(size - 2, static_cast<int>(p));
    return table[i] + (table[i + 1] - table[i]) * (p - i);
}

/** Monotone cubic through the knots, sampled at 0..255. */
void buildCurve(const float* out, float* curve) {
    float d[kKnots - 1], m[kKnots];
    for (int i = 0; i < kKnots - 1; ++i) d[i] = (out[i + 1] - out[i]) / (kToneIn[i + 1] - kToneIn[i]);
    m[0] = d[0];
    m[kKnots - 1] = d[kKnots - 2];
    for (int i = 1; i < kKnots - 1; ++i) m[i] = 2.0f * d[i - 1] * d[i] / (d[i - 1] + d[i]);
    for (int v = 0, i = 0; v < 256; ++v) {
        while (i < kKnots - 2 && v >= kToneIn[i + 1]) ++i;
        const float h = kToneIn[i + 1] - kToneIn[i], u = (v - kToneIn[i]) / h, w = 1.0f - u;
        curve[v] = out[i] * (1 + 2 * u) * w * w + m[i] * h * u * w * w
                + out[i + 1] * u * u * (3 - 2 * u) - m[i + 1] * h * u * u * w;
    }
}

/** Wood in shade by day comes out golden: deep orange-brown moves towards red, at the same luma. */
void warmWood(float& r, float& g, float& b, float daylight) {
    if (!(r > g && g > b) || r < 8.0f) return;
    const float hue = 60.0f * (g - b) / (r - b), sat = (r - b) / r;
    const float w = daylight * smooth(14.0f, 28.0f, hue) * (1.0f - smooth(36.0f, 43.0f, hue)) * smooth(0.5f, 0.72f, sat);
    if (w <= 0.0f) return;
    const float y = 0.299f * r + 0.587f * g + 0.114f * b;
    g -= kWoodHueShift * w / 60.0f * (r - b);
    const float k = std::min(255.0f / r, y / (0.299f * r + 0.587f * g + 0.114f * b));
    r *= k;
    g *= k;
    b *= k;
}

/** Box mean with edge clamping. */
std::vector<float> boxMean(const std::vector<float>& src, int w, int h, int r, int threads) {
    std::vector<float> tmp(src.size()), out(src.size());
    const float norm = 1.0f / (2 * r + 1);
    parallelFor(0, h, threads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float* s = &src[static_cast<size_t>(y) * w];
            double sum = 0;
            for (int i = -r; i <= r; ++i) sum += s[std::max(0, std::min(w - 1, i))];
            for (int x = 0; x < w; ++x) {
                tmp[static_cast<size_t>(y) * w + x] = static_cast<float>(sum) * norm;
                sum += s[std::min(w - 1, x + r + 1)] - s[std::max(0, x - r)];
            }
        }
    });
    parallelFor(0, w, threads, [&](int x0, int x1) {
        const int n = x1 - x0;
        if (n <= 0) return;
        std::vector<double> sum(n, 0.0);
        auto row = [&](int y) { return &tmp[static_cast<size_t>(std::max(0, std::min(h - 1, y))) * w + x0]; };
        for (int i = -r; i <= r; ++i) for (int x = 0; x < n; ++x) sum[x] += row(i)[x];
        for (int y = 0; y < h; ++y) {
            const float* add = row(y + r + 1);
            const float* sub = row(y - r);
            float* o = &out[static_cast<size_t>(y) * w + x0];
            for (int x = 0; x < n; ++x) {
                o[x] = static_cast<float>(sum[x]) * norm;
                sum[x] += add[x] - sub[x];
            }
        }
    });
    return out;
}

/** Edge-preserving local average of the luma (self-guided filter) at 1/kBaseScale size. */
std::vector<float> localAverage(const uint32_t* px, int width, int height, int w, int h, int threads) {
    std::vector<float> l(static_cast<size_t>(w) * h), sq(l.size());
    parallelFor(0, h, threads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) for (int x = 0; x < w; ++x) {
            float sum = 0;
            int n = 0;
            for (int j = y * kBaseScale; j < std::min(height, (y + 1) * kBaseScale); ++j)
                for (int i = x * kBaseScale; i < std::min(width, (x + 1) * kBaseScale); ++i, ++n) {
                    const uint32_t p = px[static_cast<size_t>(j) * width + i];
                    sum += 0.299f * ((p >> 16) & 0xFF) + 0.587f * ((p >> 8) & 0xFF) + 0.114f * (p & 0xFF);
                }
            const size_t k = static_cast<size_t>(y) * w + x;
            l[k] = sum / n;
            sq[k] = l[k] * l[k];
        }
    });
    std::vector<float> a = boxMean(sq, w, h, kBaseRadius, threads), b = boxMean(l, w, h, kBaseRadius, threads);
    for (size_t k = 0; k < l.size(); ++k) {
        const float var = std::max(0.0f, a[k] - b[k] * b[k]);
        a[k] = var / (var + kEdgeEps);
        b[k] *= 1.0f - a[k];
    }
    a = boxMean(a, w, h, kBaseRadius, threads);
    b = boxMean(b, w, h, kBaseRadius, threads);
    for (size_t k = 0; k < l.size(); ++k) l[k] = a[k] * l[k] + b[k];
    return l;
}

/**
 * How far each part of the image moves to kToneOpen (0..1). Needs darkness both in the whole scene and
 * around the pixel, so black objects in a lit room stay black.
 */
std::vector<float> shadowOpening(const std::vector<float>& base, int w, int h, float noisy, int threads) {
    std::vector<float> dark(base.size());
    double total = 0;
    for (size_t k = 0; k < base.size(); ++k) {
        dark[k] = 1.0f - smooth(kDarkLevel, kDarkLevel * 2.0f, base[k]);
        total += dark[k];
    }
    const float scene = smooth(0.12f, 0.30f, static_cast<float>(total / base.size())) * (1.0f - 0.35f * noisy);
    if (scene <= 0.0f) return std::vector<float>(base.size(), 0.0f);
    const int r = std::max(1, static_cast<int>(0.06f * std::min(w, h)));
    dark = boxMean(boxMean(dark, w, h, r, threads), w, h, r, threads);
    // along a straight border half of the surroundings are dark: that must still count as fully dark
    for (float& d : dark) d = scene * smooth(0.15f, 0.45f, d);
    return dark;
}

/** Grey veil over a night scene, 0 when its darkest parts are already black. */
float veilLevel(const std::vector<float>& base) {
    std::vector<float> v(base);
    std::nth_element(v.begin(), v.begin() + v.size() / 100, v.end());
    return clampf(v[v.size() / 100] - kNightBlack, 0.0f, kMaxVeil);
}

/** Takes the veil out of the shadows, fading to nothing at kVeilReach; slope is never below 1. */
float unveil(float v, float veil) {
    const float t = std::max(0.0f, 1.0f - v / kVeilReach);
    return std::max(0.0f, v - veil * t * t);
}

/** 1 in dim scenes, 0 in lit ones. */
float dimness(const std::vector<float>& base) {
    std::vector<float> v(base);
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return 1.0f - smooth(kNightMedianFull, kNightMedianNone, v[v.size() / 2]);
}

/** The night look: dim scenes, except where wide dark areas are being opened. */
float nightStrength(float dim, const std::vector<float>& opening, float noisy) {
    const float opened = *std::max_element(opening.begin(), opening.end()) / (1.0f - 0.35f * noisy);
    return dim * (1.0f - clampf(opened, 0.0f, 1.0f));
}

/** Skin comes out yellow and heavy: it moves towards red and gets lighter in colour, at the same luma. */
void naturalSkin(float& r, float& g, float& b, float skin) {
    if (!(r > g && g > b) || r < 8.0f) return;
    const float chroma = r - b, hue = 60.0f * (g - b) / chroma, sat = chroma / r;
    const float w = skin * (1.0f - smooth(42.0f, 52.0f, hue)) // green or grey at the rim of the mask is not skin
            * (1.0f - smooth(0.78f, 0.92f, sat) * smooth(70.0f, 130.0f, r)); // nor is a bright pure orange
    const float y = 0.299f * r + 0.587f * g + 0.114f * b;
    const float newHue = hue - w * kSkinHueShift * smooth(16.0f, 26.0f, hue);
    const float newChroma = chroma * (1.0f - w * kSkinCalm * smooth(0.3f, 0.55f, sat));
    // r = b + chroma, g = b + chroma * hue / 60, solved for the same luma
    b = y - newChroma * (0.299f + 0.587f * newHue / 60.0f);
    g = b + newChroma * newHue / 60.0f;
    r = b + newChroma;
}

} // namespace

void applyVividLook(uint32_t* px, int width, int height, int iso, bool darkScene, float daylight,
        const uint8_t* skinMask, int skinW, int skinH, int numThreads) {
    if (px == nullptr || width < 8 || height < 8) return;
    if (skinMask != nullptr) {
        const size_t cells = static_cast<size_t>(skinW) * skinH;
        const auto sure = std::count_if(skinMask, skinMask + cells, [](uint8_t v) { return v >= 128; });
        if (static_cast<float>(sure) < kSkinShare * cells) skinMask = nullptr;
    }
    const float noisy = clampf((iso - 800) / 2000.0f, 0.0f, 1.0f);
    float knots[kKnots], tone[256], open[256], gallery[256];
    const float openDetail = darkScene ? kOpenDetailDark : kOpenDetail;
    buildCurve(kGalleryLuma, gallery);

    const int bw = (width + kBaseScale - 1) / kBaseScale, bh = (height + kBaseScale - 1) / kBaseScale;
    const std::vector<float> base = localAverage(px, width, height, bw, bh, numThreads);
    const std::vector<float> opening = shadowOpening(base, bw, bh, noisy, numThreads);
    const float dim = darkScene ? 0.0f : dimness(base) * (1.0f - daylight);
    const float night = nightStrength(dim, opening, noisy);
    // dim scenes open gently: the full lift turns a dark wooden wall into grey haze
    const float gentle = darkScene ? 1.0f : kDimGentle * dim;
    for (int i = 0; i < kKnots; ++i) knots[i] = kToneOpen[i] + (kToneOpenDark[i] - kToneOpen[i]) * gentle;
    buildCurve(knots, open);
    const float veil = night > 0.0f ? night * veilLevel(base) : 0.0f;
    for (int i = 0; i < kKnots; ++i) {
        knots[i] = kToneClean[i] + (kToneNoisy[i] - kToneClean[i]) * noisy;
        knots[i] += (kToneNight[i] - knots[i]) * night;
        knots[i] += (kToneDay[i] - knots[i]) * daylight;
    }
    buildCurve(knots, tone);
    const auto skinAt = [&](int x, int y) {
        const float fx = clampf((x + 0.5f) * skinW / width - 0.5f, 0.0f, skinW - 1.001f);
        const float fy = clampf((y + 0.5f) * skinH / height - 0.5f, 0.0f, skinH - 1.001f);
        const int i = static_cast<int>(fx), j = static_cast<int>(fy);
        const float u = fx - i, v = fy - j;
        const uint8_t* m = skinMask + static_cast<size_t>(j) * skinW + i;
        return smooth(kSkinNone, kSkinFull, ((m[0] * (1 - u) + m[1] * u) * (1 - v) + (m[skinW] * (1 - u) + m[skinW + 1] * u) * v) / 255.0f);
    };
    // Gain of the three edits on top of each other, for source chroma / 2 in steps of 1/64
    constexpr int kFine = 64;
    std::vector<float> chromaGain(182 * kFine);
    for (size_t k = 0; k < chromaGain.size(); ++k) {
        const float c = static_cast<float>(k) / kFine, one = lookup(kVividChroma, 64, c) * kVividSat, two = one * lookup(kVivid2Chroma, 64, c * one);
        chromaGain[k] = two * lookup(kVivid3Chroma, 64, c * two);
    }
    const bool opens = daylight < 1.0f && *std::max_element(opening.begin(), opening.end()) > 0.0f;
    std::vector<int> cell(width);
    std::vector<float> cellPart(width);
    for (int x = 0; x < width; ++x) {
        const float sx = clampf((x + 0.5f) / kBaseScale - 0.5f, 0.0f, bw - 1.0f);
        cell[x] = static_cast<int>(sx);
        cellPart[x] = sx - cell[x];
    }
    std::vector<float> lum(static_cast<size_t>(width) * height);
    parallelFor(0, height, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float sy = clampf((y + 0.5f) / kBaseScale - 0.5f, 0.0f, bh - 1.0f);
            const int j0 = static_cast<int>(sy), j1 = std::min(bh - 1, j0 + 1);
            const float fy = sy - j0;
            const size_t top = static_cast<size_t>(j0) * bw, bottom = static_cast<size_t>(j1) * bw;
            for (int x = 0; x < width; ++x) {
                const int i0 = cell[x], i1 = std::min(bw - 1, i0 + 1);
                const float fx = cellPart[x];
                auto sample = [&](const std::vector<float>& m) {
                    return (m[top + i0] * (1 - fx) + m[top + i1] * fx) * (1 - fy) + (m[bottom + i0] * (1 - fx) + m[bottom + i1] * fx) * fy;
                };
                float avg = sample(base);
                const float opened = opens ? (1.0f - daylight) * sample(opening) * (1.0f - dim * smooth(kOpenSelfFull, kOpenSelfNone, avg)) : 0.0f;

                const size_t idx = static_cast<size_t>(y) * width + x;
                const uint32_t p = px[idx];
                const float r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                float Y = 0.299f * r + 0.587f * g + 0.114f * b;
                if (veil > 0.0f) {
                    avg = unveil(avg, veil);
                    Y = unveil(Y, veil);
                }

                const float dark = clampf((90.0f - avg) / 60.0f, 0.0f, 1.0f);
                const float detail = (kDetailGain - (0.15f + 0.25f * noisy) * dark) * (1.0f + openDetail * opened * dark);
                const float closedTone = lookup(tone, 256, avg);
                float out = closedTone + (opened > 0.0f ? opened * (lookup(open, 256, avg) - closedTone) : 0.0f) + detail * (Y - avg);
                if (out > 240.0f) out = 240.0f + 14.0f * (1.0f - std::exp(-(out - 240.0f) / 14.0f));
                if (out < 6.0f) out = 6.0f * std::exp((out - 6.0f) / 6.0f);

                float cb = -0.168736f * r - 0.331264f * g + 0.5f * b;
                float cr = 0.5f * r - 0.418688f * g - 0.081312f * b;
                const float sourceChroma = std::sqrt(cb * cb + cr * cr);
                float gain = lookup(chromaGain.data(), static_cast<int>(chromaGain.size()), sourceChroma * (0.5f * kFine));
                gain *= std::sqrt(clampf(out / lookup(gallery, 256, Y), 0.3f, 1.3f));
                // the sensor's colour cast dominates in the deepest shadows: do not lift it along
                // (a gentle opening does not lift enough for that and keeps the real colour)
                gain *= 1.0f - 0.55f * (1.0f - dim) * opened * (1.0f - smooth(8.0f, 45.0f, avg));
                if (night > 0.0f) {
                    const float cut = kNightGreyCut + (kNightColourCut - kNightGreyCut) * smooth(7.0f, 18.0f, sourceChroma);
                    gain = std::pow(gain, 1.0f - cut * night)
                            * (1.0f - kNightShadowGrey * night * (1.0f - smooth(8.0f, 36.0f, std::max(avg, Y))));
                    out *= 1.0f - kNightDepth * night * smooth(10.0f, 70.0f, sourceChroma * gain);
                }
                if (daylight > 0.0f && cb > 0.0f) {
                    // Sky: clouds stay nearly white, and blue keeps its own strength and leans away from purple.
                    const float sky = daylight * smooth(60.0f, 110.0f, out) * smooth(-0.1f, 0.3f, -cr / cb);
                    const float pale = kCloudChroma + (1.0f - kCloudChroma) * smooth(kGreySkyChroma, kBlueSkyChroma, sourceChroma);
                    gain += (std::min(gain, 1.0f) * pale - gain) * sky;
                    cr -= kSkyHueShift * cb * sky;
                }
                cb *= gain;
                cr *= gain;
                float dr = 1.402f * cr + (kGainR - 1.0f) * out;
                float dg = -0.344136f * cb - 0.714136f * cr;
                float db = 1.772f * cb + (kGainB - 1.0f) * out;
                // out of range: reduce saturation instead of clipping a channel, which would shift the hue
                float fit = 1.0f;
                for (const float d : {dr, dg, db}) {
                    if (out + d > 255.0f) fit = std::min(fit, (255.0f - out) / d);
                    else if (out + d < 0.0f) fit = std::min(fit, -out / d);
                }
                float ro = out + dr * fit, go = out + dg * fit, bo = out + db * fit;
                const float skin = skinMask != nullptr ? skinAt(x, y) : 0.0f;
                if (skin > 0.0f) naturalSkin(ro, go, bo, skin);
                if (daylight > 0.0f) warmWood(ro, go, bo, daylight * (1.0f - skin));
                px[idx] = (p & 0xFF000000u) | (static_cast<uint32_t>(clampf(ro, 0, 255) + 0.5f) << 16)
                        | (static_cast<uint32_t>(clampf(go, 0, 255) + 0.5f) << 8) | static_cast<uint32_t>(clampf(bo, 0, 255) + 0.5f);
                lum[idx] = 0.299f * ro + 0.587f * go + 0.114f * bo;
            }
        }
    });

    // Sharpen +13: light unsharp mask (3x3 binomial, measured +8..12% fine-detail gain)
    parallelFor(0, height, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int ya = std::max(0, y - 1), yb = std::min(height - 1, y + 1);
            for (int x = 0; x < width; ++x) {
                const int xa = std::max(0, x - 1), xb = std::min(width - 1, x + 1);
                auto L = [&](int yy, int xx) { return lum[static_cast<size_t>(yy) * width + xx]; };
                const float bl = (L(ya, xa) + 2 * L(ya, x) + L(ya, xb) + 2 * L(y, xa) + 4 * L(y, x)
                        + 2 * L(y, xb) + L(yb, xa) + 2 * L(yb, x) + L(yb, xb)) * (1.0f / 16.0f);
                const float d = clampf((L(y, x) - bl) * 0.20f, -6.0f, 6.0f);
                if (std::fabs(d) < 0.3f) continue;
                const size_t i = static_cast<size_t>(y) * width + x;
                const uint32_t p = px[i];
                auto add = [&](int shift) { return static_cast<uint32_t>(clampf(((p >> shift) & 0xFF) + d + 0.5f, 0.0f, 255.0f)) << shift; };
                px[i] = (p & 0xFF000000u) | add(16) | add(8) | add(0);
            }
        }
    });
}

} // namespace ultraraw
