#include "ultra_raw_types.h"

#include <algorithm>
#include <cmath>
#include <vector>

namespace ultraraw {
namespace {

// With a cool screen next to a warm lamp the camera's white balance follows the screen, and everything the lamp
// lights turns deep yellow. The lamp is looked for on the line that greys follow on this sensor, drawn between two
// white balances the camera itself picked: log gains (R, B) under a cool screen and under the lamp alone.
const float kCool[2] = {std::log(1.92f), std::log(1.59f)}, kLamp[2] = {std::log(1.55f), std::log(2.79f)};
constexpr float kMaxOffLine = 0.12f;             // how far from the line still counts as grey
constexpr float kShareNone = 0.12f, kShareFull = 0.24f; // share of the frame lit by the lamp
constexpr float kDimFull = 0.030f, kDimNone = 0.050f;   // median green: never in lit places
constexpr float kShift = 0.5f;                   // half way to the lamp; more turns the frame purple
constexpr float kBlackCut = 0.9f, kMaxBlack = 0.006f;   // stray light under the shadows

float ramp(float a, float b, float x) {
    const float t = std::max(0.0f, std::min(1.0f, (x - a) / (b - a)));
    return t * t * (3.0f - 2.0f * t);
}

float percentile(std::vector<float>& v, double p) {
    auto it = v.begin() + static_cast<std::ptrdiff_t>(p * (v.size() - 1));
    std::nth_element(v.begin(), it, v.end());
    return *it;
}

/** Averages of cell x cell blocks, one plane per channel. */
void blockMeans(const std::vector<float>& rgb, int W, int w, int h, int cell, int threads, std::vector<float> out[3]) {
    for (int c = 0; c < 3; ++c) out[c].assign(static_cast<size_t>(w) * h, 0.0f);
    parallelFor(0, h, threads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) for (int x = 0; x < w; ++x) {
            float sum[3] = {0, 0, 0};
            for (int j = y * cell; j < (y + 1) * cell; ++j) {
                const float* p = &rgb[(static_cast<size_t>(j) * W + static_cast<size_t>(x) * cell) * 3];
                for (int i = 0; i < cell; ++i, p += 3) for (int c = 0; c < 3; ++c) sum[c] += p[c];
            }
            for (int c = 0; c < 3; ++c) out[c][static_cast<size_t>(y) * w + x] = sum[c] / (cell * cell);
        }
    });
}

} // namespace

float balanceMixedLight(std::vector<float>& rgb, const UltraRawMetadata& meta) {
    const int W = meta.width, H = meta.height, threads = clampNumThreads(meta.numThreads);
    const int fine = std::max(1, std::max(W, H) / 1024), coarse = fine * 16;
    if (std::min(W, H) < coarse) return 0.0f;

    std::vector<float> cells[3];
    blockMeans(rgb, W, W / coarse, H / coarse, coarse, threads, cells);
    std::vector<float> greens(cells[1]);
    const float median = percentile(greens, 0.5);
    const float dim = 1.0f - ramp(kDimFull, kDimNone, median);
    if (dim <= 0.0f) return 0.0f;

    const float dr = kLamp[0] - kCool[0], db = kLamp[1] - kCool[1], length2 = dr * dr + db * db;
    const float gAvg = std::max(1e-4f, 0.5f * (meta.wbGains[1] + meta.wbGains[2]));
    const float wbR = std::log(std::max(1e-3f, meta.wbGains[0] / gAvg)), wbB = std::log(std::max(1e-3f, meta.wbGains[3] / gAvg));
    const float camera = ((wbR - kCool[0]) * dr + (wbB - kCool[1]) * db) / length2;
    std::vector<float> lamp;
    size_t lit = 0;
    for (size_t i = 0; i < cells[1].size(); ++i) {
        const float r = cells[0][i], g = cells[1][i], b = cells[2][i];
        if (std::min(r, std::min(g, b)) <= 0.0f || g <= std::max(1e-4f, 0.3f * median)) continue;
        ++lit;
        // the white balance that would make this block grey, as a position along and a distance from the line
        const float gr = std::log(g / r) + wbR - kCool[0], gb = std::log(g / b) + wbB - kCool[1];
        const float along = (gr * dr + gb * db) / length2, off = (gb * dr - gr * db) / std::sqrt(length2);
        if (std::fabs(off) < kMaxOffLine && along > camera + 0.15f && along < 1.4f) lamp.push_back(along);
    }
    if (lamp.empty()) return 0.0f;
    const float strength = dim * ramp(kShareNone, kShareFull, static_cast<float>(lamp.size()) / lit);
    if (strength <= 0.0f) return 0.0f;

    const float shift = kShift * strength * (percentile(lamp, 0.5) - camera);
    const float gain[3] = {std::exp(shift * dr), 1.0f, std::exp(shift * db)};
    blockMeans(rgb, W, W / fine, H / fine, fine, threads, cells);
    float black[3];
    for (int c = 0; c < 3; ++c) black[c] = strength * std::min(kMaxBlack, kBlackCut * std::max(0.0f, percentile(cells[c], 0.005)));
    parallelFor(0, H, threads, [&](int y0, int y1) {
        for (size_t i = static_cast<size_t>(y0) * W; i < static_cast<size_t>(y1) * W; ++i)
            for (int c = 0; c < 3; ++c) rgb[i * 3 + c] = std::max(0.0f, rgb[i * 3 + c] - black[c]) * gain[c];
    });
    return strength;
}

} // namespace ultraraw
