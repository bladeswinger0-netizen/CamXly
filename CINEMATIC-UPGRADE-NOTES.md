# CamXly Cinematic UI Upgrade

This source refresh introduces a graphite-black and warm tungsten visual system while preserving the existing CameraX and native RAW+ Compute implementation.

## Included
- Updated shared palette for camera, gallery and studio surfaces.
- Compact CAMXLY / CINEMATIC CAMERA top rail.
- Rounded live monitor frame with LIVE / REC and active-mode indicator.
- Refined mode rail with selected-state treatment.
- More restrained, tactile control chips and shutter accent.
- Gallery grid spacing and tile treatment.

## Deliberately unchanged
- CameraEngine and CameraX capture/binding logic.
- ComputeCamera, NativeRaw, JNI and C++ RAW+ Compute pipeline.
- Existing permissions, media storage, capture modes and editing operations.

## Build
The repository's GitHub Actions workflow builds `:app:assembleDebug` with Java 17, Gradle 8.9, NDK 27 and CMake 3.22.1. A successful run publishes the `CamXly-APK` artifact.
