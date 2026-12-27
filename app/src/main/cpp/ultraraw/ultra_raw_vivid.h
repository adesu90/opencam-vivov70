#pragma once

#include <cstdint>

namespace ultraraw {

/** Vivid look on a finished Sony rendering (ARGB8888, in place). Shadows are lifted less at high ISO. */
void applyVividLook(uint32_t* argb, int width, int height, int iso, bool darkScene, int numThreads);

} // namespace ultraraw
