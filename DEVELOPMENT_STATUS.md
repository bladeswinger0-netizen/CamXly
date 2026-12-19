# DEVELOPMENT_STATUS (FINAL, 2.11.0, versionCode 7)

## Delivered in this session (all in RAW+ Compute unless noted)
- 2.6.0 Noise-model merge weights, edge-aware chroma denoise, noise-adaptive luma smoothing, Display P3 output with ICC, Night+ longer OIS shutter, JPEG q100 plus EXIF.
- 2.7.0 HDR+: -2 EV short frame aligned and blended into clipped highlights.
- 2.8.0 Ultra HDR gain map; CameraX 1.5.1 -> 1.6.2 (Android 17 bindToLifecycle crash fix, Extensions); compileSdk 36.
- 2.9.0 Thermal and memory guard, capture log CSV, TESTING.md.
- 2.10.0 Optional 3D LUT looks (Natural / Rich / Film).
- 2.11.0 Video safety (heat and storage checks, clear error messages) in CameraEngine.kt.

## Verified here
- C++ engine compiles clean (g++ -Wall -Wextra); host tests in tools/host-test pass under AddressSanitizer and UBSan:
  denoise Std flat-area error 2.13 -> 0.89 and PSNR 35.10 -> 35.81 dB; HDR+ highlight ramp correlation -0.12 -> 0.99; gain map rises with brightness only with the short frame; looks monotonic with neutral greys within 3/255; 2x grid and tone map path runs.
- JNI file syntax-checks against the JDK jni.h. LensCamera.kt is byte-identical to the original upload.

## NOT verified (no Android SDK, Kotlin compiler or device in the build sandbox)
- All Kotlin and Gradle changes (ComputeCamera.kt, ComputeScreen.kt, CameraEngine.kt, NativeRaw.kt, build.gradle.kts, workflow). The first GitHub Actions run is the first real compile.
- On-device behaviour: Night+ limits, P3 ICC JPEG, EXIF write, Ultra HDR gain-map JPEG, thermal/storage thresholds.
