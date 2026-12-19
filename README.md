# CamXly

Pro camera app (Kotlin, Jetpack Compose, CameraX 1.5, ML Kit).

## Build with GitHub
1. Create a repo and push this folder (the repo root is the folder holding `settings.gradle.kts`).
2. Open the **Actions** tab, then **Build CamXly APK**. It also runs on every push.
3. When the run is green, download the **CamXly-APK** artifact and install `app-debug.apk`.

No Gradle wrapper is included. CI installs Gradle 8.9 and Java 17. To build locally, run `gradle :app:assembleDebug`.

## Features
- **Photo**: tap to focus, pinch zoom, lens presets (0.5x, 1x, 2x, 5x, 10x where the phone has them), timer, interval shooting, burst (3/5/10), 4:3 or 16:9, geotag, selfie mirror, grid with horizon level, volume-key shutter, flash, flip, document scanner
- **Gallery**: browse everything CamXly saved, view, share, delete, play videos
- **Macro**: uses your phone's closest-focusing back lens when it exposes one, macro autofocus, high-quality sharpening and noise reduction, focus peaking, a torch, a self-timer, and "Best of 3/5/8", which shoots several frames and keeps only the sharpest
- **Pro**: manual ISO, shutter, focus, white balance, EV, live histogram, RAW/DNG (on phones that support it)
- **Cinema**: HD/FHD/4K, 24/30/60 fps, stabilization, torch, pause/resume, audio meter
- **Cinema extras**: HDR10 (HLG) video, 120/240 fps slow-mo capture, peaking and zebra. Each is offered only if the phone reports support. The Gallery plays videos in-app at 0.25x to 2x.
- **AI**: scene labels, QR/barcode detection (copy), and the phone's own Night, HDR, Portrait and Retouch modes where the device offers them
- **Studio**: open a photo, apply LUT looks, adjust light, contrast and colour, save a copy

Saved to `DCIM/CamXly` and `Pictures/CamXly`. Features a phone lacks are hidden or show "Not available".

## RAW+ Compute (computational RAW camera)
Open it from the "RAW+ Compute" chip in Photo or Macro mode. It talks to Camera2 directly and opens camera IDs "0", "1" and "2" (the ID that getCameraIdList() hides) as in the Edge70Cam blueprint.
- Lenses: 0.5x (ID 2), Macro (ID 2), 1x (ID 0), 2x (ID 0, 2x super-resolution grid), Selfie (ID 1). A lens that can't be opened for RAW is marked with a cross; "Lens report" shows the exact reason.
- Capture: locked-exposure RAW burst (4/6/8 frames) with -0.4 EV highlight bias, anti-shake shutter floor (1/100 s, 1/160 s for Macro and 2x) with ISO compensation, vendor sharpening and denoising off, optical stabilization, locked focus. Fires when you lift your finger.
- Native C++ engine (no external libraries): sharpest-frame reference and 75% gate, 3-level tile alignment with sub-pixel refinement, ghost-rejecting merge, lens shading correction, edge-directed demosaic, colour matrix from the sensor's forward matrix, guided-filter local tone mapping, luma-only sharpening.
- Viewfinder: OpenGL ES 3.0 with live Sobel focus peaking and zebra stripes, tap to focus, manual focus in diopters, EV bias.
- Saves a JPEG to DCIM/CamXly, and optionally the reference frame as DNG.
- Building needs the NDK 27 and CMake 3.22.1; the GitHub workflow installs both.

## All lenses and Dual shot (2.4)
Open **All lenses** or **Dual shot** from Photo (All lenses is also in Macro).
- **Lens scan**: probes every camera ID 0 to 9 (not only the ones Android lists), plus the physical members of logical cameras. Each lens is labelled by its field of view (0.5x, 1x, 2x, Macro, Selfie) and marked listed or HIDDEN. The chips always appear; they no longer depend on CameraX exposing a second rear camera.
- **Reaching a hidden lens**, tried in order: open its ID directly; open it as a physical stream inside its logical camera; zoom a logical camera below 1x. The Lens report shows which route worked or why each failed.
- **Dual shot**, tried in order: (1) one logical camera with both lenses as physical streams, which is the same instant; (2) two cameras opened together through Android's concurrent-camera list (a few ms apart, up to about 1440p each); (3) one lens after the other. The screen says which method the phone allowed. Both photos are saved to DCIM/CamXly with the lens in the file name.
- **RAW+ Compute** now falls back to the scanned ID when the blueprint ID (0, 1, 2) cannot be opened for RAW.
