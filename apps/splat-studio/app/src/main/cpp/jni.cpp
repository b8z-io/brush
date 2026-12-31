// Align.kt's way into align.cpp.
#include <jni.h>

#include <algorithm>
#include <exception>
#include <vector>

#include "align.h"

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
