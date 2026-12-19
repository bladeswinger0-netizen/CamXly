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

## Close-up quality (2.5)
On the Lens screen the presets are 0.5x, 1x, 2x true crop and Macro.
- **2x true crop**: shoots the main lens at full 50 MP and cuts the centre 12.5 MP out of it. Real sensor pixels, no interpolation.
- **Macro**: the ultrawide's close-focus lens, run in the camera's macro autofocus mode, 5 frames, focus peaking on.
- **Real autofocus before every shot**: an AF pass is triggered and the shot waits for it to lock (2.5 s limit). Tap the picture to choose the focus point, or use Manual focus (diopters) for exact control.
- **Sharpest of 3/5/8**: takes the frames back to back, scores each by edge energy, saves only the sharpest.
- **Camera processing at maximum** (only where the lens reports support): high-quality edge, noise reduction, chromatic-aberration, hot-pixel and shading modes; distortion correction (straightens the 0.5x edges); optical stabilisation; JPEG quality 100.
- Light (torch) and focus peaking for close work. For the best low-noise result on still subjects use RAW+ Compute.

## Peak quality (2.6)
Aimed at the Motorola Edge 70 (Snapdragon 7 Gen 4, 50 MP main on a 1/1.56" sensor, OIS on the main lens, 100% DCI-P3 display). All of it is in RAW+ Compute.
- **Noise-model merge**: the engine reads the sensor's own noise profile for every shot and uses it to decide which pixels are real motion (ghosts) and which are just noise, so more frames are merged in clean areas.
- **Denoise** (Off / Soft / Std / Max chip): chroma noise is smoothed with an edge-aware filter at low resolution (colour never bleeds across edges), luma noise is pulled toward the local mean only where it is noise-like, then real edges are sharpened. On the synthetic host test, flat-area noise falls about 58% and overall PSNR rises about 0.7 dB at Std.
- **Detail chip** (Soft / Std / Crisp): sharpening strength.
- **Night+** (on by default): when the anti-shake shutter would force a high ISO, the burst uses a longer shutter (up to 1/20 s on the OIS main lens, 1/30 s on 0.5x, selfie and 2x, 1/40 s on Macro) to lower ISO. The sharpest-frame gate throws away any frame that shook.
- **Wide colour P3** (on by default): output is converted to Display P3 and the JPEG carries its ICC profile, so the full gamut of the Edge 70 display is used. Turn it off for plain sRGB.
- **JPEG quality 100** plus EXIF: make, model, time, exposure, ISO, aperture, focal length.
- **HDR+** (on by default, needs 3+ frames): the burst adds one short frame at -2 EV (same ISO). Where the long-exposure merge is nearly clipped, the aligned short frame takes over smoothly, then the local tone mapper compresses the extra range. Sky, lamps and bright windows keep their detail. The burst uses at most 7 long frames plus the short one.
- **Ultra HDR** (Android 14+, on by default): the engine also writes a 1/4-resolution gain map (up to 2 stops of boost, with a small knee so midtones stay put), attached to the JPEG as an Ultra HDR image. Compatible viewers (Google Photos, Gallery) show the highlights at HDR brightness on the Edge 70 panel; other viewers show the normal image. HDR+ short frames feed real highlight detail into it.
- **CameraX 1.6.2**: CameraX 1.5.1 and older can crash in bindToLifecycle() on some Android 17 phones, and Extensions (HDR, Night, Bokeh) need 1.6+. compileSdk is 36 for this.
- **Thermal and memory guard**: a burst is refused when the phone reports severe heat, cut to 4 frames when warm or when free RAM is low. Each shot adds a row to a capture log (see TESTING.md) and the last 10 show in the Lens report.
- **Looks** (Natural / Rich / Film, Natural by default): an optional 17-point 3D LUT with trilinear interpolation, applied last in the encoded colour space. Rich is a gentle S-curve with slightly more colour. Film has soft blacks and highlights with a faint teal-shadow, warm-highlight split. Both are restrained on purpose; neutral greys stay within 3/255 of neutral.

## Pipeline coverage against the computational-photography guide
Black level and normalisation, lens shading map, sharpest-frame reference, 3-level tile pyramid alignment with sub-pixel refinement, noise-aware ghost rejection, edge-directed demosaic, WB plus camera matrix to sRGB or Display P3, guided-filter local tone mapping, optional 3D LUT, luma-only sharpening, DNG, EXIF, Ultra HDR gain map. Not built: the zero-shutter-lag RAW ring buffer (a continuous RAW stream at the full sensor size costs too much RAM, heat and battery on this phone to be worth it) and Mertens fusion (the HDR+ short-frame blend plus guided-filter tone mapping covers the same job).

## Video safety (2.11)
Audit result: Cinema already offers only the frame rates, qualities and HDR the phone reports, and falls back if a combination fails to bind. Added: a recording is refused if the phone is severely hot or under about 300 MB free; during recording it checks every 5 s and stops cleanly (file saved) when heat becomes severe or free space falls under about 120 MB; the end-of-recording message now names the cause (storage full, encoder failed, camera stopped, limit reached). A warm phone gets a warning before 4K or 60+ fps.
