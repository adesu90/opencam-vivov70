#include "ultra_raw_daylight.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace ultraraw {

namespace {

// Sensor green per ISO 100 and second. Measured: rooms up to 5.4, a shaded terrace by day 13 and 23.
constexpr float kLightNone = 7.0f, kLightFull = 11.0f;

// Share of the picture that is as bright as things outdoors. Measured through a door by day: 1.6% .. 11%,
// all other rooms, lamps and screens included: 0.1% at most.
constexpr float kOutdoorLight = 60.0f, kDoorNone = 0.004f, kDoorFull = 0.012f;

constexpr int kWorkSize = 1024;                         // long side of the maps
constexpr int kBaseRadius = 24;                         // edge-aware local brightness
constexpr float kBaseEdge = 0.35f;                      // variance in stops^2 above which an edge is kept
constexpr int kThinRadius = 14;                         // leaves, poles and wires up to twice this wide are not shade
constexpr int kShadeRadius = 40;
constexpr float kShadeEdge = 0.3f;

constexpr float kSkyStart = -2.0f, kSkySlope = 0.35f;   // from this level (log2) up, bright areas are compressed
constexpr float kSkyDarken = 0.4f, kCloudContrast = 1.5f;
// Overcast sky gets deeper while the brightest clouds stay white.
constexpr float kGreySkyEv = 0.3f, kGreySkyFrom = -1.5f, kGreySkyFull = 0.0f, kGreySkyFade = 0.5f, kGreySkyEnd = 2.5f;
constexpr float kBlueSkyEv = 1.2f, kBlueNone = 0.4f, kBlueFull = 2.1f; // log2(B/R); rain clouds are bluish too, below 0.8
constexpr int kBlueRadius = 10;
constexpr float kBlueEdge = 0.05f;
constexpr int kBehindBlur = 4;
constexpr float kSilhouette = 0.4f; // how far poles and leaves in front of the sky are darkened along with it; 1 is too harsh
constexpr int kColourCell = 4;
constexpr float kCalmFull = -5.0f, kCalmNone = -3.0f;   // log2 brightness
constexpr float kRoomSoft = 0.4f; // less contrast there, which also calms grain without blurring anything
constexpr float kRoomEv = 0.9f, kRoomStart = -5.0f, kRoomFull = -7.5f; // dark room around a doorway; more shows grain
constexpr float kShadeStart = -2.556f, kShadeSlope = 0.55f, kShadeMaxEv = 1.8f; // log2(0.17)
constexpr float kDeepStart = -5.7f, kDeepSlope = 0.6f, kDeepMaxEv = 1.5f; // extra for deep shade under a dull sky
constexpr float kBlackEv = -11.5f, kBlackRoomEv = -9.5f; // true black is not lifted; a dark room has more grain than open shade
constexpr float kThinDarkEv = 0.8f;                     // wires and twigs washed out by the sky; more blackens leaf tips
constexpr float kKnee = 0.6f;
constexpr float kFloor = -10.0f;                        // darker than this is black

inline float smooth(float a, float b, float x) {
    const float t = std::max(0.0f, std::min(1.0f, (x - a) / (b - a)));
    return t * t * (3.0f - 2.0f * t);
}

/** 2^x for -100 < x < 100, within 2e-7 of it; unlike std::exp2 the compiler can run it on several pixels at once. */
inline float quickExp2(float x) {
    const float whole = std::floor(x), t = x - whole;
    const float part = 1.0f + t * (0.693147182f + t * (0.240226462f + t * (0.0555032805f + t * (0.00961835472f
            + t * (0.00133973406f + t * (0.000154034682f + t * 0.0000109539701f))))));
    const int32_t bits = (static_cast<int32_t>(whole) + 127) << 23;
    float power;
    std::memcpy(&power, &bits, sizeof(power));
    return power * part;
}

inline float quickExp(float x) { return quickExp2(x * 1.44269504f); }

float sceneLight(std::vector<float>& greens, const UltraRawMetadata& meta) {
    std::nth_element(greens.begin(), greens.begin() + greens.size() / 2, greens.end());
    const double seconds = std::max<int64_t>(1, meta.exposureTimeNs) * 1e-9;
    return static_cast<float>(greens[greens.size() / 2] / (std::max(1, meta.iso) * 0.01 * seconds));
}

/** max(0, t) with a rounded corner. */
inline float softPositive(float t) {
    return t <= -kKnee ? 0.0f : (t >= kKnee ? t : (t + kKnee) * (t + kKnee) / (4.0f * kKnee));
}

/** Exposure change of the sky and other bright areas at this level. */
inline float skyEv(float level) {
    return -kSkySlope * softPositive(level - kSkyStart) - kSkyDarken * smooth(-1.0f, 1.0f, level)
            - kGreySkyEv * smooth(kGreySkyFrom, kGreySkyFull, level) * (1.0f - smooth(kGreySkyFade, kGreySkyEnd, level));
}

/** Guided filter: target ~ slope * guide + offset, following the edges of the guide. */
void fitToGuide(const std::vector<float>& guide, const std::vector<float>& target, int w, int h, int radius, float edge,
        int threads, std::vector<float>& slope, std::vector<float>& offset) {
    std::vector<float> square(guide.size()), product(guide.size());
    for (size_t k = 0; k < guide.size(); ++k) {
        square[k] = guide[k] * guide[k];
        product[k] = guide[k] * target[k];
    }
    const std::vector<float> mean = boxMean(guide, w, h, radius, threads);
    square = boxMean(square, w, h, radius, threads);
    slope = boxMean(product, w, h, radius, threads);
    offset = boxMean(target, w, h, radius, threads);
    for (size_t k = 0; k < guide.size(); ++k) {
        slope[k] = (slope[k] - mean[k] * offset[k]) / (std::max(0.0f, square[k] - mean[k] * mean[k]) + edge);
        offset[k] -= slope[k] * mean[k];
    }
    slope = boxMean(slope, w, h, radius, threads);
    offset = boxMean(offset, w, h, radius, threads);
}

/**
 * Blue and purple fringe of dark pixels next to a much brighter sky; thin dark things also get their depth back.
 * blueSky (w wide, one cell per scale pixels) marks real blue sky, which must keep its colour beside a cloud.
 */
void removeSkyFringe(std::vector<float>& rgb, std::vector<float>& logLuma, const std::vector<float>& blueSky, int w, int scale,
        int width, int height, float daylight, int threads) {
    static constexpr int kAcross[4][2] = {{4, 0}, {0, 4}, {3, 3}, {3, -3}};
    std::vector<float> deeper(logLuma.size(), 0.0f); // applied at the end: neighbours still read the original level
    parallelFor(0, height, threads, [&](int y0, int y1) {
        std::vector<float> besideRow(width), acrossRow(width);
        for (int y = y0; y < y1; ++y) {
            // Blue sky beside a cloud is brighter on one side only; a wire or twig has sky on both sides.
            const float* own = &logLuma[static_cast<size_t>(y) * width];
            std::copy(own, own + width, besideRow.begin());
            std::copy(own, own + width, acrossRow.begin());
            for (const auto& o : kAcross) {
                const float* one = &logLuma[static_cast<size_t>(std::min(height - 1, std::max(0, y + o[1]))) * width];
                const float* other = &logLuma[static_cast<size_t>(std::min(height - 1, std::max(0, y - o[1]))) * width];
                const int dx = o[0];
                auto widen = [&](int x, float a, float b) {
                    besideRow[x] = std::max(besideRow[x], std::max(a, b));
                    acrossRow[x] = std::max(acrossRow[x], std::min(a, b));
                };
                const int inner = std::min(width, dx);
                for (int x = 0; x < inner; ++x) widen(x, one[std::min(width - 1, x + dx)], other[0]);
                float* beside = besideRow.data();
                float* across = acrossRow.data();
                for (int x = inner; x < width - dx; ++x) {
                    const float a = one[x + dx], b = other[x - dx];
                    beside[x] = std::max(beside[x], std::max(a, b));
                    across[x] = std::max(across[x], std::min(a, b));
                }
                for (int x = std::max(inner, width - dx); x < width; ++x) widen(x, one[width - 1], other[x - dx]);
            }
            for (int x = 0; x < width; ++x) {
                const float beside = besideRow[x], across = acrossRow[x];
                const size_t i = static_cast<size_t>(y) * width + x;
                if (beside <= -3.0f || beside - logLuma[i] <= 0.2f) continue; // no brighter sky near: nothing below applies
                float& r = rgb[i * 3];
                float& g = rgb[i * 3 + 1];
                float& b = rgb[i * 3 + 2];
                const float luma = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                if (luma < 1e-4f) continue;
                const float blue = smooth(0.03f, 0.18f, (b - std::max(r, g)) / luma);
                const float purple = smooth(0.03f, 0.14f, (std::min(r, b) - g) / luma);
                auto edge = [&](float bright) { return smooth(-3.0f, -2.0f, bright) * smooth(0.2f, 0.585f, bright - logLuma[i]); };
                const float greySky = 1.0f - blueSky[static_cast<size_t>(y / scale) * w + x / scale];
                const float amount = 0.95f * daylight * std::max(purple * edge(beside), blue * std::max(edge(across), std::max(greySky * edge(beside),
                        // a leaf against the sky: far darker than any blue sky beside a cloud
                        smooth(-3.0f, -2.0f, beside) * smooth(1.6f, 2.4f, beside - logLuma[i]))));
                // A hairline wire is mixed with the sky and keeps a faint green or yellow tint; leaves are far more colourful.
                const float faint = 1.0f - smooth(0.12f, 0.3f, (std::max(r, std::max(g, b)) - std::min(r, std::min(g, b))) / luma);
                const float neutral = std::max(amount, daylight * faint * edge(across));
                const float thinEv = -kThinDarkEv * daylight * smooth(-3.0f, -2.0f, across) * smooth(0.4f, 1.6f, across - logLuma[i]);
                const float thin = std::exp2(thinEv);
                deeper[i] = thinEv;
                r = (r + (luma - r) * neutral) * thin;
                g = (g + (luma - g) * neutral) * thin;
                b = (b + (luma - b) * neutral) * thin;
            }
        }
    });
    for (size_t i = 0; i < logLuma.size(); ++i) logLuma[i] += deeper[i];
}

} // namespace

float daylightStrength(const std::vector<float>& rgbLinear, const UltraRawMetadata& meta) {
    std::vector<float> greens;
    greens.reserve(rgbLinear.size() / 3 / 97 + 1);
    for (size_t p = 1; p < rgbLinear.size(); p += 97 * 3) greens.push_back(rgbLinear[p]);
    if (greens.empty()) return 0.0f;
    return smooth(kLightNone, kLightFull, sceneLight(greens, meta));
}

float doorwayStrength(const std::vector<float>& rgbLinear, const UltraRawMetadata& meta) {
    const float limit = static_cast<float>(kOutdoorLight * std::max(1, meta.iso) * 0.01 * std::max<int64_t>(1, meta.exposureTimeNs) * 1e-9);
    size_t bright = 0, count = 0;
    for (size_t p = 1; p < rgbLinear.size(); p += 37 * 3, ++count) bright += rgbLinear[p] > limit;
    return count == 0 ? 0.0f : smooth(kDoorNone, kDoorFull, static_cast<float>(bright) / count) * (1.0f - daylightStrength(rgbLinear, meta));
}

bool isDaylightRaw(const std::vector<uint16_t>& raw, const UltraRawMetadata& meta) {
    const bool shaded = meta.lscWidth > 0 && meta.lscHeight > 0
            && meta.lscMap.size() >= static_cast<size_t>(meta.lscWidth) * meta.lscHeight * 4;
    std::vector<float> greens;
    for (int y = 0; y < meta.height; y += 16) for (int x = 0; x < meta.width; x += 16) {
        const int gx = cfaToRgbChannel(cfaChannel(x, y, meta.cfaPattern)) == 1 ? x : x + 1;
        if (gx >= meta.width) continue;
        const int channel = cfaChannel(gx, y, meta.cfaPattern);
        const float black = meta.blackLevel[channel];
        const float shading = !shaded ? 1.0f : meta.lscMap[(static_cast<size_t>(y) * meta.lscHeight / meta.height * meta.lscWidth
                + static_cast<size_t>(gx) * meta.lscWidth / meta.width) * 4 + channel];
        greens.push_back((raw[static_cast<size_t>(y) * meta.width + gx] - black) / std::max(1.0f, meta.whiteLevel - black) * shading);
    }
    return !greens.empty() && sceneLight(greens, meta) > kLightNone;
}

/**
 * Colour speckle in the dark room around a doorway: takes the colour from the surrounding 12 px and leaves the
 * brightness of every pixel alone, so texture stays.
 */
static void calmDarkColour(std::vector<float>& rgb, int width, int height,
        float doorway, int threads) {
    const int w = (width + kColourCell - 1) / kColourCell, h = (height + kColourCell - 1) / kColourCell;
    std::vector<float> mean[3];
    for (int c = 0; c < 3; ++c) {
        mean[c].assign(static_cast<size_t>(w) * h, 0.0f);
        parallelFor(0, h, threads, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) for (int x = 0; x < w; ++x) {
                float sum = 0.0f;
                int n = 0;
                for (int j = y * kColourCell; j < std::min(height, (y + 1) * kColourCell); ++j)
                    for (int i = x * kColourCell; i < std::min(width, (x + 1) * kColourCell); ++i, ++n)
                        sum += rgb[(static_cast<size_t>(j) * width + i) * 3 + c];
                mean[c][static_cast<size_t>(y) * w + x] = sum / n;
            }
        });
        mean[c] = boxMean(mean[c], w, h, 1, threads);
    }
    parallelFor(0, height, threads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float fy = std::max(0.0f, std::min(h - 1.0f, (y + 0.5f) / kColourCell - 0.5f));
            const int j = std::min(h - 2, static_cast<int>(fy));
            const float v = fy - j;
            for (int x = 0; x < width; ++x) {
                const size_t p = static_cast<size_t>(y) * width + x;
                const float fx = std::max(0.0f, std::min(w - 1.0f, (x + 0.5f) / kColourCell - 0.5f));
                const int i = std::min(w - 2, static_cast<int>(fx));
                const float u = fx - i;
                const size_t k = static_cast<size_t>(j) * w + i;
                float m[3];
                for (int c = 0; c < 3; ++c) m[c] = (mean[c][k] * (1 - u) + mean[c][k + 1] * u) * (1 - v)
                        + (mean[c][k + w] * (1 - u) + mean[c][k + w + 1] * u) * v;
                const float around = 0.2126f * m[0] + 0.7152f * m[1] + 0.0722f * m[2];
                if (around < 1e-5f) continue;
                const float amount = doorway * (1.0f - smooth(kCalmFull, kCalmNone, std::log2(around)));
                if (amount <= 0.0f) continue;
                const float luma = 0.2126f * rgb[p * 3] + 0.7152f * rgb[p * 3 + 1] + 0.0722f * rgb[p * 3 + 2];
                for (int c = 0; c < 3; ++c) rgb[p * 3 + c] += (std::max(0.0f, m[c]) / around * luma - rgb[p * 3 + c]) * amount;
            }
        }
    });
}

void balanceDaylight(std::vector<float>& rgb, std::vector<float>& logLuma, int width, int height,
        float daylight, float doorway, int numThreads) {
    if (daylight <= 0.0f || width < 8 || height < 8) return;
    if (doorway > 0.0f) calmDarkColour(rgb, width, height, doorway, numThreads);
    const int scale = std::max(2, std::max(width, height) / kWorkSize);
    const int w = (width + scale - 1) / scale, h = (height + scale - 1) / scale;
    std::vector<float> level(static_cast<size_t>(w) * h), blue(level.size()), blueSky(level.size());
    parallelFor(0, h, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) for (int x = 0; x < w; ++x) {
            float sum = 0.0f, colour[3] = {1e-5f, 1e-5f, 1e-5f};
            int n = 0;
            for (int j = y * scale; j < std::min(height, (y + 1) * scale); ++j)
                for (int i = x * scale; i < std::min(width, (x + 1) * scale); ++i, ++n) {
                    const size_t p = static_cast<size_t>(j) * width + i;
                    sum += logLuma[p];
                    for (int c = 0; c < 3; ++c) colour[c] += std::max(0.0f, rgb[p * 3 + c]);
                }
            blue[static_cast<size_t>(y) * w + x] = smooth(kBlueNone, kBlueFull, std::log2(colour[2] / colour[0]))
                    * smooth(0.0f, 0.3f, std::log2(colour[1] / colour[0])) * smooth(0.0f, 0.3f, std::log2(colour[2] / colour[1]));
            blueSky[static_cast<size_t>(y) * w + x] = smooth(0.45f, 0.9f, std::log2(colour[2] / colour[0])) * smooth(-3.0f, -2.0f, sum / n);
            level[static_cast<size_t>(y) * w + x] = std::max(kFloor, sum / n);
        }
    });

    // Shade is what stays dark once thin things in front of the sky are closed; they must not be lifted to grey.
    std::vector<float> closed = level, shadeSlope, shadeOffset, baseSlope, baseOffset;
    minMaxFilter(closed, w, h, kThinRadius, true, numThreads);
    minMaxFilter(closed, w, h, kThinRadius, false, numThreads);
    fitToGuide(level, closed, w, h, kShadeRadius, kShadeEdge, numThreads, shadeSlope, shadeOffset);
    minMaxFilter(blueSky, w, h, 4, true, numThreads);
    const std::vector<float> behind = boxMean(boxMean(closed, w, h, kBehindBlur, numThreads), w, h, kBehindBlur, numThreads);
    // Judged by area, not by pixel: grain must not decide what is sky.
    std::vector<float> blueSlope, blueOffset;
    fitToGuide(level, blue, w, h, kBlueRadius, kBlueEdge, numThreads, blueSlope, blueOffset);
    fitToGuide(level, level, w, h, kBaseRadius, kBaseEdge, numThreads, baseSlope, baseOffset);
    const float black = kBlackEv + (kBlackRoomEv - kBlackEv) * doorway;

    // Row by row: the maps are enlarged first, so that the formula itself runs on several pixels at once.
    const std::vector<float>* const maps[] = {&baseSlope, &baseOffset, &shadeSlope, &shadeOffset, &behind, &blueSlope, &blueOffset};
    constexpr int kMaps = 7;
    std::vector<int> cell(width);
    std::vector<float> part(width);
    for (int x = 0; x < width; ++x) {
        const float fx = std::max(0.0f, std::min(w - 1.0f, (x + 0.5f) / scale - 0.5f));
        cell[x] = std::min(w - 2, static_cast<int>(fx));
        part[x] = fx - cell[x];
    }
    parallelFor(0, height, numThreads, [&](int y0, int y1) {
        std::vector<float> narrow(w), rows[kMaps], gains(width);
        for (auto& row : rows) row.resize(width);
        for (int y = y0; y < y1; ++y) {
            const float fy = std::max(0.0f, std::min(h - 1.0f, (y + 0.5f) / scale - 0.5f));
            const int j = std::min(h - 2, static_cast<int>(fy));
            const float v = fy - j;
            for (int k = 0; k < kMaps; ++k) {
                const float* top = maps[k]->data() + static_cast<size_t>(j) * w;
                for (int i = 0; i < w; ++i) narrow[i] = top[i] * (1 - v) + top[i + w] * v;
                float* row = rows[k].data();
                for (int x = 0; x < width; ++x) row[x] = narrow[cell[x]] * (1 - part[x]) + narrow[cell[x] + 1] * part[x];
            }
            const float *baseA = rows[0].data(), *baseB = rows[1].data(), *shadeA = rows[2].data(), *shadeB = rows[3].data(),
                    *backs = rows[4].data(), *blueA = rows[5].data(), *blueB = rows[6].data();
            float* levels = &logLuma[static_cast<size_t>(y) * width];
            float* gain = gains.data();
            for (int x = 0; x < width; ++x) {
                const float level = levels[x], seen = std::max(kFloor, level);
                const float base = baseA[x] * seen + baseB[x];
                const float shade = std::max(base, shadeA[x] * base + shadeB[x]);
                const float sky = smooth(-1.0f, 1.0f, base);
                const float back = backs[x], own = skyEv(base);
                float ev = own + kSilhouette * smooth(1.0f, 2.5f, back - base) * std::min(0.0f, skyEv(back) - own)
                        + kCloudContrast * sky * std::max(-0.5f, std::min(0.5f, level - base));
                const float room = doorway * (1.0f - smooth(kRoomFull, kRoomStart, shade));
                ev += room * (kRoomEv * std::max(0.0f, std::min(1.0f, (base + 12.0f) / 3.0f))
                        - kRoomSoft * std::max(-3.0f, std::min(3.0f, seen - base)));
                ev -= kBlueSkyEv * std::max(0.0f, std::min(1.0f, blueA[x] * base + blueB[x])) * smooth(-3.5f, -2.0f, base);
                const float lift = std::max(0.0f, std::min(1.0f, (base - black) / 3.0f));
                ev += kShadeMaxEv * (1.0f - quickExp(-kShadeSlope * softPositive(kShadeStart - shade) / kShadeMaxEv)) * lift;
                ev += kDeepMaxEv * (1.0f - quickExp(-kDeepSlope * softPositive(kDeepStart - shade) / kDeepMaxEv)) * lift;
                ev *= daylight;
                gain[x] = quickExp2(ev);
                levels[x] = level + ev;
            }
            float* colours = &rgb[static_cast<size_t>(y) * width * 3];
            for (int x = 0; x < width; ++x) for (int c = 0; c < 3; ++c) colours[x * 3 + c] *= gain[x];
        }
    });
    removeSkyFringe(rgb, logLuma, blueSky, w, scale, width, height, daylight, numThreads);
}

} // namespace ultraraw
