// Corrects the camera positions of a finished scan.
//
// ARCore's positions are good from one photo to the next and drift over a minute. This finds
// the same details in photos taken far apart in time, and moves every camera so that they
// meet (bundle adjustment), while staying close to ARCore between neighbours.
//
// Cameras are camera-to-world, metric, looking along -Z with +Y up, in a world with +Z up.
#pragma once

#include <array>
#include <cstdint>
#include <memory>
#include <vector>

namespace align {

struct Vec {
    double x = 0, y = 0, z = 0;
    double &operator[](int i) { return i == 0 ? x : i == 1 ? y : z; }
    double operator[](int i) const { return i == 0 ? x : i == 1 ? y : z; }
};

struct Mat {
    double m[3][3] = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
};

struct Pose {
    Mat R;
    Vec p;
};

struct Lens {
    double fx = 0, fy = 0, cx = 0, cy = 0; // pixels of the photos given to add()
    double k1 = 0, k2 = 0;
};

struct Point {
    Vec at;
    uint32_t rgb = 0; // 0xRRGGBB, from one photo that shows it
};

// How far a detail lands from where the other photo says it should, over pairs of photos
// that the solver was not shown.
struct Check {
    int pairs = 0;
    double medianPx = 0;
    double within = 0; // share within kClosePx
};

struct Result {
    bool improved = false; // when false, keep the poses that came in
    std::vector<Pose> poses;
    std::vector<Point> points;
    Lens lens;
    Check before, after;
    double movedM = 0, turnedDeg = 0;
    // Multiply photo i's red, green and blue by light[i] and the same thing has the same colour
    // in every photo, as far as brightness and tint can do that. Empty when it did not help.
    std::vector<std::array<double, 3>> light;
    // Typical difference in colour between photos of one detail, on details not used to work
    // the light out: 0.1 is about 10 %.
    double colourBefore = 0, colourAfter = 0;
};

class Aligner {
public:
    // For `photos` photos, each width x height.
    Aligner(int photos, int width, int height, Lens lens, int threads = 4);
    ~Aligner();
    // Photo i, in order of time, as rows of 0xAARRGGBB. Keeps only the details found, not the
    // photo. Different photos may be set from different threads at once.
    void set(int i, const uint32_t *argb, const Pose &pose, double seconds);
    // fitLens: also fit the focal length and k1, k2. ARCore's own are good enough on the phones
    // tried so far, and a short scan cannot tell a lens from a room.
    Result solve(bool fitLens = false);

private:
    struct Impl;
    std::unique_ptr<Impl> d;
};

} // namespace align
