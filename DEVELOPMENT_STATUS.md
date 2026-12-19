# DEVELOPMENT_STATUS (2.10.0)

Done and verified here:
- Native C++ engine changes compile clean (g++ -Wall -Wextra) and pass the host test (tools/host-test) with AddressSanitizer/UBSan: 6-frame merge, 2x grid with tone map, sRGB and P3 paths. Denoise Std: flat-area RMS error 2.13 -> 0.89, PSNR 35.10 -> 35.81 dB; detail regions not degraded.
- JNI file syntax-checks against the JDK jni.h.

- HDR+ host test (tools/host-test/hdr_test.cpp, ASan/UBSan clean): highlight ramp luma 187->188 (flat) without the short frame, 202->224 with it; correlation with true ramp 0.99. Earlier denoise results unchanged.

- Gain map host test: with the short frame the boost rises across the highlight ramp (61, 77, 94 of 255); long-only stays flat (59-60). Native code compiles clean.

2.9.0 changes (thermal/memory guard, capture log) are Kotlin only and uncompiled here.

- Looks host test (ASan/UBSan clean): Natural unchanged, Rich/Film monotonic, grey tint <= 3/255; denoise and HDR+ regressions unchanged.

Not verifiable in the build sandbox (no Android SDK / Kotlin compiler / device):
- Kotlin changes in ComputeCamera.kt and ComputeScreen.kt were re-read carefully but not compiled. The GitHub Actions build is the first real compile.
- On-device behaviour (Night+ shutter limits, ICC-tagged P3 JPEG, EXIF write) needs a test on the Edge 70.
