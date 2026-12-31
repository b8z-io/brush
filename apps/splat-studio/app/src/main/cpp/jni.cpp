// Align.kt's way into align.cpp, and RoomMath.kt's into room.cpp.
#include <jni.h>

#include <algorithm>
#include <exception>
#include <string>
#include <vector>

#include "align.h"
#include "room.h"

namespace {

void fail(JNIEnv *env, const char *why) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), why);
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_io_b8z_splatstudio_Align_create(
    JNIEnv *, jobject, jint photos, jint w, jint h, jdouble fx, jdouble fy, jdouble cx, jdouble cy, jint threads) {
    align::Lens lens;
    lens.fx = fx;
    lens.fy = fy;
    lens.cx = cx;
    lens.cy = cy;
    return reinterpret_cast<jlong>(new align::Aligner(photos, w, h, lens, threads));
}

// pose: camera to world, three rows of four.
extern "C" JNIEXPORT void JNICALL Java_io_b8z_splatstudio_Align_set(
    JNIEnv *env, jobject, jlong handle, jint i, jintArray argb, jdoubleArray pose, jdouble seconds) {
    double m[12];
    env->GetDoubleArrayRegion(pose, 0, 12, m);
    align::Pose p;
    for (int r = 0; r < 3; r++) {
        for (int c = 0; c < 3; c++) p.R.m[r][c] = m[r * 4 + c];
        p.p[r] = m[r * 4 + 3];
    }
    jint *pixels = env->GetIntArrayElements(argb, nullptr);
    if (!pixels) return;
    try {
        reinterpret_cast<align::Aligner *>(handle)->set(i, reinterpret_cast<uint32_t *>(pixels), p, seconds);
    } catch (const std::exception &e) {
        fail(env, e.what());
    }
    env->ReleaseIntArrayElements(argb, pixels, JNI_ABORT);
}

// improved, pairs held back, share close before and after, metres and degrees moved, whether the
// light was matched, difference in colour before and after; then for each photo its pose (twelve
// numbers), then for each photo its light (three); then x y z rgb for each point.
extern "C" JNIEXPORT jdoubleArray JNICALL Java_io_b8z_splatstudio_Align_solve(JNIEnv *env, jobject, jlong handle) {
    try {
        const align::Result r = reinterpret_cast<align::Aligner *>(handle)->solve();
        std::vector<double> out{double(r.improved), double(r.before.pairs), r.before.within, r.after.within,
                                r.movedM, r.turnedDeg, double(!r.light.empty()), r.colourBefore, r.colourAfter};
        for (const auto &p : r.poses)
            for (int k = 0; k < 3; k++) {
                out.insert(out.end(), p.R.m[k], p.R.m[k] + 3);
                out.push_back(p.p[k]);
            }
        for (size_t i = 0; i < r.poses.size(); i++)
            for (int k = 0; k < 3; k++) out.push_back(r.light.empty() ? 1 : r.light[i][k]);
        for (const auto &p : r.points) out.insert(out.end(), {p.at.x, p.at.y, p.at.z, double(p.rgb)});
        jdoubleArray a = env->NewDoubleArray(jsize(out.size()));
        if (a) env->SetDoubleArrayRegion(a, 0, jsize(out.size()), out.data());
        return a;
    } catch (const std::exception &e) {
        fail(env, e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL Java_io_b8z_splatstudio_Align_free(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<align::Aligner *>(handle);
}

namespace {

std::vector<double> doubles(JNIEnv *env, jdoubleArray a) {
    std::vector<double> v(size_t(env->GetArrayLength(a)));
    env->GetDoubleArrayRegion(a, 0, jsize(v.size()), v.data());
    return v;
}

// Six numbers for each: where from, which way.
std::vector<room::Sight> sights(const std::vector<double> &v) {
    std::vector<room::Sight> out;
    for (size_t i = 0; i + 6 <= v.size(); i += 6) out.push_back({{v[i], v[i + 1], v[i + 2]}, {v[i + 3], v[i + 4], v[i + 5]}});
    return out;
}

} // namespace

// Gives x, y, z, how far the lines miss, the angle between them, and 1 if they meet.
extern "C" JNIEXPORT jdoubleArray JNICALL Java_io_b8z_splatstudio_RoomMath_meet(JNIEnv *env, jobject, jdoubleArray lines) {
    const room::Mark m = room::meet(sights(doubles(env, lines)));
    const double out[6] = {m.at.x, m.at.y, m.at.z, m.off, m.angle, double(m.ok)};
    jdoubleArray a = env->NewDoubleArray(6);
    if (a) env->SetDoubleArrayRegion(a, 0, 6, out);
    return a;
}

// corners: four arrays of sights. points: left, right, seat. things: shape, soft and two corners each.
// Gives the room file, or "!" and what is wrong.
extern "C" JNIEXPORT jstring JNICALL Java_io_b8z_splatstudio_RoomMath_solve(
    JNIEnv *env, jobject, jdouble floor, jobjectArray corners, jdoubleArray points, jobjectArray names, jdoubleArray things) {
    room::Scan scan;
    scan.floor = floor;
    for (int i = 0; i < 4; i++) {
        auto lines = static_cast<jdoubleArray>(env->GetObjectArrayElement(corners, i));
        scan.corner[i] = sights(doubles(env, lines));
        env->DeleteLocalRef(lines);
    }
    const std::vector<double> p = doubles(env, points), t = doubles(env, things);
    if (p.size() != 9 || t.size() != 8 * size_t(env->GetArrayLength(names))) {
        fail(env, "wrong number of points");
        return nullptr;
    }
    scan.left = {p[0], p[1], p[2]};
    scan.right = {p[3], p[4], p[5]};
    scan.seat = {p[6], p[7], p[8]};
    for (size_t i = 0; i < t.size(); i += 8) {
        auto name = static_cast<jstring>(env->GetObjectArrayElement(names, jsize(i / 8)));
        const char *text = env->GetStringUTFChars(name, nullptr);
        if (!text) return nullptr;
        scan.things.push_back({text, t[i + 1] != 0, room::Shape(int(t[i])), {t[i + 2], t[i + 3], t[i + 4]}, {t[i + 5], t[i + 6], t[i + 7]}});
        env->ReleaseStringUTFChars(name, text);
        env->DeleteLocalRef(name);
    }
    const room::Room room = room::solve(scan);
    return env->NewStringUTF((room.problem.empty() ? room::toFile(room) : "!" + room.problem).c_str());
}
