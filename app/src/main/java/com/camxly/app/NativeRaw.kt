package com.camxly.app

import java.nio.ByteBuffer

/** Bridge to the C++ multi-frame RAW engine (src/main/cpp). */
object NativeRaw {
    val loaded: Boolean = runCatching { System.loadLibrary("raw_engine") }.isSuccess

    /**
     * Returns the number of frames merged, or a negative error code
     * (-10 = out of memory); the count includes 1 for an HDR short frame that was blended in.
     */
    @JvmStatic
    external fun process(
        frames: Array<ByteBuffer>, n: Int, w: Int, h: Int, rowStrideBytes: Int, cfa: Int,
        black: IntArray, white: Int, neutral: FloatArray, fm: FloatArray?, shade: FloatArray?,
        sgw: Int, sgh: Int, x0: Int, y0: Int, cw: Int, ch: Int, scale: Int,
        ev: Float, sharpen: Float, toneMap: Int, minFrames: Int,
        noiseS: Float, noiseO: Float, denoise: Float, gamut: Int, look: Int, gains: FloatArray?,
        out: ByteBuffer, refOut: IntArray, gainOut: ByteBuffer?,
    ): Int
}
