#include "ultra_raw_denoise.h"
#include "ultra_raw_types.h"

#include <algorithm>
#include <cmath>

namespace ultraraw {
namespace {

constexpr float kLumaMix = 0.70f, kChromaMix = 0.90f;
constexpr float kBleedLimit = 6.0f;
// Squared differences at which a neighbour no longer counts as the same surface (sigma 8 / 14).
constexpr float kSameLuma = 6.0f * 8.0f * 8.0f, kSameColour = 6.0f * 14.0f * 14.0f;

inline int clampTo(int v, int size) { return std::max(0, std::min(size - 1, v)); }

inline float lumaOf(float r, float g, float b) { return 0.299f * r + 0.587f * g + 0.114f * b; }

/** Indices of the 5x5 pixels around (x, y), step apart, clamped to the image. Call for x = 0, 1, 2, ... of a row. */
inline void neighbours(int* at, int x, int y, int w, int h, int step) {
    if (x > 2 * step && x < w - 2 * step) { // still inside: everything moves by one
        for (int n = 0; n < 25; ++n) ++at[n];
        return;
    }
    int n = 0;
    for (int j = -2; j <= 2; ++j) for (int i = -2; i <= 2; ++i) at[n++] = clampTo(y + j * step, h) * w + clampTo(x + i * step, w);
}

/**
 * 0 on flat surfaces .. 1 on edges and dense detail. Measured on the denoised image, so noise does not count as
 * texture: gradient relative to brightness, averaged over 5x5.
 */
std::vector<float> textureOf(const std::vector<float>& rgb, int w, int h, const DenoiseTuning& tuning, int threads) {
    const size_t n = static_cast<size_t>(w) * h;
    std::vector<float> luma(n), grad(n), out(n);
    for (size_t i = 0; i < n; ++i) luma[i] = lumaOf(rgb[i], rgb[n + i], rgb[2 * n + i]);
    parallelFor(0, h, threads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float* row = &luma[static_cast<size_t>(y) * w];
            const float* up = &luma[static_cast<size_t>(clampTo(y - 1, h)) * w];
            const float* down = &luma[static_cast<size_t>(clampTo(y + 1, h)) * w];
            for (int x = 0; x < w; ++x) {
                const float gx = std::fabs(row[std::min(w - 1, x + 1)] - row[std::max(0, x - 1)]), gy = std::fabs(down[x] - up[x]);
                grad[static_cast<size_t>(y) * w + x] = std::max(gx, gy) * 128.0f / std::max(24.0f, row[x]);
            }
        }
    });
    parallelFor(0, h, threads, [&](int y0, int y1) {
        int at[25];
        for (int y = y0; y < y1; ++y) for (int x = 0; x < w; ++x) {
            neighbours(at, x, y, w, h, 1);
            float sum = 0.0f;
            for (const int q : at) sum += grad[q];
            out[static_cast<size_t>(y) * w + x] = std::max(0.0f, std::min(1.0f,
                    (sum / 25.0f - tuning.textureLo) / (tuning.textureHi - tuning.textureLo)));
        }
    });
    return out;
}

} // namespace

std::vector<float> shrinkImage(const uint32_t* argb, int width, int height, int w, int h, int numThreads) {
    const size_t plane = static_cast<size_t>(w) * h;
    std::vector<float> out(3 * plane);
    const double stepX = static_cast<double>(width) / w, stepY = static_cast<double>(height) / h;
    parallelFor(0, h, numThreads, [&](int y0, int y1) {
        std::vector<float> row(3 * static_cast<size_t>(width)); // the source rows under this one, averaged
        for (int y = y0; y < y1; ++y) {
            std::fill(row.begin(), row.end(), 0.0f);
            const double top = y * stepY, bottom = std::min<double>(height, top + stepY);
            for (int sy = static_cast<int>(top); sy < bottom; ++sy) {
                const float part = static_cast<float>((std::min<double>(bottom, sy + 1) - std::max<double>(top, sy)) / (bottom - top));
                const uint32_t* from = argb + static_cast<size_t>(sy) * width;
                for (int x = 0; x < width; ++x) {
                    const uint32_t p = from[x];
                    row[3 * x] += part * static_cast<int>(p >> 16 & 0xFF);
                    row[3 * x + 1] += part * static_cast<int>(p >> 8 & 0xFF);
                    row[3 * x + 2] += part * static_cast<int>(p & 0xFF);
                }
            }
            for (int x = 0; x < w; ++x) {
                const double left = x * stepX, right = std::min<double>(width, left + stepX);
                float sum[3] = {0.0f, 0.0f, 0.0f};
                for (int sx = static_cast<int>(left); sx < right; ++sx) {
                    const float part = static_cast<float>((std::min<double>(right, sx + 1) - std::max<double>(left, sx)) / (right - left));
                    for (int c = 0; c < 3; ++c) sum[c] += part * row[3 * sx + c];
                }
                for (int c = 0; c < 3; ++c) out[c * plane + static_cast<size_t>(y) * w + x] = sum[c];
            }
        }
    });
    return out;
}

void applyDenoised(uint32_t* argb, int width, int height, int w, int h, const std::vector<float>& low,
        std::vector<float>& clean, const DenoiseTuning& tuning, bool keepColour, int numThreads) {
    const size_t n = static_cast<size_t>(w) * h;
    const std::vector<float> texture = textureOf(clean, w, h, tuning, numThreads);
    const std::vector<float> bleed = keepColour ? colourBleed(low, clean, w, h, numThreads) : std::vector<float>();
    // Per pixel: low (3), change (3), texture; side by side because they are read together
    std::vector<float> cell(n * 7);
    for (size_t i = 0; i < n; ++i) {
        const float d[3] = {clean[i] - low[i], clean[n + i] - low[n + i], clean[2 * n + i] - low[2 * n + i]};
        const float dY = lumaOf(d[0], d[1], d[2]);
        const float l = (kLumaMix + (tuning.textureLumaMix - kLumaMix) * texture[i]) * dY;
        for (int c = 0; c < 3; ++c) {
            cell[i * 7 + c] = low[c * n + i];
            cell[i * 7 + 3 + c] = l + kChromaMix * (d[c] - dY) - (keepColour ? kChromaMix * bleed[c * n + i] : 0.0f);
        }
        cell[i * 7 + 6] = texture[i];
    }
    const float stepX = static_cast<float>(w) / width, stepY = static_cast<float>(h) / height;
    parallelFor(0, height, numThreads, [&](int begin, int end) {
        std::vector<float> line(static_cast<size_t>(w) * 7);
        for (int y = begin; y < end; ++y) {
            const float sy = std::max(0.0f, std::min(h - 1.0f, (y + 0.5f) * stepY - 0.5f));
            const int y0 = static_cast<int>(sy), y1 = std::min(h - 1, y0 + 1);
            const float fy = sy - y0;
            const float* top = &cell[static_cast<size_t>(y0) * w * 7];
            const float* bottom = &cell[static_cast<size_t>(y1) * w * 7];
            for (int i = 0; i < w * 7; ++i) line[i] = top[i] * (1.0f - fy) + bottom[i] * fy;
            uint32_t* row = argb + static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const float sx = std::max(0.0f, std::min(w - 1.0f, (x + 0.5f) * stepX - 0.5f));
                const int x0 = static_cast<int>(sx), x1 = std::min(w - 1, x0 + 1);
                const float fx = sx - x0;
                float m[7];
                for (int k = 0; k < 7; ++k) m[k] = line[x0 * 7 + k] * (1.0f - fx) + line[x1 * 7 + k] * fx;
                const uint32_t p = row[x];
                const float v[3] = {static_cast<float>(p >> 16 & 0xFF), static_cast<float>(p >> 8 & 0xFF), static_cast<float>(p & 0xFF)};
                const float fine[3] = {v[0] - m[0], v[1] - m[1], v[2] - m[2]};
                const float fineLuma = lumaOf(fine[0], fine[1], fine[2]);
                const float keep = (tuning.fineKeep + (tuning.textureFineKeep - tuning.fineKeep) * m[6] - 1.0f) * fineLuma;
                uint32_t result = p & 0xFF000000u;
                for (int c = 0; c < 3; ++c) {
                    const float t = v[c] + m[3 + c] + keep - kChromaMix * (fine[c] - fineLuma);
                    result |= static_cast<uint32_t>(std::max(0.0f, std::min(255.0f, t)) + 0.5f) << (16 - 8 * c);
                }
                row[x] = result;
            }
        }
    });
}

std::vector<float> colourBleed(const std::vector<float>& low, const std::vector<float>& clean, int w, int h, int numThreads) {
    const size_t n = static_cast<size_t>(w) * h;
    std::vector<float> bleed(3 * n, 0.0f);
    // per pixel: cleaned luma and smoothed colour, then the network's colour change
    std::vector<float> px(n * 7);
    parallelFor(0, h, numThreads, [&](int y0, int y1) {
        int at[25];
        for (int y = y0; y < y1; ++y) for (int x = 0; x < w; ++x) {
            neighbours(at, x, y, w, h, 1);
            float sum[3] = {0.0f, 0.0f, 0.0f};
            for (const int q : at) for (int c = 0; c < 3; ++c) sum[c] += low[c * n + q];
            const float l = lumaOf(sum[0], sum[1], sum[2]);
            const size_t i = static_cast<size_t>(y) * w + x;
            float* o = &px[i * 7];
            o[0] = lumaOf(clean[i], clean[n + i], clean[2 * n + i]);
            const float change = o[0] - lumaOf(low[i], low[n + i], low[2 * n + i]);
            for (int c = 0; c < 3; ++c) {
                o[1 + c] = (sum[c] - l) / 25.0f;
                o[4 + c] = clean[c * n + i] - low[c * n + i] - change;
            }
        }
    });
    parallelFor(0, h, numThreads, [&](int y0, int y1) {
        int at[25];
        for (int y = y0; y < y1; ++y) for (int x = 0; x < w; ++x) {
            neighbours(at, x, y, w, h, 2);
            const size_t i = static_cast<size_t>(y) * w + x;
            const float* o = &px[i * 7];
            float r = 0.0f, g = 0.0f, b = 0.0f, sum = 0.0f;
            for (const int k : at) {
                const float* q = &px[static_cast<size_t>(k) * 7];
                const float ey = q[0] - o[0], er = q[1] - o[1], eg = q[2] - o[2], eb = q[3] - o[3];
                const float v = std::max(0.0f, 1.0f - ey * ey / kSameLuma - (er * er + eg * eg + eb * eb) / kSameColour);
                const float weight = v * v;
                r += weight * q[4];
                g += weight * q[5];
                b += weight * q[6];
                sum += weight;
            }
            // few similar neighbours: rather grain than a surface, so trust the network
            const float scale = std::min(1.0f, sum / 25.0f / 0.3f) / sum;
            const float size = scale * std::sqrt(r * r + g * g + b * b);
            if (size <= kBleedLimit) continue;
            const float excess = scale * (1.0f - kBleedLimit / size);
            bleed[i] = r * excess;
            bleed[n + i] = g * excess;
            bleed[2 * n + i] = b * excess;
        }
    });
    return bleed;
}

} // namespace ultraraw
