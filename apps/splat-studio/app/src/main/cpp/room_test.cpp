// Sights made-up rooms from made-up places with an unsteady hand, and measures them.
//   g++ -O2 -std=c++17 room.cpp room_test.cpp -o room_test && ./room_test [file to write]
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <random>

#include "room.h"

using namespace room;

namespace {
int failures = 0;
void check(bool ok, const char *what) {
    std::printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    failures += !ok;
}

struct World {
    double width, length, height, turn, x, y, z; // the room, and where ARCore happened to start
    // From the room's own numbers (as Recurve has them) to ARCore's world.
    Vec at(Vec r) const {
        const double c = std::cos(turn), s = std::sin(turn);
        return {x + c * r.x - s * r.y, y + r.z, z + s * r.x + c * r.y};
    }
};

std::mt19937 rng(1);
double normal(double sigma) { return std::normal_distribution<double>(0, sigma)(rng); }

std::vector<Sight> look(const World &w, Vec target, Vec eye1, Vec eye2, double shakeDeg, double driftM) {
    std::vector<Sight> sights;
    for (const Vec eye : {eye1, eye2}) {
        const Vec from = w.at(eye), to = w.at(target);
        Vec d{to.x - from.x, to.y - from.y, to.z - from.z};
        const double l = std::sqrt(d.x * d.x + d.y * d.y + d.z * d.z), s = l * shakeDeg / 57.29578;
        d = {d.x + normal(s), d.y + normal(s), d.z + normal(s)};
        sights.push_back({{from.x + normal(driftM), from.y + normal(driftM), from.z + normal(driftM)}, d});
    }
    return sights;
}

Vec aim(const World &w, Vec target, Vec eye1, Vec eye2, double shakeDeg, double driftM) {
    const Mark m = meet(look(w, target, eye1, eye2, shakeDeg, driftM));
    if (!m.ok) std::printf("lines did not meet\n");
    return m.at;
}

struct Truth {
    World w;
    Vec left, right, seat;
};

Scan sight(const Truth &t, double shake, double drift, double *angle = nullptr) {
    const World &w = t.w;
    Scan s;
    s.floor = w.at({0, 0, 0}).y + normal(drift);
    const Vec corners[4] = {{0, 0, w.height}, {w.width, 0, w.height}, {w.width, w.length, w.height}, {0, w.length, w.height}};
    for (int i = 0; i < 4; i++) {
        // From along one of its walls, then along the other. The app insists on 40 degrees between them.
        const Vec c = corners[i];
        const Vec one{c.x < w.width / 2 ? w.width - .5 : .5, std::abs(c.y - .5), 1.5}, two{std::abs(c.x - .5), c.y < w.length / 2 ? w.length - .5 : .5, 1.5};
        s.corner[i] = look(w, c, one, two, shake, drift);
        if (angle) *angle = std::min(*angle, meet(s.corner[i]).angle);
    }
    const Vec a{.3, 1.7, 1.4}, b{w.width - .3, 1.7, 1.4};
    s.left = aim(w, t.left, a, b, shake, drift);
    s.right = aim(w, t.right, a, b, shake, drift);
    s.seat = w.at(t.seat);
    s.things = {{"coffee table", false, Top, aim(w, {.5, .6, .45}, a, b, shake, drift), aim(w, {1.4, 1.1, .45}, a, b, shake, drift)},
                {"TV", false, Upright, aim(w, {.6, .1, 1.3}, a, b, shake, drift), aim(w, {1.5, .1, .8}, a, b, shake, drift)},
                {"window", false, Upright, aim(w, {0, .5, 1}, b, {w.width - .3, .4, 1.4}, shake, drift), aim(w, {0, 1.5, 2}, b, {w.width - .3, .4, 1.4}, shake, drift)},
                {"sofa", true, Box, aim(w, {.3, w.length - .5, .8}, {.3, .5, 1.5}, {w.width - .3, .5, 1.5}, shake, drift),
                 aim(w, {1.7, w.length, .8}, {.3, .5, 1.5}, {w.width - .3, .5, 1.5}, shake, drift)}};
    return s;
}

double apart(Vec a, Vec b) { return std::sqrt(std::pow(a.x - b.x, 2) + std::pow(a.y - b.y, 2) + std::pow(a.z - b.z, 2)); }
double near(double a, double b, double by) { return std::abs(a - b) < by; }
} // namespace

int main(int argc, char **argv) {
    const Truth small{{2.1, 2.2, 2.4, 2.3, 1, -1.4, -3}, {.4, .3, 1.1}, {1.7, .35, 1.1}, {1.05, 1.5, 1.15}};
    {
        const Room r = solve(sight(small, 0, 0));
        check(r.problem.empty() && near(r.width, 2.1, 1e-6) && near(r.length, 2.2, 1e-6) && near(r.height, 2.4, 1e-6), "a steady hand gives the room exactly");
        check(apart(r.left, small.left) < 1e-6 && apart(r.right, small.right) < 1e-6 && apart(r.seat, small.seat) < 1e-6, "speakers and seat are where they are, left on the left");
        check(r.cornerError < 1e-6 && r.skew < 1e-4, "and reports no error");
        check(r.things.size() == 4 && apart(r.things[0].corner, {.5, .6, .45}) < 1e-6 && apart(r.things[0].size, {.9, .5, 0}) < 1e-6, "a table is level");
        check(apart(r.things[1].corner, {.6, .1, .8}) < 1e-6 && apart(r.things[1].size, {.9, 0, .5}) < 1e-6, "a TV faces the seat");
        check(apart(r.things[2].corner, {0, .5, 1}) < 1e-6 && apart(r.things[2].size, {0, 1, 1}) < 1e-6, "a window lies in the side wall");
        check(apart(r.things[3].corner, {.3, 1.7, 0}) < 1e-6 && apart(r.things[3].size, {1.4, .5, .8}) < 1e-6 && r.things[3].soft, "a sofa stands on the floor and is soft");
        if (argc > 1) {
            FILE *f = std::fopen(argv[1], "w");
            if (!f) return 1;
            std::fputs(toFile(r).c_str(), f);
            std::fclose(f);
        }
    }
    for (const auto &[name, w, l] : {std::tuple{"2.1 x 2.2 m", 2.1, 2.2}, {"3.4 x 4.3 m", 3.4, 4.3}, {"5 x 7 m", 5.0, 7.0}}) {
        std::vector<double> size, speaker, reported;
        double angle = 180;
        for (int i = 0; i < 2000; i++) {
            Truth t = small;
            t.w.width = w;
            t.w.length = l;
            t.w.turn = i * .01;
            t.right = {w - .4, .35, 1.1};
            const Room r = solve(sight(t, .4, .01, &angle));
            if (!r.problem.empty()) { size.push_back(9); continue; }
            size.push_back(std::max({std::abs(r.width - w), std::abs(r.length - l), std::abs(r.height - 2.4)}));
            speaker.push_back(std::max(apart(r.left, t.left), apart(r.right, t.right)));
            reported.push_back(r.cornerError);
        }
        for (auto *v : {&size, &speaker, &reported}) std::sort(v->begin(), v->end());
        std::printf("     %s, 0.4 deg of shake, 1 cm of drift, lines crossing at %.0f deg or more: sizes within %.1f cm half the time, %.1f cm 95%%; speakers %.1f, %.1f cm; lines miss by %.1f, %.1f cm\n",
                    name, angle, 100 * size[size.size() / 2], 100 * size[size.size() * 95 / 100], 100 * speaker[speaker.size() / 2],
                    100 * speaker[speaker.size() * 95 / 100], 100 * reported[reported.size() / 2], 100 * reported[reported.size() * 95 / 100]);
        check(size[size.size() * 95 / 100] < .03 + .01 * l, "a shaky hand still gives a useful size");
    }
    {
        Scan s = sight(small, 0, 0);
        std::swap(s.corner[0], s.corner[1]);
        std::swap(s.corner[2], s.corner[3]);
        check(!solve(s).problem.empty(), "a mirrored room is refused");
        s = sight(small, 0, 0);
        std::swap(s.corner[1], s.corner[2]);
        check(!solve(s).problem.empty(), "corners out of order are refused");
        s = sight(small, 0, 0);
        s.corner[1] = s.corner[0];
        check(!solve(s).problem.empty(), "the same corner twice is refused");
        s = sight(small, 0, 0);
        s.floor += 1.5;
        check(!solve(s).problem.empty(), "a table marked as the floor is refused");
        s = sight(small, 0, 0);
        for (Sight &one : s.corner[2]) one.from.x += .4;
        check(solve(s).cornerError > .1, "one bad corner shows in the error");
    }
    check(!meet({{{0, 0, 0}, {0, 0, -1}}, {{1, 0, 0}, {.5, 0, -1}}}).ok, "lines that meet behind the phone are refused");
    check(!meet({{{0, 0, 0}, {0, 0, -1}}, {{1, 0, 0}, {0, 0, -1}}}).ok, "lines side by side never meet");
    check(!meet({{{0, 0, 0}, {0, 0, -1}}}).ok, "one line is not a point");
    std::printf("%d failed\n", failures);
    return failures != 0;
}
