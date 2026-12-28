#pragma once

#include "ultra_raw_types.h"

#include <vector>

namespace ultraraw {

/** 1 in open shade or sun, 0 in rooms (which must stay exactly as they are), from the light in the merged photo. */
float daylightStrength(const std::vector<float>& rgbLinear, const UltraRawMetadata& meta);

/** 1 in a room by day that looks out through a door or window, 0 in every other room and outdoors. */
float doorwayStrength(const std::vector<float>& rgbLinear, const UltraRawMetadata& meta);

/** The same question as daylightStrength() before merging, from the raw reference frame. Never true for a room. */
bool isDaylightRaw(const std::vector<uint16_t>& raw, const UltraRawMetadata& meta);

/**
 * Daylight with a bright sky: brings the clouds back and opens broad shade. Whole regions are moved in exposure
 * and nothing is smoothed, so texture stays. Also takes the blue rim off thin dark things in front of the sky.
 * With doorway the dark room is opened a little as well. logLuma is log2 of the luma of rgb and is kept in step.
 */
void balanceDaylight(std::vector<float>& rgb, std::vector<float>& logLuma, int width, int height,
        float daylight, float doorway, int numThreads);

// Helpers defined in ultra_raw_tone.cpp.
void minMaxFilter(std::vector<float>& img, int w, int h, int r, bool isMax, int numThreads);
std::vector<float> boxMean(const std::vector<float>& src, int w, int h, int radius, int threads);

} // namespace ultraraw
