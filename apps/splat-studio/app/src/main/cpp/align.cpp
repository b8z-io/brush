#include "align.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <map>
#include <numeric>
#include <random>
#include <thread>

namespace align {
namespace {

constexpr double kDeg = M_PI / 180;
constexpr int kBits = 256;
constexpr int kLevels = 4;
constexpr double kLevelScale = 1.45;
constexpr int kPerLevel[kLevels] = {450, 260, 150, 90};
constexpr int kFar = 20;        // photos apart in the scan that count as another pass
constexpr int kHoldOneIn = 8;   // of the far pairs, for the check
constexpr int kMinHeld = 12;    // fewer cannot judge the result
constexpr double kClosePx = 2;  // on photos of about 960 pixels
constexpr double kPriorTurn = 0.1, kPriorMove = 0.5; // how far ARCore may be out, rad and m

Vec operator+(Vec a, Vec b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
Vec operator-(Vec a, Vec b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
Vec operator*(Vec a, double s) { return {a.x * s, a.y * s, a.z * s}; }
double dot(Vec a, Vec b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
Vec cross(Vec a, Vec b) {
    return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x};
}
double length(Vec a) { return std::sqrt(dot(a, a)); }
Vec column(const Mat &a, int i) { return {a.m[0][i], a.m[1][i], a.m[2][i]}; }

Vec turn(const Mat &a, Vec v) {
    return {a.m[0][0] * v.x + a.m[0][1] * v.y + a.m[0][2] * v.z,
            a.m[1][0] * v.x + a.m[1][1] * v.y + a.m[1][2] * v.z,
            a.m[2][0] * v.x + a.m[2][1] * v.y + a.m[2][2] * v.z};
}
Vec turnBack(const Mat &a, Vec v) {
    return {dot(column(a, 0), v), dot(column(a, 1), v), dot(column(a, 2), v)};
}
Mat times(const Mat &a, const Mat &b) {
    Mat r;
    for (int i = 0; i < 3; i++)
        for (int j = 0; j < 3; j++)
            r.m[i][j] = a.m[i][0] * b.m[0][j] + a.m[i][1] * b.m[1][j] + a.m[i][2] * b.m[2][j];
    return r;
}
Mat transposed(const Mat &a) {
    Mat r;
    for (int i = 0; i < 3; i++)
        for (int j = 0; j < 3; j++) r.m[i][j] = a.m[j][i];
    return r;
}
// Rotation by the vector w (radians), and back.
Mat rotation(Vec w) {
    const double t = length(w);
    const double a = t < 1e-9 ? 1 : std::sin(t) / t, b = t < 1e-9 ? .5 : (1 - std::cos(t)) / (t * t);
    const double k[3][3] = {{0, -w.z, w.y}, {w.z, 0, -w.x}, {-w.y, w.x, 0}};
    Mat r;
    for (int i = 0; i < 3; i++)
        for (int j = 0; j < 3; j++) {
            double kk = 0;
            for (int q = 0; q < 3; q++) kk += k[i][q] * k[q][j];
            r.m[i][j] = (i == j) + a * k[i][j] + b * kk;
        }
    return r;
}
Vec rotationVector(const Mat &r) {
    const double c = std::clamp((r.m[0][0] + r.m[1][1] + r.m[2][2] - 1) / 2, -1., 1.);
    const double t = std::acos(c);
    const Vec v{r.m[2][1] - r.m[1][2], r.m[0][2] - r.m[2][0], r.m[1][0] - r.m[0][1]};
    return v * (t < 1e-6 ? .5 : t / (2 * std::sin(t)));
}
// Solves A x = b in place, for a symmetric positive A.
bool solveSpd(double *A, double *b, int n) {
    for (int i = 0; i < n; i++)
        for (int j = 0; j <= i; j++) {
            double s = A[i * n + j];
            for (int k = 0; k < j; k++) s -= A[i * n + k] * A[j * n + k];
            if (i == j) {
                if (!(s > 1e-14)) return false;
                A[i * n + i] = std::sqrt(s);
            } else {
                A[i * n + j] = s / A[j * n + j];
            }
        }
    for (int i = 0; i < n; i++) {
        for (int k = 0; k < i; k++) b[i] -= A[i * n + k] * b[k];
        b[i] /= A[i * n + i];
    }
    for (int i = n - 1; i >= 0; i--) {
        for (int k = i + 1; k < n; k++) b[i] -= A[k * n + i] * b[k];
        b[i] /= A[i * n + i];
    }
    return true;
}

struct Detail {
    float x, y;
    uint32_t rgb;
    std::array<uint64_t, kBits / 64> bits;
};
struct Match {
    int a, b;
};
struct Pair {
    int i, j;
    std::vector<Match> matches;
    bool held = false;
};
struct Sighting {
    int photo, point;
    float x, y;
    uint32_t rgb;
};
// What ARCore says of two neighbours: how b sits in a, and how sure that is.
struct Step {
    int a, b;
    Mat R;
    Vec t;
    double sigmaTurn, sigmaMove;
};

using Grey = std::vector<float>;

void blur(Grey &g, int w, int h) {
    static const float k[5] = {.0625f, .25f, .375f, .25f, .0625f};
    Grey t(g.size());
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            float s = 0;
            for (int i = -2; i <= 2; i++) s += k[i + 2] * g[y * w + std::clamp(x + i, 0, w - 1)];
            t[y * w + x] = s;
        }
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            float s = 0;
            for (int i = -2; i <= 2; i++) s += k[i + 2] * t[std::clamp(y + i, 0, h - 1) * w + x];
            g[y * w + x] = s;
        }
}

Grey shrink(const Grey &g, int w, int h, int nw, int nh) {
    Grey n(size_t(nw) * nh);
    const double rx = double(w) / nw, ry = double(h) / nh;
    for (int y = 0; y < nh; y++)
        for (int x = 0; x < nw; x++) {
            const double a = std::clamp((x + .5) * rx - .5, 0., w - 1.001);
            const double b = std::clamp((y + .5) * ry - .5, 0., h - 1.001);
            const int i = int(a), j = int(b);
            const float u = float(a - i), v = float(b - j);
            n[y * nw + x] = (1 - v) * ((1 - u) * g[j * w + i] + u * g[j * w + i + 1])
                + v * ((1 - u) * g[(j + 1) * w + i] + u * g[(j + 1) * w + i + 1]);
        }
    return n;
}

} // namespace

struct Aligner::Impl {
    int w, h, threads;
    Lens lens0;
    double lensK[3] = {0, 0, 0}; // log of the focal scale, k1, k2
    std::vector<std::vector<Detail>> details;
    std::vector<Pose> arcore, poses;
    std::vector<double> time;
    std::vector<std::array<int8_t, 4>> pattern;

    template <class Fn> void parallel(int n, Fn f) {
        std::atomic<int> next{0};
        std::vector<std::thread> pool;
        for (int i = 0; i < std::min(threads, n); i++)
            pool.emplace_back([&] {
                for (int j; (j = next++) < n;) f(j);
            });
        for (auto &t : pool) t.join();
    }

    Vec ray(double u, double v) const {
        const double s = std::exp(lensK[0]);
        const double a = (u - lens0.cx) / lens0.fx / s, b = (v - lens0.cy) / lens0.fy / s;
        double x = a, y = b;
        for (int i = 0; i < 4; i++) {
            const double r = x * x + y * y, g = 1 + lensK[1] * r + lensK[2] * r * r;
            x = a / g;
            y = b / g;
        }
        return {x, -y, -1};
    }

    bool project(const Pose &c, Vec X, double *uv) const {
        const Vec d = turnBack(c.R, X - c.p);
        if (d.z > -.02) return false;
        const double x = d.x / -d.z, y = d.y / d.z, r = x * x + y * y;
        const double g = std::exp(lensK[0]) * (1 + lensK[1] * r + lensK[2] * r * r);
        uv[0] = lens0.fx * g * x + lens0.cx;
        uv[1] = lens0.fy * g * y + lens0.cy;
        return true;
    }

    // Signed distance in pixels between two rays that should meet (Sampson).
    double miss(const Pose &a, const Pose &b, Vec ra, Vec rb) const {
        const Vec t = b.p - a.p, wa = turn(a.R, ra), wb = turn(b.R, rb), n = cross(t, wa);
        const Vec lb = turnBack(b.R, n), la = turnBack(a.R, cross(wb, t));
        const double g = std::sqrt(lb.x * lb.x + lb.y * lb.y + la.x * la.x + la.y * la.y);
        return g < 1e-12 ? 0 : dot(wb, n) / g * lens0.fx;
    }

    std::vector<Detail> find(const uint32_t *argb, const Pose &pose) const;
    void match(Pair &p) const;
    std::vector<Pair> choosePairs() const;
    Check check(const std::vector<Pair> &pairs) const;
    void buildPoints(const std::vector<Pair> &pairs, std::vector<Sighting> &seen, std::vector<Vec> &X) const;
    void adjust(const std::vector<Sighting> &seen, std::vector<Vec> &X, bool fitLens);
    void matchLight(const std::vector<Sighting> &seen, size_t points, Result &out) const;
};

// Corners at four sizes, spread over the photo, each with a 256-bit description. The
// description is turned to the vertical that ARCore gives, so rolling the phone changes little.
std::vector<Detail> Aligner::Impl::find(const uint32_t *argb, const Pose &pose) const {
    std::vector<Detail> out;
    Grey g(size_t(w) * h);
    for (size_t i = 0; i < g.size(); i++)
        g[i] = .299f * (argb[i] >> 16 & 255) + .587f * (argb[i] >> 8 & 255) + .114f * (argb[i] & 255);
    int lw = w, lh = h;
    for (int level = 0; level < kLevels; level++) {
        if (level) {
            const int nw = int(w / std::pow(kLevelScale, level)), nh = int(h / std::pow(kLevelScale, level));
            g = shrink(g, lw, lh, nw, nh);
            lw = nw;
            lh = nh;
        }
        const int border = 18;
        if (lw <= 2 * border || lh <= 2 * border) break;
        const double sx = double(w) / lw, sy = double(h) / lh;
        Grey s = g;
        blur(s, lw, lh);
        Grey xx(s.size()), yy(s.size()), xy(s.size()), e(s.size());
        for (int y = 1; y < lh - 1; y++)
            for (int x = 1; x < lw - 1; x++) {
                const int i = y * lw + x;
                const float a = s[i + 1] - s[i - 1], b = s[i + lw] - s[i - lw];
                xx[i] = a * a;
                yy[i] = b * b;
                xy[i] = a * b;
            }
        blur(xx, lw, lh);
        blur(yy, lw, lh);
        blur(xy, lw, lh);
        for (size_t i = 0; i < e.size(); i++)
            e[i] = (xx[i] + yy[i] - std::sqrt((xx[i] - yy[i]) * (xx[i] - yy[i]) + 4 * xy[i] * xy[i])) / 2;

        struct Corner {
            float strength;
            int x, y;
        };
        const auto stronger = [](const Corner &a, const Corner &b) { return a.strength > b.strength; };
        const int cell = std::max(24, lw / 16);
        std::map<int, std::vector<Corner>> cells;
        for (int y = border; y < lh - border; y++)
            for (int x = border; x < lw - border; x++) {
                const float v = e[y * lw + x];
                if (v < 1.5f) continue;
                bool peak = true;
                for (int j = -2; j <= 2 && peak; j++)
                    for (int i = -2; i <= 2; i++)
                        if ((i || j) && e[(y + j) * lw + x + i] >= v) {
                            peak = false;
                            break;
                        }
                if (peak) cells[(y / cell) * 1000 + x / cell].push_back({v, x, y});
            }
        const int cellCount = std::max(1, (lw / cell) * (lh / cell));
        const int cap = std::max(3, int(kPerLevel[level] * 1.8 / cellCount));
        std::vector<Corner> corners;
        for (auto &c : cells) {
            std::sort(c.second.begin(), c.second.end(), stronger);
            if (int(c.second.size()) > cap) c.second.resize(cap);
            corners.insert(corners.end(), c.second.begin(), c.second.end());
        }
        std::sort(corners.begin(), corners.end(), stronger);
        if (int(corners.size()) > kPerLevel[level]) corners.resize(kPerLevel[level]);

        blur(s, lw, lh);
        for (const auto &c : corners) {
            const auto E = [&](int i, int j) { return double(e[(c.y + j) * lw + c.x + i]); };
            const double dx = std::clamp((E(1, 0) - E(-1, 0)) / 2 / std::max(1e-6, 2 * E(0, 0) - E(1, 0) - E(-1, 0)), -.5, .5);
            const double dy = std::clamp((E(0, 1) - E(0, -1)) / 2 / std::max(1e-6, 2 * E(0, 0) - E(0, 1) - E(0, -1)), -.5, .5);
            Detail k;
            k.x = float((c.x + dx + .5) * sx - .5);
            k.y = float((c.y + dy + .5) * sy - .5);
            int sum[3] = {};
            for (int j = -3; j <= 3; j++)
                for (int i = -3; i <= 3; i++) {
                    const uint32_t v = argb[std::clamp(int(std::lround(k.y)) + j, 0, h - 1) * w + std::clamp(int(std::lround(k.x)) + i, 0, w - 1)];
                    for (int q = 0; q < 3; q++) sum[q] += v >> (16 - 8 * q) & 255;
                }
            k.rgb = uint32_t(sum[0] / 49) << 16 | uint32_t(sum[1] / 49) << 8 | uint32_t(sum[2] / 49);
            // Which way is up in the photo at this place.
            const Vec r = ray(k.x, k.y), up = turnBack(pose.R, {0, 0, 1});
            double ux = up.x + up.z * r.x, uy = -(up.y + up.z * r.y);
            const double n = std::hypot(ux, uy);
            if (n < .12) continue; // looking straight up or down
            ux /= n;
            uy /= n;
            k.bits.fill(0);
            const auto at = [&](int a, int b) {
                const int x = int(std::lround(c.x + dx - a * uy - b * ux)), y = int(std::lround(c.y + dy + a * ux - b * uy));
                return s[std::clamp(y, 0, lh - 1) * lw + std::clamp(x, 0, lw - 1)];
            };
            for (int b = 0; b < kBits; b++) {
                const auto &t = pattern[b];
                if (at(t[0], t[1]) < at(t[2], t[3])) k.bits[b / 64] |= 1ull << (b % 64);
            }
            out.push_back(k);
        }
    }
    return out;
}

// Pairs up details that look alike, then keeps those that agree on one relative position.
void Aligner::Impl::match(Pair &pair) const {
    const auto &A = details[pair.i], &B = details[pair.j];
    std::vector<int> bestOfB(B.size(), -1), distOfB(B.size(), 999), bestOfA(A.size(), -1);
    for (size_t i = 0; i < A.size(); i++) {
        int d1 = 999, d2 = 999, who = -1;
        for (size_t j = 0; j < B.size(); j++) {
            int d = 0;
            for (int k = 0; k < kBits / 64; k++) d += __builtin_popcountll(A[i].bits[k] ^ B[j].bits[k]);
            if (d < distOfB[j]) {
                distOfB[j] = d;
                bestOfB[j] = int(i);
            }
            // The same corner at another size is no rival.
            const bool apart = who < 0 || std::hypot(B[who].x - B[j].x, B[who].y - B[j].y) > 6;
            if (d < d1) {
                if (apart) d2 = d1;
                d1 = d;
                who = int(j);
            } else if (d < d2 && apart) {
                d2 = d;
            }
        }
        if (d1 < 72 && d1 < .82 * d2) bestOfA[i] = who;
    }
    std::vector<Match> found;
    for (size_t i = 0; i < A.size(); i++)
        if (bestOfA[i] >= 0 && bestOfB[bestOfA[i]] == int(i)) found.push_back({int(i), bestOfA[i]});
    if (found.size() < 16) return;

    const Pose a = arcore[pair.i];
    Pose b = arcore[pair.j];
    const double base = length(b.p - a.p);
    if (base < .01) return;
    std::vector<Vec> ra, rb;
    for (const auto &m : found) {
        ra.push_back(ray(A[m.a].x, A[m.a].y));
        rb.push_back(ray(B[m.b].x, B[m.b].y));
    }
    for (double s : {25., 16., 10., 6., 4., 2.5, 1.5, 1.5, 1.5}) {
        double H[36] = {}, g[6] = {};
        for (size_t k = 0; k < found.size(); k++) {
            const double e = miss(a, b, ra[k], rb[k]);
            double weight = 1 / (1 + e * e / (s * s));
            weight *= weight;
            double J[6];
            for (int q = 0; q < 6; q++) {
                const double step = 1e-6;
                Vec v;
                v[q % 3] = step;
                Pose t = b;
                if (q < 3) t.R = times(rotation(v), t.R);
                else t.p = t.p + v;
                J[q] = (miss(a, t, ra[k], rb[k]) - e) / step;
            }
            for (int q = 0; q < 6; q++) {
                g[q] -= weight * J[q] * e;
                for (int r = 0; r < 6; r++) H[q * 6 + r] += weight * J[q] * J[r];
            }
        }
        // Stay near ARCore unless the photos insist.
        const double pinTurn = .05 / (.035 * .035), pinMove = .05 / (.05 * .05);
        const Vec dr = rotationVector(times(b.R, transposed(arcore[pair.j].R))), dp = b.p - arcore[pair.j].p;
        for (int q = 0; q < 3; q++) {
            H[q * 7] += pinTurn;
            H[(q + 3) * 7] += pinMove;
            g[q] -= pinTurn * dr[q];
            g[q + 3] -= pinMove * dp[q];
        }
        if (!solveSpd(H, g, 6)) return;
        b.R = times(rotation({g[0], g[1], g[2]}), b.R);
        b.p = b.p + Vec{g[3], g[4], g[5]};
        const double l = length(b.p - a.p);
        if (l > 1e-6) b.p = a.p + (b.p - a.p) * (base / l); // two photos cannot tell the distance
    }
    std::vector<Match> good;
    for (size_t k = 0; k < found.size(); k++)
        if (std::fabs(miss(a, b, ra[k], rb[k])) < 2) good.push_back(found[k]);
    if (good.size() >= 18 && good.size() >= .35 * found.size()) pair.matches = std::move(good);
}

// Neighbours in time, and for each photo up to eight from other passes that look the same way.
std::vector<Pair> Aligner::Impl::choosePairs() const {
    const int n = int(arcore.size());
    std::vector<Pair> pairs;
    for (int i = 0; i < n; i++) {
        for (int q : {1, 2, 3, 5, 8, 13})
            if (i + q < n) pairs.push_back({i, i + q, {}, false});
        std::vector<std::pair<double, int>> close;
        for (int j = i + kFar; j < n; j++) {
            const double facing = dot(column(arcore[i].R, 2), column(arcore[j].R, 2));
            const double apart = length(arcore[i].p - arcore[j].p);
            if (facing > std::cos(38 * kDeg) && apart < .9)
                close.push_back({std::acos(std::min(1., facing)) + apart * .5, j});
        }
        std::sort(close.begin(), close.end());
        std::vector<int> used;
        for (const auto &c : close) {
            if (std::any_of(used.begin(), used.end(), [&](int u) { return std::abs(u - c.second) < 6; })) continue;
            used.push_back(c.second);
            pairs.push_back({i, c.second, {}, false});
            if (used.size() == 8) break;
        }
    }
    return pairs;
}

Check Aligner::Impl::check(const std::vector<Pair> &pairs) const {
    Check c;
    std::vector<double> e;
    for (const auto &p : pairs) {
        if (!p.held) continue;
        c.pairs++;
        for (const auto &m : p.matches) {
            const Detail &a = details[p.i][m.a], &b = details[p.j][m.b];
            e.push_back(std::fabs(miss(poses[p.i], poses[p.j], ray(a.x, a.y), ray(b.x, b.y))));
        }
    }
    if (e.empty()) return c;
    c.within = double(std::count_if(e.begin(), e.end(), [](double x) { return x < kClosePx; })) / e.size();
    std::nth_element(e.begin(), e.begin() + e.size() / 2, e.end());
    c.medianPx = e[e.size() / 2];
    return c;
}

// Joins matches into points seen by three photos or more. Held-back pairs take no part.
void Aligner::Impl::buildPoints(const std::vector<Pair> &pairs, std::vector<Sighting> &seen, std::vector<Vec> &X) const {
    const int n = int(details.size());
    std::vector<int> first(n + 1);
    for (int i = 0; i < n; i++) first[i + 1] = first[i] + int(details[i].size());
    std::vector<int> parent(first[n]);
    std::iota(parent.begin(), parent.end(), 0);
    const auto root = [&](int x) {
        while (parent[x] != x) x = parent[x] = parent[parent[x]];
        return x;
    };
    for (const auto &p : pairs)
        if (!p.held)
            for (const auto &m : p.matches) parent[root(first[p.i] + m.a)] = root(first[p.j] + m.b);
    std::map<int, std::vector<std::pair<int, int>>> tracks;
    for (int i = 0; i < n; i++)
        for (int k = 0; k < int(details[i].size()); k++) tracks[root(first[i] + k)].push_back({i, k});

    for (const auto &t : tracks) {
        std::vector<std::pair<int, int>> photos;
        bool clash = false; // two places in one photo: some match was wrong
        for (const auto &a : t.second) {
            if (!photos.empty() && photos.back().first == a.first) {
                const auto &f = details[a.first];
                const Detail &p = f[photos.back().second], &q = f[a.second];
                clash |= std::hypot(p.x - q.x, p.y - q.y) > 4;
            } else {
                photos.push_back(a);
            }
        }
        if (clash || photos.size() < 3) continue;
        // Start where the rays pass closest; if that is silly, 1.2 m in front of the first photo.
        const Pose &c0 = poses[photos[0].first];
        const Detail &d0 = details[photos[0].first][photos[0].second];
        const Vec ahead = c0.p + turn(c0.R, ray(d0.x, d0.y)) * 1.2;
        double A[9] = {}, b[3] = {};
        for (const auto &a : photos) {
            const Detail &f = details[a.first][a.second];
            Vec r = turn(poses[a.first].R, ray(f.x, f.y));
            r = r * (1 / length(r));
            for (int i = 0; i < 3; i++)
                for (int j = 0; j < 3; j++) {
                    const double e = (i == j) - r[i] * r[j];
                    A[i * 3 + j] += e;
                    b[i] += e * poses[a.first].p[j];
                }
        }
        for (int i = 0; i < 3; i++) {
            A[i * 4] += 1e-4;
            b[i] += 1e-4 * ahead[i];
        }
        if (!solveSpd(A, b, 3)) continue;
        Vec x{b[0], b[1], b[2]};
        const double depth = -turnBack(c0.R, x - c0.p).z;
        if (!(depth > .1 && depth < 8)) x = ahead;
        for (const auto &a : photos) {
            const Detail &f = details[a.first][a.second];
            seen.push_back({a.first, int(X.size()), f.x, f.y, f.rgb});
        }
        X.push_back(x);
    }
}

// Levenberg-Marquardt over every camera, every point and the lens. Points are eliminated and
// the cameras solved by conjugate gradients, so nothing of size photos x photos is stored.
void Aligner::Impl::adjust(const std::vector<Sighting> &seen, std::vector<Vec> &X, bool fitLens) {
    const int n = int(poses.size()), size = n * 6 + 3, blocks = std::max(1, threads);
    const double lensPin[3] = {fitLens ? 1e4 : 1e12, fitLens ? 400. : 1e12, fitLens ? 400. : 1e12};
    const double turnPin = 1 / (kPriorTurn * kPriorTurn), movePin = 1 / (kPriorMove * kPriorMove);

    std::vector<Step> steps;
    for (int i = 0; i < n; i++)
        for (int q : {1, 2})
            if (i + q < n) {
                Step s{i, i + q, times(transposed(arcore[i].R), arcore[i + q].R),
                       turnBack(arcore[i].R, arcore[i + q].p - arcore[i].p), 0, 0};
                const double dt = std::max(0., time[i + q] - time[i]);
                s.sigmaTurn = .003 + .004 * dt + .02 * length(rotationVector(s.R));
                s.sigmaMove = .004 + .006 * dt + .03 * length(s.t);
                steps.push_back(s);
            }

    struct SightingJ {
        float camera[2][6], point[2][3], lens[2][3], r[2];
        bool ok;
    };
    struct StepJ {
        double a[6][6], b[6][6], r[6];
    };
    std::vector<SightingJ> sj(seen.size());
    std::vector<StepJ> tj(steps.size());
    std::vector<std::vector<int>> ofPoint(X.size());
    for (size_t i = 0; i < seen.size(); i++) ofPoint[seen[i].point].push_back(int(i));

    const auto stepError = [&](const Step &q, Vec &r, Vec &t) {
        r = rotationVector(times(transposed(q.R), times(transposed(poses[q.a].R), poses[q.b].R)));
        t = turnBack(poses[q.a].R, poses[q.b].p - poses[q.a].p) - q.t;
        return dot(r, r) / (q.sigmaTurn * q.sigmaTurn) + dot(t, t) / (q.sigmaMove * q.sigmaMove);
    };
    const auto cost = [&](double s) {
        std::vector<double> part(blocks);
        parallel(blocks, [&](int b) {
            for (size_t i = b * seen.size() / blocks; i < (b + 1) * seen.size() / blocks; i++) {
                double uv[2];
                if (!project(poses[seen[i].photo], X[seen[i].point], uv)) {
                    part[b] += s * s * 9;
                    continue;
                }
                const double u = uv[0] - seen[i].x, v = uv[1] - seen[i].y;
                part[b] += s * s * std::log1p((u * u + v * v) / (s * s));
            }
        });
        double e = std::accumulate(part.begin(), part.end(), 0.);
        Vec r, t;
        for (const auto &q : steps) e += 9 * std::log1p(stepError(q, r, t) / 9);
        for (int i = 0; i < n; i++) {
            r = rotationVector(times(poses[i].R, transposed(arcore[i].R)));
            t = poses[i].p - arcore[i].p;
            e += dot(r, r) * turnPin + dot(t, t) * movePin;
        }
        for (int k = 0; k < 3; k++) e += lensK[k] * lensK[k] * lensPin[k];
        return e;
    };

    double damping = 1e-3;
    // s: beyond about this many pixels a sighting counts for less and less.
    for (double s : {30., 30., 15., 15., 8., 8., 4., 4., 2., 2., 1.5, 1.5, 1.5, 1.5}) {
        const double before = cost(s);
        const double scale = std::exp(lensK[0]), FX = lens0.fx * scale, FY = lens0.fy * scale;
        parallel(blocks, [&](int block) {
            for (size_t i = block * seen.size() / blocks; i < (block + 1) * seen.size() / blocks; i++) {
                const Sighting &q = seen[i];
                SightingJ &j = sj[i];
                const Mat &R = poses[q.photo].R;
                const Vec D = X[q.point] - poses[q.photo].p, c = turnBack(R, D);
                j.ok = c.z < -.02;
                if (!j.ok) continue;
                const double x = c.x / -c.z, y = c.y / c.z, r = x * x + y * y;
                const double g = 1 + lensK[1] * r + lensK[2] * r * r, slope = lensK[1] + 2 * lensK[2] * r;
                const double u = FX * g * x + lens0.cx - q.x, v = FY * g * y + lens0.cy - q.y;
                const double weight = 1 / std::sqrt(1 + (u * u + v * v) / (s * s));
                const double ux = FX * (g + 2 * x * x * slope), uy = FX * 2 * x * y * slope;
                const double vx = FY * 2 * x * y * slope, vy = FY * (g + 2 * y * y * slope);
                const double iz = 1 / -c.z, dx[3] = {iz, 0, x * iz}, dy[3] = {0, -iz, y * iz};
                for (int a = 0; a < 2; a++) {
                    Vec row; // by the point, in the world
                    for (int k = 0; k < 3; k++) {
                        const double d = a ? vx * dx[k] + vy * dy[k] : ux * dx[k] + uy * dy[k];
                        row = row + column(R, k) * d;
                    }
                    // The camera turns by w: X - p seems to turn by -w.
                    const Vec byTurn = cross(row, D);
                    for (int k = 0; k < 3; k++) {
                        j.point[a][k] = float(weight * row[k]);
                        j.camera[a][k] = float(weight * byTurn[k]);
                        j.camera[a][3 + k] = float(-weight * row[k]);
                    }
                }
                const double fx = weight * FX * x, fy = weight * FY * y;
                j.lens[0][0] = float(fx * g);
                j.lens[1][0] = float(fy * g);
                j.lens[0][1] = float(fx * r);
                j.lens[1][1] = float(fy * r);
                j.lens[0][2] = float(fx * r * r);
                j.lens[1][2] = float(fy * r * r);
                j.r[0] = float(weight * u);
                j.r[1] = float(weight * v);
            }
        });
        for (size_t i = 0; i < steps.size(); i++) {
            const Step &q = steps[i];
            StepJ &j = tj[i];
            std::memset(&j, 0, sizeof j);
            Vec r, t;
            const double weight = 1 / std::sqrt(1 + stepError(q, r, t) / 9);
            const Vec D = poses[q.b].p - poses[q.a].p;
            for (int k = 0; k < 3; k++) {
                j.r[k] = weight * r[k] / q.sigmaTurn;
                j.r[3 + k] = weight * t[k] / q.sigmaMove;
                const Vec byTurn = cross(column(poses[q.a].R, k), D);
                for (int l = 0; l < 3; l++) {
                    const double rb = poses[q.b].R.m[l][k], ra = poses[q.a].R.m[l][k];
                    j.b[k][l] = weight * rb / q.sigmaTurn;
                    j.a[k][l] = -j.b[k][l];
                    j.b[3 + k][3 + l] = weight * ra / q.sigmaMove;
                    j.a[3 + k][3 + l] = -j.b[3 + k][3 + l];
                    j.a[3 + k][l] = weight * byTurn[l] / q.sigmaMove;
                }
            }
        }

        for (int attempt = 0; attempt < 4; attempt++) {
            // Points: their own 3x3 blocks, inverted.
            std::vector<std::array<double, 9>> inverse(X.size());
            std::vector<Vec> pull(X.size());
            parallel(blocks, [&](int block) {
                for (size_t p = block * X.size() / blocks; p < (block + 1) * X.size() / blocks; p++) {
                    double A[9] = {}, b[3] = {};
                    for (int i : ofPoint[p]) {
                        const SightingJ &j = sj[i];
                        if (!j.ok) continue;
                        for (int a = 0; a < 2; a++)
                            for (int k = 0; k < 3; k++) {
                                b[k] -= double(j.point[a][k]) * j.r[a];
                                for (int l = 0; l < 3; l++) A[k * 3 + l] += double(j.point[a][k]) * j.point[a][l];
                            }
                    }
                    for (int k = 0; k < 3; k++) A[k * 4] = A[k * 4] * (1 + damping) + .1;
                    const double c0 = A[4] * A[8] - A[5] * A[7], c1 = A[5] * A[6] - A[3] * A[8], c2 = A[3] * A[7] - A[4] * A[6];
                    const double det = A[0] * c0 + A[1] * c1 + A[2] * c2;
                    inverse[p] = {c0 / det, (A[2] * A[7] - A[1] * A[8]) / det, (A[1] * A[5] - A[2] * A[4]) / det,
                                  c1 / det, (A[0] * A[8] - A[2] * A[6]) / det, (A[2] * A[3] - A[0] * A[5]) / det,
                                  c2 / det, (A[1] * A[6] - A[0] * A[7]) / det, (A[0] * A[4] - A[1] * A[3]) / det};
                    pull[p] = {b[0], b[1], b[2]};
                }
            });
            const auto solvePoint = [&](size_t p, Vec b) {
                const auto &v = inverse[p];
                return Vec{v[0] * b.x + v[1] * b.y + v[2] * b.z, v[3] * b.x + v[4] * b.y + v[5] * b.z, v[6] * b.x + v[7] * b.y + v[8] * b.z};
            };

            // Cameras: right-hand side, and the diagonal blocks as a preconditioner.
            std::vector<double> rhs(size), lensDiagonal(3), damp(size);
            std::vector<std::array<double, 36>> block(n);
            for (auto &b : block) b.fill(0);
            for (size_t i = 0; i < seen.size(); i++) {
                const SightingJ &j = sj[i];
                if (!j.ok) continue;
                const Vec z = solvePoint(seen[i].point, pull[seen[i].point]);
                const int c = seen[i].photo;
                for (int a = 0; a < 2; a++) {
                    const double r = -j.r[a] - (j.point[a][0] * z.x + j.point[a][1] * z.y + j.point[a][2] * z.z);
                    for (int k = 0; k < 6; k++) {
                        rhs[c * 6 + k] += j.camera[a][k] * r;
                        for (int l = 0; l < 6; l++) block[c][k * 6 + l] += double(j.camera[a][k]) * j.camera[a][l];
                    }
                    for (int k = 0; k < 3; k++) {
                        rhs[n * 6 + k] += j.lens[a][k] * r;
                        lensDiagonal[k] += double(j.lens[a][k]) * j.lens[a][k];
                    }
                }
            }
            for (size_t i = 0; i < steps.size(); i++) {
                const StepJ &j = tj[i];
                for (int a = 0; a < 6; a++)
                    for (int k = 0; k < 6; k++) {
                        rhs[steps[i].a * 6 + k] -= j.a[a][k] * j.r[a];
                        rhs[steps[i].b * 6 + k] -= j.b[a][k] * j.r[a];
                        for (int l = 0; l < 6; l++) {
                            block[steps[i].a][k * 6 + l] += j.a[a][k] * j.a[a][l];
                            block[steps[i].b][k * 6 + l] += j.b[a][k] * j.b[a][l];
                        }
                    }
            }
            for (int i = 0; i < n; i++) {
                const Vec r = rotationVector(times(poses[i].R, transposed(arcore[i].R))), t = poses[i].p - arcore[i].p;
                for (int k = 0; k < 3; k++) {
                    rhs[i * 6 + k] -= r[k] * turnPin;
                    rhs[i * 6 + 3 + k] -= t[k] * movePin;
                    block[i][k * 7] += turnPin;
                    block[i][(k + 3) * 7] += movePin;
                }
                for (int k = 0; k < 6; k++) {
                    damp[i * 6 + k] = damping * block[i][k * 7];
                    block[i][k * 7] += damp[i * 6 + k];
                }
            }
            for (int k = 0; k < 3; k++) {
                rhs[n * 6 + k] -= lensK[k] * lensPin[k];
                lensDiagonal[k] += lensPin[k];
                damp[n * 6 + k] = damping * lensDiagonal[k];
                lensDiagonal[k] += damp[n * 6 + k];
            }
            const auto precondition = [&](const std::vector<double> &r) {
                std::vector<double> z(size);
                for (int i = 0; i < n; i++) {
                    auto A = block[i];
                    double b[6];
                    std::copy_n(&r[i * 6], 6, b);
                    if (!solveSpd(A.data(), b, 6)) std::copy_n(&r[i * 6], 6, b);
                    std::copy_n(b, 6, &z[i * 6]);
                }
                for (int k = 0; k < 3; k++) z[n * 6 + k] = r[n * 6 + k] / lensDiagonal[k] * .2;
                return z;
            };
            const auto apply = [&](const std::vector<double> &x) {
                std::vector<std::vector<double>> part(blocks, std::vector<double>(size));
                parallel(blocks, [&](int bl) {
                    auto &y = part[bl];
                    std::vector<std::array<double, 2>> v;
                    for (size_t p = bl * X.size() / blocks; p < (bl + 1) * X.size() / blocks; p++) {
                        Vec sum;
                        v.clear();
                        for (int i : ofPoint[p]) {
                            const SightingJ &j = sj[i];
                            std::array<double, 2> q{0, 0};
                            if (j.ok)
                                for (int a = 0; a < 2; a++) {
                                    for (int k = 0; k < 6; k++) q[a] += j.camera[a][k] * x[seen[i].photo * 6 + k];
                                    for (int k = 0; k < 3; k++) q[a] += j.lens[a][k] * x[n * 6 + k];
                                    for (int k = 0; k < 3; k++) sum[k] += j.point[a][k] * q[a];
                                }
                            v.push_back(q);
                        }
                        const Vec z = solvePoint(p, sum);
                        size_t at = 0;
                        for (int i : ofPoint[p]) {
                            const SightingJ &j = sj[i];
                            const auto q = v[at++];
                            if (!j.ok) continue;
                            for (int a = 0; a < 2; a++) {
                                const double r = q[a] - (j.point[a][0] * z.x + j.point[a][1] * z.y + j.point[a][2] * z.z);
                                for (int k = 0; k < 6; k++) y[seen[i].photo * 6 + k] += j.camera[a][k] * r;
                                for (int k = 0; k < 3; k++) y[n * 6 + k] += j.lens[a][k] * r;
                            }
                        }
                    }
                });
                auto y = std::move(part[0]);
                for (int b = 1; b < blocks; b++)
                    for (int i = 0; i < size; i++) y[i] += part[b][i];
                for (size_t i = 0; i < steps.size(); i++) {
                    const StepJ &j = tj[i];
                    const int a0 = steps[i].a * 6, b0 = steps[i].b * 6;
                    for (int a = 0; a < 6; a++) {
                        double v = 0;
                        for (int k = 0; k < 6; k++) v += j.a[a][k] * x[a0 + k] + j.b[a][k] * x[b0 + k];
                        for (int k = 0; k < 6; k++) {
                            y[a0 + k] += j.a[a][k] * v;
                            y[b0 + k] += j.b[a][k] * v;
                        }
                    }
                }
                for (int i = 0; i < n * 6; i++) y[i] += (damp[i] + (i % 6 < 3 ? turnPin : movePin)) * x[i];
                for (int k = 0; k < 3; k++) y[n * 6 + k] += (damp[n * 6 + k] + lensPin[k]) * x[n * 6 + k];
                return y;
            };
            const auto inner = [&](const std::vector<double> &a, const std::vector<double> &b) {
                return std::inner_product(a.begin(), a.end(), b.begin(), 0.);
            };
            std::vector<double> x(size), r = rhs, z = precondition(r), p = z;
            double rz = inner(r, z);
            const double goal = 1e-6 * rz;
            for (int it = 0; it < 150 && rz > goal; it++) {
                const auto q = apply(p);
                const double pq = inner(p, q);
                if (!(pq > 0)) break;
                const double a = rz / pq;
                for (int i = 0; i < size; i++) {
                    x[i] += a * p[i];
                    r[i] -= a * q[i];
                }
                z = precondition(r);
                const double next = inner(r, z);
                for (int i = 0; i < size; i++) p[i] = z[i] + next / rz * p[i];
                rz = next;
            }

            const auto oldPoses = poses;
            const auto oldX = X;
            const double oldLens[3] = {lensK[0], lensK[1], lensK[2]};
            std::vector<Vec> byCameras(X.size());
            for (size_t i = 0; i < seen.size(); i++) {
                const SightingJ &j = sj[i];
                if (!j.ok) continue;
                for (int a = 0; a < 2; a++) {
                    double v = 0;
                    for (int k = 0; k < 6; k++) v += j.camera[a][k] * x[seen[i].photo * 6 + k];
                    for (int k = 0; k < 3; k++) v += j.lens[a][k] * x[n * 6 + k];
                    for (int k = 0; k < 3; k++) byCameras[seen[i].point][k] += j.point[a][k] * v;
                }
            }
            for (size_t q = 0; q < X.size(); q++) {
                Vec move = solvePoint(q, pull[q] - byCameras[q]);
                const double l = length(move);
                if (l > .5) move = move * (.5 / l);
                X[q] = X[q] + move;
            }
            for (int i = 0; i < n; i++) {
                const double *d = &x[i * 6];
                poses[i].R = times(rotation({d[0], d[1], d[2]}), poses[i].R);
                poses[i].p = poses[i].p + Vec{d[3], d[4], d[5]};
            }
            for (int k = 0; k < 3; k++) lensK[k] += x[n * 6 + k];
            if (cost(s) < before) {
                damping = std::max(1e-6, damping / 3);
                break;
            }
            poses = oldPoses;
            X = oldX;
            std::copy_n(oldLens, 3, lensK);
            damping = std::max(damping * 10, 1e-4);
        }
    }
}

// Each detail has one colour and each photo one gain per channel; the two are worked out in
// turn, trusting outliers (reflections, wrong matches, a lamp's own spot) less and less.
void Aligner::Impl::matchLight(const std::vector<Sighting> &seen, size_t points, Result &out) const {
    const int n = int(poses.size());
    const auto held = [](int point) { return point % kHoldOneIn == 0; };
    struct Sample {
        int photo, point;
        double v;
    };
    std::vector<std::array<double, 3>> gain(n, {0, 0, 0});
    std::vector<double> before, after;
    for (int q = 0; q < 3; q++) {
        std::vector<Sample> samples;
        for (const auto &s : seen) {
            const int c = s.rgb >> (16 - 8 * q) & 255;
            if (c > 12 && c < 243) samples.push_back({s.photo, s.point, std::log(double(c))});
        }
        std::vector<double> g(n), colour(points), sum, weight;
        const auto colours = [&](double soft) {
            sum.assign(points, 0);
            weight.assign(points, 0);
            for (const auto &s : samples) {
                const double e = s.v - g[s.photo] - colour[s.point], k = soft ? 1 / (1 + e * e / (soft * soft)) : 1;
                sum[s.point] += k * (s.v - g[s.photo]);
                weight[s.point] += k;
            }
            for (size_t p = 0; p < points; p++) colour[p] = weight[p] > 0 ? sum[p] / weight[p] : 0;
        };
        const auto spread = [&](std::vector<double> &to) {
            colours(0);
            colours(.1);
            colours(.1);
            for (const auto &s : samples)
                if (held(s.point)) to.push_back(std::fabs(s.v - g[s.photo] - colour[s.point]));
        };
        spread(before);
        std::fill(colour.begin(), colour.end(), 0);
        colours(0);
        for (int round = 0; round < 60; round++) {
            const double soft = round < 20 ? .4 : .15;
            sum.assign(n, 0);
            weight.assign(n, 0);
            for (const auto &s : samples) {
                if (held(s.point)) continue;
                const double e = s.v - colour[s.point], r = e - g[s.photo], k = 1 / (1 + r * r / (soft * soft));
                sum[s.photo] += k * e;
                weight[s.photo] += k;
            }
            // A photo with little to go by stays near where it was recorded.
            for (int i = 0; i < n; i++) g[i] = sum[i] / (weight[i] + 3);
            auto order = g;
            std::nth_element(order.begin(), order.begin() + n / 2, order.end());
            const double middle = order[n / 2];
            for (double &v : g) v -= middle;
            colours(soft);
        }
        for (double &v : g) v = std::clamp(v, -.7, .7);
        spread(after);
        for (int i = 0; i < n; i++) gain[i][q] = std::exp(-g[i]);
    }
    const auto median = [](std::vector<double> &v) {
        if (v.empty()) return 0.;
        std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
        return v[v.size() / 2];
    };
    out.colourBefore = median(before);
    out.colourAfter = median(after);
    if (out.colourAfter < .9 * out.colourBefore) out.light = std::move(gain);
}

Aligner::Aligner(int photos, int width, int height, Lens lens, int threads) : d(new Impl) {
    d->details.resize(photos);
    d->arcore.resize(photos);
    d->time.resize(photos);
    d->w = width;
    d->h = height;
    d->threads = std::max(1, threads);
    d->lens0 = lens;
    d->lensK[1] = lens.k1;
    d->lensK[2] = lens.k2;
    std::mt19937 rng(5);
    // Not std::normal_distribution, whose numbers differ between libraries.
    const auto spread = [&] {
        double s = 0;
        for (int i = 0; i < 12; i++) s += rng() / 4294967296.;
        return int8_t(std::clamp<long>(std::lround((s - 6) * 6.2), -14, 14));
    };
    for (int i = 0; i < kBits; i++) d->pattern.push_back({spread(), spread(), spread(), spread()});
}

Aligner::~Aligner() = default;

void Aligner::set(int i, const uint32_t *argb, const Pose &pose, double seconds) {
    d->details[i] = d->find(argb, pose);
    d->arcore[i] = pose;
    d->time[i] = seconds;
}

Result Aligner::solve(bool fitLens) {
    Result out;
    d->poses = d->arcore;
    out.poses = d->arcore;
    out.lens = d->lens0;
    auto pairs = d->choosePairs();
    d->parallel(int(pairs.size()), [&](int i) { d->match(pairs[i]); });
    int far = 0;
    for (auto &p : pairs)
        if (!p.matches.empty() && p.j - p.i >= kFar) p.held = far++ % kHoldOneIn == kHoldOneIn - 1;
    out.before = d->check(pairs);
    if (out.before.pairs < kMinHeld) return out;

    std::vector<Sighting> seen;
    std::vector<Vec> X;
    d->buildPoints(pairs, seen, X);
    if (X.size() < 100) return out;
    d->adjust(seen, X, fitLens);
    out.after = d->check(pairs);

    // Sightings that the solved positions agree with; the rest may be of something else.
    std::vector<Sighting> good;
    std::vector<int> agree(X.size());
    for (const auto &q : seen) {
        double uv[2];
        if (d->project(d->poses[q.photo], X[q.point], uv) && std::hypot(uv[0] - q.x, uv[1] - q.y) < 2) {
            good.push_back(q);
            agree[q.point]++;
        }
    }
    d->matchLight(good, X.size(), out);
    // Only a clear gain on pairs the solver never saw replaces ARCore's positions.
    if (!(out.after.within > out.before.within + .02 && out.after.medianPx < out.before.medianPx)) return out;

    out.improved = true;
    out.poses = d->poses;
    const double scale = std::exp(d->lensK[0]);
    out.lens.fx *= scale;
    out.lens.fy *= scale;
    out.lens.k1 = d->lensK[1];
    out.lens.k2 = d->lensK[2];
    for (size_t i = 0; i < d->poses.size(); i++) {
        out.movedM = std::max(out.movedM, length(d->poses[i].p - d->arcore[i].p));
        out.turnedDeg = std::max(out.turnedDeg, length(rotationVector(times(d->poses[i].R, transposed(d->arcore[i].R)))) / kDeg);
    }
    // Points that three photos or more agree on.
    for (const auto &q : good) {
        if (agree[q.point] < 3) continue;
        agree[q.point] = 0; // once each
        uint32_t rgb = 0;
        for (int k = 0; k < 3; k++) {
            const double c = (q.rgb >> (16 - 8 * k) & 255) * (out.light.empty() ? 1 : out.light[q.photo][k]);
            rgb = rgb << 8 | uint32_t(std::clamp(c, 0., 255.));
        }
        out.points.push_back({X[q.point], rgb});
    }
    return out;
}

} // namespace align
