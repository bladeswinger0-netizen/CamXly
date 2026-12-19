# CHANGELOG

## 2.11.0 (video safety)
- Pre-record checks: thermal (refuse at severe) and free storage (300 MB).
- Mid-record guard every 5 s: stop and save at severe heat or under 120 MB free.
- Specific Finalize error messages.

## 2.10.0 (3D LUT looks)
- Optional Natural / Rich / Film looks through a 17^3 trilinear 3D LUT at the end of the native pipeline; Natural bypasses it.
- UI chip Look; capture log gets a look column.
- Host test: tools/host-test/look_test.cpp (monotonic ramps, neutral greys stay neutral, earlier results unchanged).

## 2.9.0 (guard and test log)
- Thermal guard (PowerManager.currentThermalStatus): refuse RAW burst at severe, 4 frames at moderate.
- Memory guard: 4 frames when free RAM is below the estimated merge need.
- Capture log CSV in app files plus last-10 list in the Lens report.
- TESTING.md: scene list, settings matrix and pass criteria from the blueprint.

## 2.8.0 (Ultra HDR + CameraX 1.6.2)
- Native engine writes an Ultra HDR gain map (log2 HDR/SDR luminance ratio, 0..2 stops, 1/4 res); Kotlin attaches it with android.graphics.Gainmap before JPEG compress.
- CameraX 1.5.1 -> 1.6.2 (Android 17 bindToLifecycle crash fix, Extensions support). compileSdk 35 -> 36 (AGP unsupported-version warning suppressed), CI installs platforms;android-36.
- UI chip Ultra HDR (Android 14+ only).
- Host test: gain map rises with brightness only when the HDR+ short frame is present (61 -> 77 -> 94 vs flat 59-60).

## 2.7.0 (HDR+)
- Burst adds a -2 EV short frame; native engine aligns it and blends it into clipped highlights (frameGain per frame via JNI).
- UI chip HDR+; status line shows HDR+ when used.
- Host test: clipped highlight ramp correlation with truth -0.12 -> 0.99.

## 2.6.0 (peak quality)
- Native engine: sensor noise profile drives the ghost-rejection weights.
- Native engine: edge-aware chroma denoise (joint bilateral at 1/4 res) and noise-adaptive luma smoothing and sharpening coring.
- Native engine: Display P3 output (XYZ D50 to P3 matrix) with ICC-tagged JPEG.
- Capture: Night+ longer OIS-backed shutter when the floor shutter would need high ISO.
- Capture: JPEG quality 100, EXIF metadata written.
- UI: chips for Wide colour P3, Night+, Denoise, Detail.
- Host test harness in tools/host-test.

## 2.5.0 and earlier
See README.md feature list.
