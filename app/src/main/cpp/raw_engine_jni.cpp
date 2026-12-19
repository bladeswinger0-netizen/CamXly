#include <jni.h>
#include <new>
#include <vector>
#include "e70_core.h"

extern "C" JNIEXPORT jint JNICALL
Java_com_camxly_app_NativeRaw_process(
    JNIEnv* env, jclass, jobjectArray frames, jint n, jint w, jint h, jint rowStrideBytes, jint cfa,
    jintArray black, jint white, jfloatArray neutral, jfloatArray fm, jfloatArray shade, jint sgw, jint sgh,
    jint x0, jint y0, jint cw, jint ch, jint scale, jfloat ev, jfloat sharpen, jint toneMap, jint minFrames,
    jfloat noiseS, jfloat noiseO, jfloat denoise, jint gamut, jint look, jfloatArray gains,
    jobject out, jintArray refOut, jobject gainOut) {
    if (!frames || !black || !neutral || !out) return -20;
    std::vector<const uint16_t*> ptrs((size_t)n);
    for (int i = 0; i < n; i++) {
        jobject b = env->GetObjectArrayElement(frames, i);
        void* a = b ? env->GetDirectBufferAddress(b) : nullptr;
        if (!a) return -21;
        ptrs[(size_t)i] = reinterpret_cast<const uint16_t*>(a);
    }
    auto* o = static_cast<uint8_t*>(env->GetDirectBufferAddress(out));
    if (!o) return -22;
    e70::Params p{};
    p.w = w; p.h = h; p.rowStride = rowStrideBytes / 2; p.cfa = cfa;
    jint bl[4];
    env->GetIntArrayRegion(black, 0, 4, bl);
    for (int i = 0; i < 4; i++) p.black[i] = bl[i];
    p.white = white;
    env->GetFloatArrayRegion(neutral, 0, 3, p.neutral);
    if (fm) { env->GetFloatArrayRegion(fm, 0, 9, p.fm); p.hasFm = 1; }
    std::vector<float> sh;
    if (shade && sgw > 1 && sgh > 1) {
        sh.resize((size_t)sgw * sgh * 4);
        env->GetFloatArrayRegion(shade, 0, (jsize)sh.size(), sh.data());
        p.shade = sh.data(); p.sgw = sgw; p.sgh = sgh;
    }
    p.x0 = x0; p.y0 = y0; p.cw = cw; p.ch = ch; p.scale = scale;
    p.evBias = ev; p.sharpen = sharpen; p.toneMap = toneMap; p.minFrames = minFrames;
    std::vector<float> gn;
    if (gains) {
        gn.resize((size_t)n);
        env->GetFloatArrayRegion(gains, 0, n, gn.data());
        p.frameGain = gn.data();
    }
    if (gainOut) p.gainOut = static_cast<uint8_t*>(env->GetDirectBufferAddress(gainOut));
    p.noiseS = noiseS; p.noiseO = noiseO; p.denoise = denoise; p.gamut = gamut; p.look = look;
    int ref = 0;
    int used;
    try {
        used = e70::process(ptrs.data(), n, p, o, &ref);
    } catch (const std::bad_alloc&) {
        return -10;
    } catch (...) {
        return -11;
    }
    if (refOut) env->SetIntArrayRegion(refOut, 0, 1, &ref);
    return used;
}
