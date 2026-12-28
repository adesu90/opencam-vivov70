#pragma once

#include <cstdint>

namespace ultraraw {

/**
 * Vivid look on a finished Sony rendering (ARGB8888, in place). Shadows are lifted less at high ISO.
 * daylight is the value the photo was rendered with, see daylightStrength().
 * skinMask (skinW x skinH, 0..255, covering the whole image) marks human skin; may be null.
 * It is ignored when too little of the photo is skin.
 */
void applyVividLook(uint32_t* argb, int width, int height, int iso, bool darkScene, float daylight,
        const uint8_t* skinMask, int skinW, int skinH, int numThreads);

} // namespace ultraraw
