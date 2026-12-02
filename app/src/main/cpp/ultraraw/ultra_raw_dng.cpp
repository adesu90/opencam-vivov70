#include "ultra_raw_types.h"

#include <android/log.h>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#define LOG_TAG "UltraRawDng"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace ultraraw {

namespace {

// TIFF data types
constexpr uint16_t TYPE_BYTE      = 1;
constexpr uint16_t TYPE_ASCII     = 2;
constexpr uint16_t TYPE_SHORT     = 3;
constexpr uint16_t TYPE_LONG      = 4;
constexpr uint16_t TYPE_RATIONAL  = 5;
constexpr uint16_t TYPE_SRATIONAL = 10;

struct TiffEntry {
    uint16_t tag;
    uint16_t type;
    uint32_t count;
    std::vector<uint8_t> data; // raw little-endian payload
};

inline void appendU16(std::vector<uint8_t>& buf, uint16_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
}

inline void appendU32(std::vector<uint8_t>& buf, uint32_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
}

inline void appendI32(std::vector<uint8_t>& buf, int32_t v) {
    appendU32(buf, static_cast<uint32_t>(v));
}

inline void writeU32At(std::vector<uint8_t>& buf, size_t offset, uint32_t v) {
    buf[offset + 0] = static_cast<uint8_t>(v & 0xFF);
    buf[offset + 1] = static_cast<uint8_t>((v >> 8) & 0xFF);
    buf[offset + 2] = static_cast<uint8_t>((v >> 16) & 0xFF);
    buf[offset + 3] = static_cast<uint8_t>((v >> 24) & 0xFF);
}

TiffEntry makeShort(uint16_t tag, uint16_t v) {
    TiffEntry e{tag, TYPE_SHORT, 1, {}};
    appendU16(e.data, v);
    return e;
}

TiffEntry makeShorts(uint16_t tag, const std::vector<uint16_t>& vals) {
    TiffEntry e{tag, TYPE_SHORT, static_cast<uint32_t>(vals.size()), {}};
    for (uint16_t v : vals) appendU16(e.data, v);
    return e;
}

TiffEntry makeLong(uint16_t tag, uint32_t v) {
    TiffEntry e{tag, TYPE_LONG, 1, {}};
    appendU32(e.data, v);
    return e;
}

TiffEntry makeLongs(uint16_t tag, const std::vector<uint32_t>& vals) {
    TiffEntry e{tag, TYPE_LONG, static_cast<uint32_t>(vals.size()), {}};
    for (uint32_t v : vals) appendU32(e.data, v);
    return e;
}

TiffEntry makeBytes(uint16_t tag, const std::vector<uint8_t>& vals) {
    TiffEntry e{tag, TYPE_BYTE, static_cast<uint32_t>(vals.size()), vals};
    return e;
}

TiffEntry makeAscii(uint16_t tag, const std::string& s) {
    TiffEntry e{tag, TYPE_ASCII, static_cast<uint32_t>(s.size() + 1), {}};
    e.data.assign(s.begin(), s.end());
    e.data.push_back(0);
    return e;
}

TiffEntry makeRational(uint16_t tag, uint32_t num, uint32_t den) {
    TiffEntry e{tag, TYPE_RATIONAL, 1, {}};
    appendU32(e.data, num);
    appendU32(e.data, den);
    return e;
}

TiffEntry makeRationals(uint16_t tag, const std::vector<std::pair<uint32_t, uint32_t>>& vals) {
    TiffEntry e{tag, TYPE_RATIONAL, static_cast<uint32_t>(vals.size()), {}};
    for (const auto& p : vals) {
        appendU32(e.data, p.first);
        appendU32(e.data, p.second);
    }
    return e;
}

TiffEntry makeSRational(uint16_t tag, int32_t num, int32_t den) {
    TiffEntry e{tag, TYPE_SRATIONAL, 1, {}};
    appendI32(e.data, num);
    appendI32(e.data, den);
    return e;
}

TiffEntry makeSRationals(uint16_t tag, const std::vector<std::pair<int32_t, int32_t>>& vals) {
    TiffEntry e{tag, TYPE_SRATIONAL, static_cast<uint32_t>(vals.size()), {}};
    for (const auto& p : vals) {
        appendI32(e.data, p.first);
        appendI32(e.data, p.second);
    }
    return e;
}

uint16_t degreesToTiffOrientation(int deg) {
    int norm = ((deg % 360) + 360) % 360;
    switch (norm) {
        case 90:  return 6; // Rotate 90 CW
        case 180: return 3; // Rotate 180
        case 270: return 8; // Rotate 270 CW
        default:  return 1; // Normal
    }
}

// Serialize a sorted list of TIFF entries at current end of `out`, returning the IFD offset.
// Also returns the file offset of any tag whose 4-byte value field should be patched later.
uint32_t writeIfd(std::vector<uint8_t>& out, std::vector<TiffEntry>& entries,
                  uint16_t patchTag = 0, size_t* outPatchFieldOffset = nullptr) {
    // TIFF spec mandates entries sorted by ascending tag ID
    std::sort(entries.begin(), entries.end(),
              [](const TiffEntry& a, const TiffEntry& b) { return a.tag < b.tag; });

    // Pad to 4-byte alignment
    while ((out.size() & 3u) != 0u) out.push_back(0);
    const uint32_t ifdOffset = static_cast<uint32_t>(out.size());

    appendU16(out, static_cast<uint16_t>(entries.size()));
    std::vector<size_t> offsetLocations(entries.size(), 0);
    for (size_t i = 0; i < entries.size(); ++i) {
        const TiffEntry& e = entries[i];
        appendU16(out, e.tag);
        appendU16(out, e.type);
        appendU32(out, e.count);
        const size_t valFieldOffset = out.size();
        if (patchTag != 0 && e.tag == patchTag && outPatchFieldOffset != nullptr) {
            *outPatchFieldOffset = valFieldOffset;
        }
        if (e.data.size() <= 4) {
            for (uint8_t b : e.data) out.push_back(b);
            for (size_t pad = e.data.size(); pad < 4; ++pad) out.push_back(0);
        } else {
            offsetLocations[i] = valFieldOffset;
            appendU32(out, 0); // placeholder for external payload offset
        }
    }
    appendU32(out, 0); // next IFD = 0

    // Append external payloads and patch their offsets
    for (size_t i = 0; i < entries.size(); ++i) {
        if (entries[i].data.size() > 4) {
            while ((out.size() & 1u) != 0u) out.push_back(0);
            const uint32_t payloadOffset = static_cast<uint32_t>(out.size());
            writeU32At(out, offsetLocations[i], payloadOffset);
            out.insert(out.end(), entries[i].data.begin(), entries[i].data.end());
        }
    }
    return ifdOffset;
}

} // namespace

bool writeLinearDng16(
        const char* outputPath,
        const std::vector<float>& rgbLinear,
        const UltraRawMetadata& meta,
        int orientationDegrees,
        const char* make,
        const char* model,
        const char* dateTimeOriginal,
        float focalLengthMm,
        float fNumber) {
    if (!outputPath || outputPath[0] == '\0' || meta.width <= 0 || meta.height <= 0) {
        return false;
    }
    const int W = meta.width;
    const int H = meta.height;
    const size_t N = static_cast<size_t>(W) * static_cast<size_t>(H);
    if (rgbLinear.size() < N * 3) {
        LOGE("writeLinearDng16: rgbLinear size mismatch (%zu < %zu)", rgbLinear.size(), N * 3);
        return false;
    }

    // 1. Convert camera-linear RGB -> white-balanced linear sRGB with +2.0 EV HDR headroom
    //    (scale = 0.25 so linear values [0.0 .. 4.0] map into uint16 [0 .. 65535] without clipping,
    //     paired with DNG BaselineExposure = +2.0 EV so Lightroom/ACR renders at exact 0 EV).
    const float postBoost = std::max(0.5f, std::min(8.0f, meta.postRawSensitivityBoost));
    const float hdrScale = 0.25f * postBoost * 65535.0f;
    const float* ccm = meta.sensorToSrgb;
    const int numThreads = clampNumThreads(meta.numThreads);

    std::vector<uint16_t> pixels16(N * 3);
    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                const size_t idx = (row + x) * 3;
                const float cr = rgbLinear[idx + 0];
                const float cg = rgbLinear[idx + 1];
                const float cb = rgbLinear[idx + 2];
                float sr = ccm[0] * cr + ccm[1] * cg + ccm[2] * cb;
                float sg = ccm[3] * cr + ccm[4] * cg + ccm[5] * cb;
                float sb = ccm[6] * cr + ccm[7] * cg + ccm[8] * cb;
                if (sr < 0.0f) sr = 0.0f;
                if (sg < 0.0f) sg = 0.0f;
                if (sb < 0.0f) sb = 0.0f;
                const int ir = static_cast<int>(sr * hdrScale + 0.5f);
                const int ig = static_cast<int>(sg * hdrScale + 0.5f);
                const int ib = static_cast<int>(sb * hdrScale + 0.5f);
                pixels16[idx + 0] = static_cast<uint16_t>(ir > 65535 ? 65535 : ir);
                pixels16[idx + 1] = static_cast<uint16_t>(ig > 65535 ? 65535 : ig);
                pixels16[idx + 2] = static_cast<uint16_t>(ib > 65535 ? 65535 : ib);
            }
        }
    });

    // 2. Build TIFF/EP + DNG 1.4 header & IFDs in memory
    std::vector<uint8_t> header;
    header.reserve(4096);
    // Little-endian TIFF header: "II", 42, IFD0 offset (8)
    header.push_back('I');
    header.push_back('I');
    appendU16(header, 42);
    appendU32(header, 8);

    const std::string makeStr = (make && make[0]) ? make : "vivo";
    const std::string modelStr = (model && model[0]) ? model : "V2538";
    const std::string uniqueModel = makeStr + " " + modelStr;
    const std::string dtStr = (dateTimeOriginal && dateTimeOriginal[0])
            ? dateTimeOriginal : "2026:01:01 00:00:00";

    // Build EXIF Sub-IFD entries first (written after IFD0)
    std::vector<TiffEntry> exifEntries;
    if (meta.exposureTimeNs > 0) {
        const uint32_t expUs = static_cast<uint32_t>(std::max<int64_t>(1, meta.exposureTimeNs / 1000LL));
        exifEntries.push_back(makeRational(33434, expUs, 1000000u)); // ExposureTime
    }
    if (fNumber > 0.0f) {
        exifEntries.push_back(makeRational(33437, static_cast<uint32_t>(std::lround(fNumber * 100.0f)), 100u));
    }
    if (meta.iso > 0) {
        exifEntries.push_back(makeShort(34855, static_cast<uint16_t>(std::min(65535, meta.iso)))); // ISOSpeedRatings
    }
    exifEntries.push_back(makeAscii(36867, dtStr)); // DateTimeOriginal
    exifEntries.push_back(makeAscii(36868, dtStr)); // DateTimeDigitized
    if (focalLengthMm > 0.0f) {
        exifEntries.push_back(makeRational(37386, static_cast<uint32_t>(std::lround(focalLengthMm * 100.0f)), 100u));
    }

    // DNG ColorMatrix1: XYZ(D50) -> Linear sRGB (Bradford-adapted standard matrix, scaled x10000)
    // So any DNG raw developer knows the stored 16-bit RGB is already linear sRGB (D65).
    const std::vector<std::pair<int32_t, int32_t>> xyzD50ToSrgb = {
        { 31339, 10000}, {-16169, 10000}, { -4906, 10000},
        { -9788, 10000}, { 19161, 10000}, {   335, 10000},
        {   719, 10000}, { -2289, 10000}, { 14052, 10000}
    };

    const uint32_t stripByteCount = static_cast<uint32_t>(N * 6u);
    std::vector<TiffEntry> ifd0;
    ifd0.push_back(makeLong(254, 0));                                   // NewSubfileType: full-res
    ifd0.push_back(makeLong(256, static_cast<uint32_t>(W)));            // ImageWidth
    ifd0.push_back(makeLong(257, static_cast<uint32_t>(H)));            // ImageLength
    ifd0.push_back(makeShorts(258, {16, 16, 16}));                      // BitsPerSample
    ifd0.push_back(makeShort(259, 1));                                  // Compression: None
    ifd0.push_back(makeShort(262, 34892));                              // PhotometricInterpretation: LinearRaw
    ifd0.push_back(makeAscii(271, makeStr));                            // Make
    ifd0.push_back(makeAscii(272, modelStr));                           // Model
    ifd0.push_back(makeLong(273, 0));                                   // StripOffsets (patched)
    ifd0.push_back(makeShort(274, degreesToTiffOrientation(orientationDegrees))); // Orientation
    ifd0.push_back(makeShort(277, 3));                                  // SamplesPerPixel
    ifd0.push_back(makeLong(278, static_cast<uint32_t>(H)));            // RowsPerStrip
    ifd0.push_back(makeLong(279, stripByteCount));                      // StripByteCounts
    ifd0.push_back(makeShort(284, 1));                                  // PlanarConfiguration: Chunky
    ifd0.push_back(makeAscii(305, "OpenCam Vivo V70 Ultra RAW 16-bit"));// Software
    ifd0.push_back(makeAscii(306, dtStr));                              // DateTime
    ifd0.push_back(makeLong(34665, 0));                                 // ExifIFDPointer (patched)
    ifd0.push_back(makeBytes(50706, {1, 4, 0, 0}));                     // DNGVersion 1.4.0.0
    ifd0.push_back(makeBytes(50707, {1, 4, 0, 0}));                     // DNGBackwardVersion 1.4.0.0
    ifd0.push_back(makeAscii(50708, uniqueModel));                      // UniqueCameraModel
    ifd0.push_back(makeShorts(50714, {0, 0, 0}));                       // BlackLevel
    ifd0.push_back(makeLongs(50717, {65535, 65535, 65535}));            // WhiteLevel
    ifd0.push_back(makeSRationals(50721, xyzD50ToSrgb));                // ColorMatrix1
    ifd0.push_back(makeRationals(50728, {{1, 1}, {1, 1}, {1, 1}}));     // AsShotNeutral (WB applied)
    ifd0.push_back(makeSRational(50730, 200, 100));                     // BaselineExposure = +2.0 EV
    ifd0.push_back(makeShort(50778, 21));                               // CalibrationIlluminant1 = D65

    size_t stripOffsetField = 0;
    size_t exifPtrField = 0;
    writeIfd(header, ifd0, 273, &stripOffsetField);

    // Find ExifIFDPointer (34665) in IFD0 so we can patch it after writing EXIF Sub-IFD
    // IFD0 starts at offset 8; count is 2 bytes; each entry is 12 bytes
    const uint16_t ifd0Count = static_cast<uint16_t>(header[8] | (header[9] << 8));
    for (uint16_t i = 0; i < ifd0Count; ++i) {
        const size_t pos = 10 + static_cast<size_t>(i) * 12;
        const uint16_t tag = static_cast<uint16_t>(header[pos] | (header[pos + 1] << 8));
        if (tag == 34665) {
            exifPtrField = pos + 8;
            break;
        }
    }

    const uint32_t exifIfdOffset = writeIfd(header, exifEntries);
    if (exifPtrField != 0) {
        writeU32At(header, exifPtrField, exifIfdOffset);
    }

    // Pad pixel strip to 16-byte alignment and patch StripOffsets
    while ((header.size() & 15u) != 0u) header.push_back(0);
    const uint32_t pixelDataOffset = static_cast<uint32_t>(header.size());
    if (stripOffsetField != 0) {
        writeU32At(header, stripOffsetField, pixelDataOffset);
    }

    // 3. Write header + 16-bit RGB payload to disk
    FILE* fp = std::fopen(outputPath, "wb");
    if (!fp) {
        LOGE("writeLinearDng16: failed to open %s for writing", outputPath);
        return false;
    }
    const bool okHeader = (std::fwrite(header.data(), 1, header.size(), fp) == header.size());
    const bool okPixels = okHeader
            && (std::fwrite(pixels16.data(), sizeof(uint16_t), pixels16.size(), fp) == pixels16.size());
    const bool okClose = (std::fclose(fp) == 0);
    if (!okPixels || !okClose) {
        LOGE("writeLinearDng16: write failed for %s", outputPath);
        return false;
    }
    LOGI("writeLinearDng16: saved %dx%d 16-bit Linear DNG (%zu bytes) -> %s",
            W, H, header.size() + pixels16.size() * sizeof(uint16_t), outputPath);
    return true;
}

} // namespace ultraraw
