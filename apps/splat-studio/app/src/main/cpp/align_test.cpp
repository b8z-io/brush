// A made-up room, scanned in three loops, whose true camera positions are known.
//   g++ -O3 -std=c++17 align_test.cpp align.cpp -lpthread -o align_test && ./align_test
#include "align.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <functional>
#include <string>
#include <thread>

using namespace align;

namespace {

constexpr int W = 960, H = 540, N = 150;
const Lens lens{690, 690, 479.5, 269.5};
const double room[3] = {3, 3.4, 2.4};

uint32_t hash(int a, int b, int c) {
    uint32_t h = uint32_t(a) * 73856093u ^ uint32_t(b) * 19349663u ^ uint32_t(c) * 83492791u;
    h = (h ^ h >> 15) * 2246822519u;
    h = (h ^ h >> 13) * 3266489917u;
    return h ^ h >> 16;
}

// Posters, books and carpet: random tiles of three sizes on every wall.
double texture(int wall, double u, double v) {
    double t = 0;
    for (double size : {.31, .11, .043})
        t += (hash(int(std::floor(u / size)), int(std::floor(v / size)), wall * 7 + int(size * 1000)) & 255) / 255. * (size > .2 ? .4 : .3);
    return t;
}

Mat columns(Vec x, Vec y, Vec z) {
    Mat r;
    for (int i = 0; i < 3; i++) {
        r.m[i][0] = x[i];
        r.m[i][1] = y[i];
        r.m[i][2] = z[i];
    }
    return r;
}
Vec unit(Vec a) {
    const double l = std::sqrt(a.x * a.x + a.y * a.y + a.z * a.z);
    return {a.x / l, a.y / l, a.z / l};
}
Vec cross(Vec a, Vec b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }
Mat mul(const Mat &a, const Mat &b) {
    Mat r;
    for (int i = 0; i < 3; i++)
        for (int j = 0; j < 3; j++) r.m[i][j] = a.m[i][0] * b.m[0][j] + a.m[i][1] * b.m[1][j] + a.m[i][2] * b.m[2][j];
    return r;
}
double angle(const Mat &a, const Mat &b) {
    double t = 0;
    for (int i = 0; i < 3; i++)
        for (int j = 0; j < 3; j++) t += a.m[i][j] * b.m[i][j];
    return std::acos(std::min(1., std::max(-1., (t - 1) / 2))) * 180 / M_PI;
}

// Three loops with the back to the wall, looking across the room.
Pose truth(int i) {
    const double a = i * 2 * M_PI / (N / 3), loop = i * 3 / N;
    const Vec p{1.5 + .7 * std::cos(a), 1.7 + .8 * std::sin(a), loop == 0 ? 1.3 : loop == 1 ? 1.8 : .8};
    const Vec at{1.5 - std::cos(a), 1.7 - std::sin(a), loop == 0 ? 1.2 : loop == 1 ? .7 : 1.4};
    const Vec back = unit({p.x - at.x, p.y - at.y, p.z - at.z}), right = unit(cross({0, 0, 1}, back));
    return {columns(right, cross(back, right), back), p};
}

// light: brightness and warmth swing from photo to photo.
double brightness(int i, bool light) { return light ? .75 + .3 * std::sin(i * .37) : .9; }
double warmth(int i, bool light) { return light ? .12 * std::sin(i * .21) : 0; }

// How far apart the photos' brightness and tint are, with and without the correction: the
// spread of the logarithm, over photos and channels.
double lightSpread(bool light, const std::vector<std::array<double, 3>> &fix) {
    double worst = 0;
    for (int q = 0; q < 3; q++) {
        std::vector<double> v;
        for (int i = 0; i < N; i++)
            v.push_back(std::log(brightness(i, light) * (1 + (1 - q) * warmth(i, light)) * (fix.empty() ? 1 : fix[i][q])));
        std::sort(v.begin(), v.end());
        worst = std::max(worst, v[N * 95 / 100] - v[N * 5 / 100]);
    }
    return worst;
}

std::vector<uint32_t> photo(int i, bool light) {
    const Pose c = truth(i);
    const double gain = brightness(i, light), warm = warmth(i, light);
    std::vector<uint32_t> out(W * H);
    for (int y = 0; y < H; y++)
        for (int x = 0; x < W; x++) {
            const double r[3] = {(x - lens.cx) / lens.fx, -(y - lens.cy) / lens.fy, -1};
            double d[3], best = 1e9;
            int wall = 0;
            for (int k = 0; k < 3; k++) d[k] = c.R.m[k][0] * r[0] + c.R.m[k][1] * r[1] + c.R.m[k][2] * r[2];
            for (int k = 0; k < 3; k++) {
                const double t = ((d[k] > 0 ? room[k] : 0) - c.p[k]) / d[k];
                if (t < best) {
                    best = t;
                    wall = k * 2 + (d[k] > 0);
                }
            }
            const Vec hit{c.p.x + d[0] * best, c.p.y + d[1] * best, c.p.z + d[2] * best};
            const int k = wall / 2;
            const double noise = ((hash(x, y, i) & 255) / 255. - .5) * .03;
            const double g = texture(wall, hit[(k + 1) % 3], hit[(k + 2) % 3]) * gain + noise;
            const auto byte = [](double v) { return uint32_t(std::min(255., std::max(0., v * 255))); };
            out[y * W + x] = 0xff000000u | byte(g * (1 + warm)) << 16 | byte(g) << 8 | byte(g * (1 - warm));
        }
    return out;
}

// What ARCore would report: right from one photo to the next, wrong over the scan.
Pose drifted(int i, double amount) {
    Pose p = truth(i);
    const double t = double(i) / N, a = amount * 4 * M_PI / 180 * t, b = amount * 2 * M_PI / 180 * std::sin(t * 5);
    const Mat yaw = columns({std::cos(a), std::sin(a), 0}, {-std::sin(a), std::cos(a), 0}, {0, 0, 1});
    const Mat tilt = columns({1, 0, 0}, {0, std::cos(b), std::sin(b)}, {0, -std::sin(b), std::cos(b)});
    p.R = mul(mul(yaw, tilt), p.R);
    p.p = {p.p.x + amount * .08 * t, p.p.y - amount * .05 * std::sin(t * 4), p.p.z + amount * .04 * t};
    return p;
}

Mat transposed(const Mat &a) {
    Mat r;
    for (int i = 0; i < 3; i++)
        for (int j = 0; j < 3; j++) r.m[i][j] = a.m[j][i];
    return r;
}
Vec turn(const Mat &a, Vec v) {
    return {a.m[0][0] * v.x + a.m[0][1] * v.y + a.m[0][2] * v.z, a.m[1][0] * v.x + a.m[1][1] * v.y + a.m[1][2] * v.z,
            a.m[2][0] * v.x + a.m[2][1] * v.y + a.m[2][2] * v.z};
}

struct Error {
    double medianDeg, worstDeg, medianM, worstM;
};
// Against the truth, after the one turn and shift that suit the whole scan best: where the
// scan sits in the world does not matter, only that its photos agree.
Error error(const std::vector<Pose> &poses) {
    Mat fit;
    for (int round = 0; round < 20; round++) {
        Vec w;
        for (int i = 0; i < N; i++) {
            const Mat e = mul(truth(i).R, transposed(mul(fit, poses[i].R)));
            w.x += (e.m[2][1] - e.m[1][2]) / 2 / N;
            w.y += (e.m[0][2] - e.m[2][0]) / 2 / N;
            w.z += (e.m[1][0] - e.m[0][1]) / 2 / N;
        }
        const Vec x = unit({1, w.z, -w.y}), z = unit(cross(x, {-w.z, 1, w.x}));
        fit = mul(columns(x, cross(z, x), z), fit);
    }
    Vec shift;
    for (int i = 0; i < N; i++) {
        const Vec a = turn(fit, poses[i].p), t = truth(i).p;
        shift = {shift.x + (t.x - a.x) / N, shift.y + (t.y - a.y) / N, shift.z + (t.z - a.z) / N};
    }
    std::vector<double> deg, m;
    for (int i = 0; i < N; i++) {
        const Vec a = turn(fit, poses[i].p), t = truth(i).p;
        deg.push_back(angle(mul(fit, poses[i].R), truth(i).R));
        m.push_back(std::sqrt(std::pow(a.x + shift.x - t.x, 2) + std::pow(a.y + shift.y - t.y, 2) + std::pow(a.z + shift.z - t.z, 2)));
    }
    std::sort(deg.begin(), deg.end());
    std::sort(m.begin(), m.end());
    return {deg[N / 2], deg.back(), m[N / 2], m.back()};
}

bool run(const char *name, double drift, bool light, bool unrelated) {
    Aligner aligner(N, W, H, lens, 2);
    std::vector<Pose> given(N);
    std::vector<std::thread> pool;
    for (int t = 0; t < 2; t++)
        pool.emplace_back([&, t] {
            for (int i = t; i < N; i += 2) {
                given[i] = drifted(i, drift);
                // unrelated: noise only, so there is nothing to go by
                auto pixels = photo(i, light);
                if (unrelated)
                    for (size_t k = 0; k < pixels.size(); k++) pixels[k] = 0xff000000u | (hash(int(k % W) / 6, int(k / W) / 6, i) & 0xffffff);
                aligner.set(i, pixels.data(), given[i], i * .3);
            }
        });
    for (auto &t : pool) t.join();
    const Result r = aligner.solve();
    const Error a = error(given), b = error(r.poses);
    bool ok;
    if (unrelated) ok = !r.improved && b.worstDeg == a.worstDeg;
    else if (drift == 0) ok = b.worstDeg < .1 && b.worstM < .01;
    else ok = r.improved && b.medianDeg < .1 && b.worstDeg < .3 && b.medianM < .01 && b.worstM < .02 && r.points.size() > 1000;
    const double lightBefore = lightSpread(light, {}), lightAfter = lightSpread(light, r.light);
    ok &= light ? lightBefore > .5 && lightAfter < .1 : lightAfter < .03;
    printf("     light %.3f -> %.3f; one detail between photos %.3f -> %.3f\n", lightBefore, lightAfter, r.colourBefore, r.colourAfter);
    printf("%s %-22s median %.2f deg %.3f m, worst %.2f deg %.3f m -> median %.2f deg %.3f m, worst %.2f deg %.3f m (%d pairs held back, %.0f%% -> %.0f%% close, %zu points)\n",
           ok ? "ok  " : "FAIL", name, a.medianDeg, a.medianM, a.worstDeg, a.worstM, b.medianDeg, b.medianM, b.worstDeg, b.worstM,
           r.before.pairs, 100 * r.before.within, 100 * r.after.within, r.points.size());
    return ok;
}

// The camera positions, and the light when there is any, as a capture's transforms.json.
bool describe(const std::string &file, const std::vector<Pose> &poses, const std::vector<std::array<double, 3>> &light) {
    FILE *json = fopen(file.c_str(), "w");
    if (!json) return false;
    fprintf(json, "{\"camera_model\":\"OPENCV\",\"fl_x\":%g,\"fl_y\":%g,\"cx\":%g,\"cy\":%g,\"w\":%d,\"h\":%d,\"splat_recorder\":{\"metric\":true},\"frames\":[",
            lens.fx, lens.fy, lens.cx, lens.cy, W, H);
    for (int i = 0; i < N; i++) {
        const Pose &p = poses[i];
        fprintf(json, "%s{\"file_path\":\"images/frame_%05d.jpg\",\"timestamp_ns\":%lld,", i ? "," : "", i, i * 300000000ll);
        if (!light.empty()) fprintf(json, "\"light\":[%.6g,%.6g,%.6g],", light[i][0], light[i][1], light[i][2]);
        fprintf(json, "\"transform_matrix\":[");
        for (int k = 0; k < 3; k++) fprintf(json, "[%.9g,%.9g,%.9g,%.9g],", p.R.m[k][0], p.R.m[k][1], p.R.m[k][2], p.p[k]);
        fprintf(json, "[0,0,0,1]]}");
    }
    fprintf(json, "]}\n");
    return fclose(json) == 0;
}

// The drifted scan in changing light as a capture folder, for trying the app in an emulator, and
// beside its transforms.json the same scan lined up (lined.json), with its light evened out too
// (both.json), and as well as could be (truth.json), for comparing what each trains to.
// The photos are .ppm; the .json files name them .jpg.
bool write(const std::string &dir) {
    Aligner aligner(N, W, H, lens, 2);
    std::vector<Pose> given(N), right(N);
    std::vector<std::array<double, 3>> steady(N);
    for (int i = 0; i < N; i++) {
        const auto pixels = photo(i, true);
        char name[64];
        snprintf(name, sizeof name, "/images/frame_%05d.ppm", i);
        FILE *f = fopen((dir + name).c_str(), "wb");
        if (!f) return false;
        fprintf(f, "P6 %d %d 255\n", W, H);
        for (uint32_t p : pixels) {
            const uint8_t rgb[3] = {uint8_t(p >> 16), uint8_t(p >> 8), uint8_t(p)};
            fwrite(rgb, 1, 3, f);
        }
        if (fclose(f)) return false;
        right[i] = truth(i);
        given[i] = drifted(i, 1);
        aligner.set(i, pixels.data(), given[i], i * .3);
        const double all = .75 / brightness(i, true), warm = warmth(i, true);
        steady[i] = {all / (1 + warm), all, all / (1 - warm)};
    }
    const Result r = aligner.solve();
    return r.improved && !r.light.empty() && describe(dir + "/transforms.json", given, {}) && describe(dir + "/lined.json", r.poses, {}) &&
           describe(dir + "/both.json", r.poses, r.light) && describe(dir + "/truth.json", right, steady);
}

} // namespace

int main(int argc, char **argv) {
    if (argc == 3 && std::string(argv[1]) == "write") return write(argv[2]) ? 0 : 1;
    const std::pair<const char *, std::function<bool()>> tests[] = {
        {"drift", [] { return run("drift", 1, false, false); }},
        {"light", [] { return run("drift, changing light", 1, true, false); }},
        {"none", [] { return run("no drift", 0, false, false); }},
        {"noise", [] { return run("nothing to go by", 1, false, true); }},
    };
    bool ok = true;
    for (const auto &t : tests)
        if (argc < 2 || std::string(argv[1]) == t.first) ok &= t.second();
    return ok ? 0 : 1;
}
