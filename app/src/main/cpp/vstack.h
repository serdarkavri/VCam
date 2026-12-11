// Viewfinder stacking: merges consecutive YUV_420_888 viewfinder frames into one NV21 photo.
//
// The first frame is the reference. Every later frame is aligned to it with one global
// translation (searched coarse to fine on the luma, the last step at full size on a centre
// weighted set of patches), and each of its pixels joins the average with a weight that falls
// as its luma moves away from the reference, so moving things and slightly misplaced fine edges
// keep the reference's sharpness. The merged luma alone is then sharpened; chroma is only
// averaged, so colours stay as previewed.
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace vstack {

// One plane of a YUV_420_888 image, as android.media.Image describes it
struct Plane {
    const uint8_t* data;
    int rowStride;
    int pixelStride;
};

struct Params {
    // A luma difference from the reference up to fullWeightDiff merges fully, from
    // zeroWeightDiff on not at all, and in between with a weight falling in a straight line
    int fullWeightDiff;
    int zeroWeightDiff;
    // Unsharp mask on the merged luma against a 3x3 Gaussian: differences up to
    // sharpenThreshold are left alone (flat areas keep their smoothness), the rest is scaled by
    // sharpenAmount after the threshold is taken off and limited to +-sharpenLimit (no halos)
    float sharpenAmount;
    int sharpenThreshold;
    int sharpenLimit;
};

struct FrameReport {
    // The frame's pixel (x + dx, y + dy) shows what the reference shows at (x, y)
    int dx;
    int dy;
    // Mean merge weight of the frame's luma samples, 0 to 1
    float merged;
};

class Stacker {
public:
    // Frames one stack takes at most: the weight sums then fit 8 bits
    static constexpr int kMaxFrames = 15;

    // width and height are rounded down to even numbers
    Stacker(int width, int height, const Params& params);

    int width() const { return w_; }
    int height() const { return h_; }
    int frames() const { return frames_; }

    // Returns false when the planes cannot be read (luma pixel stride other than 1) or the
    // stack is full
    bool add(const Plane& y, const Plane& u, const Plane& v, FrameReport& report);

    // Writes width * height * 3 / 2 bytes of NV21, turned clockwise by rotation (0, 90, 180
    // or 270) and then mirrored left to right if asked. Ends the stack.
    bool finishNv21(uint8_t* out, int rotation, bool mirror);

    static void outputSize(int width, int height, int rotation, int& outWidth, int& outHeight);

private:
    void start(const Plane& y, const Plane& u, const Plane& v);
    void sharpenLuma();

    int w_, h_, cw_, ch_;
    int hw_, hh_, ew_, eh_;
    int frames_ = 0;

    uint8_t weightOf_[256];   // merge weight 0..16 by luma difference
    int8_t sharpenDelta_[511]; // luma change by (value - blurred) + 255

    std::vector<uint8_t> refY_;      // reference luma, later the merged luma
    std::vector<uint8_t> refHalf_;   // reference luma at 1/2
    std::vector<uint8_t> refEighth_; // reference luma at 1/8
    std::vector<uint8_t> half_;      // current frame at 1/2
    std::vector<uint8_t> eighth_;    // current frame at 1/8
    std::vector<uint8_t> weight_;    // current frame's luma weights, 0 outside the overlap

    // Weighted sums (weight 0..16 per frame) and their weights
    std::vector<uint16_t> accY_;     // also the blur's row pass when sharpening
    std::vector<uint8_t> weightY_;
    std::vector<uint16_t> accU_;
    std::vector<uint16_t> accV_;
    std::vector<uint8_t> weightUV_;
};

}  // namespace vstack
