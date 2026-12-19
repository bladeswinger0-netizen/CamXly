#pragma once
#include <cstdint>

namespace e70 {

struct Params {
    int w, h;            // full sensor frame size in pixels
    int rowStride;       // row stride in uint16 elements
    int cfa;             // 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR
    int black[4];        // black level per position: TL, TR, BL, BR
    int white;           // white level
    float neutral[3];    // camera neutral (R,G,B) from SENSOR_NEUTRAL_COLOR_POINT
    float fm[9];         // forward matrix, balanced camera -> XYZ D50, row-major
    int hasFm;
    int x0, y0, cw, ch;  // processing window (all even)
    int scale;           // 1 or 2 output grid scale
    const float* shade;  // lens shading gains [sgh][sgw][4] (TL,TR,BL,BR) or nullptr
    int sgw, sgh;
    float evBias;        // extra exposure in stops
    float sharpen;       // luma sharpening amount, 0..1
    int toneMap;         // 1 = local tone map, 0 = plain linear->sRGB (for testing)
    int minFrames;       // keep at least this many frames after the sharpness gate
    float noiseS, noiseO;  // sensor noise model: variance = S*x + O on normalised raw (0 = unknown)
    float denoise;       // residual denoise strength, 0 = off, 1 = standard
    int gamut;           // 0 = sRGB output, 1 = Display P3 output
    int look;            // 0 = Natural (no grading), 1 = Rich, 2 = Film: restrained 3D-LUT colour looks
    uint8_t* gainOut;    // optional Ultra HDR gain map, RGBA8888, (cw*scale/4) x (ch*scale/4); 0..255 = 0..2 stops of boost, or nullptr
    const float* frameGain;  // per-frame exposure gain relative to the long frames (1 = normal, >1.5 = short HDR frame) or nullptr
};

// Merges n RAW frames (aligned, ghost-rejected, demosaiced), tone maps and writes
// RGBA8888 into outRGBA ((cw*scale) * (ch*scale) * 4 bytes). Returns the number of
// frames that took part in the merge, or a negative error code.
int process(const uint16_t* const* frames, int n, const Params& p, uint8_t* outRGBA, int* refIndexOut = nullptr);

}  // namespace e70
