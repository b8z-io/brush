#include "room.h"

#include <algorithm>
#include <cmath>
#include <cstdio>

namespace room {
namespace {

Vec operator-(Vec a, Vec b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
Vec operator*(Vec a, double s) { return {a.x * s, a.y * s, a.z * s}; }
double dot(Vec a, Vec b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
double length(Vec a) { return std::sqrt(dot(a, a)); }
constexpr double kDegrees = 180 / 3.14159265358979323846;

bool finite(Vec a) { return std::isfinite(a.x) && std::isfinite(a.y) && std::isfinite(a.z); }

// A x = b for a symmetric 3 by 3, by Cramer's rule.
bool solve3(const double A[3][3], Vec b, Vec &x) {
    const auto det = [](const double m[3][3]) {
        return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) +
               m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
    };
    const double d = det(A);
    if (!(std::abs(d) > 1e-12)) return false;
    for (int c = 0; c < 3; c++) {
        double m[3][3];
        for (int r = 0; r < 3; r++)
            for (int k = 0; k < 3; k++) m[r][k] = k == c ? b[r] : A[r][k];
        x[c] = det(m) / d;
    }
    return true;
}

// The room as a box: where its front left corner is, which way is right, and its sizes.
// Four corners found one by one are each uncertain in depth; as one box they hold each other in place.
struct Fit {
    double v[6]; // x and z of the front left corner, turn, width, length, height of the ceiling

    Vec corner(int i) const {
        const double across = i == 1 || i == 2 ? v[3] : 0, along = i >= 2 ? v[4] : 0;
        const double c = std::cos(v[2]), s = std::sin(v[2]);
        return {v[0] + across * c - along * s, v[5], v[1] + across * s + along * c};
    }
};

Vec miss(const Sight &s, Vec at) {
    const Vec to = at - s.from;
    return to - s.dir * (dot(to, s.dir) / dot(s.dir, s.dir));
}

void refine(Fit &fit, const std::vector<Sight> (&sights)[4]) {
    for (int round = 0; round < 10; round++) {
        double A[6][7] = {};
        for (int i = 0; i < 4; i++)
            for (const Sight &s : sights[i]) {
                const Vec at = fit.corner(i), r = miss(s, at);
                const double weight = 1 / std::pow(std::max(0.2, length(at - s.from)), 2);
                Vec J[6];
                for (int k = 0; k < 6; k++) {
                    Fit moved = fit;
                    moved.v[k] += 1e-5;
                    J[k] = (miss(s, moved.corner(i)) - r) * 1e5;
                }
                for (int a = 0; a < 6; a++) {
                    for (int b = 0; b < 6; b++) A[a][b] += weight * dot(J[a], J[b]);
                    A[a][6] -= weight * dot(J[a], r);
                }
            }
        for (int a = 0; a < 6; a++) {
            int best = a;
            for (int r = a + 1; r < 6; r++)
                if (std::abs(A[r][a]) > std::abs(A[best][a])) best = r;
            if (!(std::abs(A[best][a]) > 1e-9)) return;
            std::swap(A[a], A[best]);
            for (int r = 0; r < 6; r++) {
                if (r == a) continue;
                const double f = A[r][a] / A[a][a];
                for (int k = a; k < 7; k++) A[r][k] -= f * A[a][k];
            }
        }
        double step = 0;
        for (int a = 0; a < 6; a++) {
            const double d = A[a][6] / A[a][a];
            fit.v[a] += d;
            step = std::max(step, std::abs(d));
        }
        if (step < 1e-9) return;
    }
}

// A direction on the floor.
struct Flat {
    double x = 0, z = 0;
};

} // namespace

Mark meet(const std::vector<Sight> &sights) {
    Mark mark;
    if (sights.size() < 2) return mark;
    std::vector<Vec> dir;
    for (const Sight &s : sights) {
        const double l = length(s.dir);
        if (!finite(s.from) || !finite(s.dir) || l < 1e-6) return mark;
        dir.push_back(s.dir * (1 / l));
    }
    for (size_t i = 0; i < dir.size(); i++)
        for (size_t j = 0; j < i; j++)
            mark.angle = std::max(mark.angle, std::acos(std::clamp(dot(dir[i], dir[j]), -1.0, 1.0)) * kDegrees);
    // The point nearest all lines. A hand shakes by an angle, so a line from further off counts for less.
    std::vector<double> weight(sights.size(), 1);
    for (int round = 0; round < 4; round++) {
        double A[3][3] = {};
        Vec b;
        for (size_t i = 0; i < sights.size(); i++) {
            for (int r = 0; r < 3; r++)
                for (int c = 0; c < 3; c++) {
                    const double p = weight[i] * ((r == c) - dir[i][r] * dir[i][c]);
                    A[r][c] += p;
                    b[r] += p * sights[i].from[c];
                }
        }
        if (!solve3(A, b, mark.at)) return mark;
        for (size_t i = 0; i < sights.size(); i++)
            weight[i] = 1 / std::pow(std::max(0.2, length(mark.at - sights[i].from)), 2);
    }
    mark.ok = true;
    for (size_t i = 0; i < sights.size(); i++) {
        const Vec to = mark.at - sights[i].from;
        const double along = dot(to, dir[i]);
        mark.ok = mark.ok && along > 0.1;
        mark.off = std::max(mark.off, length(to - dir[i] * along));
    }
    return mark;
}

Room solve(const Scan &scan) {
    Room room;
    Vec c[4];
    for (int i = 0; i < 4; i++) {
        const Mark m = meet(scan.corner[i]);
        if (!m.ok) {
            room.problem = "The lines to one of the corners do not meet. Mark the corners again.";
            return room;
        }
        c[i] = m.at;
    }
    const auto flat = [](Vec v) { return Flat{v.x, v.z}; };
    const auto size = [](Flat f) { return std::hypot(f.x, f.z); };
    const Flat front = flat(c[1] - c[0]), back = flat(c[2] - c[3]);
    const Flat leftWall = flat(c[3] - c[0]), rightWall = flat(c[2] - c[1]);
    if (std::min({size(front), size(back), size(leftWall), size(rightWall)}) < 0.5) {
        room.problem = "Two corners are in the same place.";
        return room;
    }
    // Facing the front wall with y up, right crosses into behind; the other way round is a mirror image.
    if (front.x * leftWall.z - front.z * leftWall.x <= 0 || back.x * rightWall.z - back.z * rightWall.x <= 0) {
        room.problem = "The corners were not marked in order: front left, front right, back right, back left, facing the speakers.";
        return room;
    }
    // Right, as all four walls have it: the side walls turned a quarter.
    Flat right{front.x + back.x + leftWall.z + rightWall.z, front.z + back.z - leftWall.x - rightWall.x};
    const double l = size(right);
    right = {right.x / l, right.z / l};
    const Vec middle = (c[0] - c[1]) * .25 - (c[1] - c[0]) * .25; // halfway back along the front wall
    const double wide = (size(front) + size(back)) / 2, deep = (size(leftWall) + size(rightWall)) / 2;
    Fit fit{{c[1].x + middle.x - right.x * wide / 2, c[1].z + middle.z - right.z * wide / 2, std::atan2(right.z, right.x), wide, deep,
             (c[0].y + c[1].y + c[2].y + c[3].y) / 4}};
    refine(fit, scan.corner);
    right = {std::cos(fit.v[2]), std::sin(fit.v[2])};
    const Flat behind{-right.z, right.x};
    const auto across = [&](Vec v) { return v.x * right.x + v.z * right.z; };
    const auto along = [&](Vec v) { return v.x * behind.x + v.z * behind.z; };

    const double x0 = across(fit.corner(0)), y0 = along(fit.corner(0));
    room.width = fit.v[3];
    room.length = fit.v[4];
    room.height = fit.v[5] - scan.floor;
    if (!std::isfinite(room.width + room.length + room.height) || room.height < 1.5) {
        room.problem = "The ceiling came out too close to the floor. Mark the floor and the corners again.";
        return room;
    }
    if (std::min(room.width, room.length) < 1 || std::max(room.width, room.length) > 30 || room.height > 12) {
        room.problem = "That is not the size of a room. Mark the corners again.";
        return room;
    }
    const auto place = [&](Vec v) { return Vec{across(v) - x0, along(v) - y0, v.y - scan.floor}; };

    for (int i = 0; i < 4; i++)
        for (const Sight &s : scan.corner[i]) room.cornerError = std::max(room.cornerError, length(miss(s, fit.corner(i))));
    for (const auto &[wall, wanted] : {std::pair{front, right}, {back, right}, {leftWall, behind}, {rightWall, behind}}) {
        const double cosine = (wall.x * wanted.x + wall.z * wanted.z) / size(wall);
        room.skew = std::max(room.skew, std::acos(std::clamp(cosine, -1.0, 1.0)) * kDegrees);
    }

    const Vec walls{room.width, room.length, room.height};
    const auto inside = [&](Vec v) {
        for (int k = 0; k < 3; k++) v[k] = std::clamp(v[k], 0.0, walls[k]);
        return v;
    };
    room.left = inside(place(scan.left));
    room.right = inside(place(scan.right));
    room.seat = inside(place(scan.seat));
    for (const Thing &thing : scan.things) {
        const Vec a = inside(place(thing.a)), b = inside(place(thing.b));
        Vec low, high;
        for (int k = 0; k < 3; k++) {
            low[k] = std::min(a[k], b[k]);
            high[k] = std::max(a[k], b[k]);
        }
        int thin = -1;
        if (thing.shape == Top) thin = 2;
        if (thing.shape == Upright) thin = high.x - low.x < high.y - low.y ? 0 : 1;
        if (thin >= 0) low[thin] = high[thin] = (low[thin] + high[thin]) / 2;
        if (thing.shape == Box) {
            high.z = (a.z + b.z) / 2;
            low.z = 0;
        }
        room.things.push_back({thing.name, thing.soft, low, high - low});
    }
    return room;
}

std::string toFile(const Room &room) {
    std::string out;
    const auto number = [](double v) {
        char text[32];
        std::snprintf(text, sizeof text, "%.3f", v == 0 ? 0.0 : v);
        return std::string(text);
    };
    const auto point = [&](Vec v) { return "[" + number(v.x) + ", " + number(v.y) + ", " + number(v.z) + "]"; };
    const auto text = [](const std::string &s) {
        std::string quoted = "\"";
        for (const char ch : s) {
            if (ch == '"' || ch == '\\') quoted += '\\';
            if (static_cast<unsigned char>(ch) >= 0x20) quoted += ch;
        }
        return quoted + "\"";
    };
    out += "{\"recurve_room\": 1, \"width\": " + number(room.width) + ", \"length\": " + number(room.length) +
           ", \"height\": " + number(room.height) + ",\n \"left\": " + point(room.left) + ", \"right\": " + point(room.right) +
           ", \"seat\": " + point(room.seat) + ",\n \"things\": [";
    for (size_t i = 0; i < room.things.size(); i++) {
        const Panel &p = room.things[i];
        out += std::string(i ? ",\n  " : "") + "{\"name\": " + text(p.name) + ", \"corner\": " + point(p.corner) +
               ", \"size\": " + point(p.size) + ", \"soft\": " + (p.soft ? "true" : "false") + "}";
    }
    out += "],\n \"measured\": {\"by\": \"Splat Studio\", \"corners_within_m\": " + number(room.cornerError) +
           ", \"out_of_square_deg\": " + number(room.skew) + "}}\n";
    return out;
}

} // namespace room
