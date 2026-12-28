#pragma once

#include <cstdint>
#include <vector>

namespace ultraraw {

/**
 * Maths around the low-resolution NAFNet pass (1/4.2 of the photo). The network cleans everything coarser than
 * about 4 px; the finer band is only reduced, so natural grain stays and real detail is kept.
 * Low-resolution images are planar RGB (all red, all green, all blue), 0..255.
 */
struct DenoiseTuning {
    float fineKeep, textureFineKeep; // share of the finest luma band that is kept on flat surfaces / on edges and texture
    float textureLumaMix;            // share of the network's luma used on edges and texture
    float textureLo, textureHi;      // relative gradient where texture starts / counts fully
};
constexpr DenoiseTuning kDenoiseNormal{0.50f, 0.90f, 0.40f, 10.0f, 24.0f};
/** Dark-scene bursts, where the finest band is mostly noise. */
constexpr DenoiseTuning kDenoiseDark{0.20f, 0.75f, 0.40f, 10.0f, 24.0f};
/** Dim scenes with the longer exposure: cleaner input, so faint lettering is left alone. */
constexpr DenoiseTuning kDenoiseLongerExposure{0.50f, 1.00f, 0.20f, 6.0f, 16.0f};

/** Area average of an ARGB image, w x h. */
std::vector<float> shrinkImage(const uint32_t* argb, int width, int height, int w, int h, int numThreads);

/**
 * Writes the denoised photo back into argb.
 * low: input of the network. clean: its output for low; overwritten.
 * keepColour: stop the network from bleeding the colour of one surface into another.
 */
void applyDenoised(uint32_t* argb, int width, int height, int w, int h, const std::vector<float>& low,
        std::vector<float>& clean, const DenoiseTuning& tuning, bool keepColour, int numThreads);

/**
 * The part of the network's colour change that is not noise removal. Removing noise changes single pixels but
 * hardly the mean colour of a surface, so the mean change over neighbours of the same brightness and colour is
 * only allowed up to a limit; the excess is returned.
 */
std::vector<float> colourBleed(const std::vector<float>& low, const std::vector<float>& clean, int w, int h, int numThreads);

} // namespace ultraraw
