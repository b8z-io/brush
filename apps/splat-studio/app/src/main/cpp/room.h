// The size of a room and what stands in it, from aiming the phone at its corners.
//
// A point is found by aiming at it from two places and seeing where the two lines meet. That needs
// no texture and no depth, so bare walls and corners behind furniture are no trouble: only ARCore's
// idea of where the phone is. Kept free of Android so it can be tested anywhere.
#pragma once

#include <string>
#include <vector>

#include "align.h"

namespace room {

using align::Vec;

// Looking from `from` along `dir`, in ARCore's world: metres, y up.
struct Sight {
    Vec from, dir;
};

struct Mark {
    Vec at;
    double off = 0;   // metres by which the lines miss each other
    double angle = 0; // widest angle between two of the lines, degrees
    bool ok = false;  // false when they do not meet in front of the phone
};

Mark meet(const std::vector<Sight> &sights);

enum Shape {
    Top = 0,     // level panel: a table
    Upright = 1, // panel standing or hanging: a TV, a window
    Box = 2,     // from the floor up: a sofa, a cabinet
};

struct Thing {
    std::string name;
    bool soft = false;
    Shape shape = Top;
    Vec a, b; // opposite corners: of the panel, or of a box's top
};

struct Scan {
    double floor = 0; // height of the floor
    // Where walls and ceiling meet, facing the speakers: front left, front right, back right, back left.
    std::vector<Sight> corner[4];
    Vec left, right, seat;
    std::vector<Thing> things;
};

struct Panel {
    std::string name;
    bool soft = false;
    Vec corner, size;
};

// As Recurve has it: x from the left wall, y from the wall in front, z from the floor.
struct Room {
    std::string problem; // why it cannot be a room; empty when it can
    double width = 0, length = 0, height = 0;
    Vec left, right, seat;
    std::vector<Panel> things;
    double cornerError = 0; // furthest a line of sight passes from its corner of the box, metres
    double skew = 0;        // how far from square the corners are when each is found by itself, degrees
};

Room solve(const Scan &scan);

// Recurve's room file.
std::string toFile(const Room &room);

} // namespace room
