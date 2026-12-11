// Viewfinder stacking: merges consecutive YUV_420_888 viewfinder frames into one NV21 photo.
//
// The first frame is the reference. Every later frame is aligned to it with one global
// translation (searched coarse to fine on the luma), and each of its pixels joins the average
// only where its luma stays close to the reference, so moving things do not leave ghosts.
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

struct FrameReport {
    // The frame's pixel (x + dx, y + dy) shows what the reference shows at (x, y)
    int dx;
    int dy;
    // Share of the luma samples that joined the average, 0 to 1
    float merged;
};

class Stacker {
public:
    // width and height are rounded down to even numbers
    Stacker(int width, int height, int threshold);

    int width() const { return w_; }
    int height() const { return h_; }
    int frames() const { return frames_; }

    // Returns false when the planes cannot be read (luma pixel stride other than 1)
    bool add(const Plane& y, const Plane& u, const Plane& v, FrameReport& report);

    // Writes width * height * 3 / 2 bytes of NV21, turned clockwise by rotation (0, 90, 180
    // or 270) and then mirrored left to right if asked. Ends the stack.
    bool finishNv21(uint8_t* out, int rotation, bool mirror);

    static void outputSize(int width, int height, int rotation, int& outWidth, int& outHeight);

private:
    void start(const Plane& y, const Plane& u, const Plane& v);

    int w_, h_, cw_, ch_;
    int hw_, hh_, ew_, eh_;
    int threshold_;
    int frames_ = 0;

    std::vector<uint8_t> refY_;      // reference luma, later the merged luma
    std::vector<uint8_t> refHalf_;   // reference luma at 1/2
    std::vector<uint8_t> refEighth_; // reference luma at 1/8
    std::vector<uint8_t> half_;      // current frame at 1/2
    std::vector<uint8_t> eighth_;    // current frame at 1/8
    std::vector<uint8_t> diff_;      // current frame's |Y - refY| per pixel, 255 outside overlap

    std::vector<uint16_t> accY_;
    std::vector<uint8_t> countY_;
    std::vector<uint16_t> accU_;
    std::vector<uint16_t> accV_;
    std::vector<uint8_t> countUV_;
};

}  // namespace vstack
