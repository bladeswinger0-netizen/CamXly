# KNOWN_ISSUES
- Kotlin changes are uncompiled until the first CI run.
- RAW at full 50 MP uses a lot of RAM in the merge; if you see "not enough memory", use 4 frames.
- Standard camera screens (Photo, Pro, Cinema) still use CameraX and were not changed in 2.6.
- Night+ shutter ceilings are conservative estimates, to be tuned on the real phone.
- CameraX 1.6.2 and compileSdk 36 were not built here. If CI says 1.6.2 cannot be resolved, use 1.6.1 (confirmed stable). If it complains about AGP and compileSdk 36, raise AGP to 8.9.x with Gradle 8.11.1 in the workflow.
- Ultra HDR relies on Bitmap.compress(JPEG) writing the gain map when one is attached (Android 14+). The status line says "Ultra HDR" when the gain map was attached, not when the file was verified. Check in Google Photos that the HDR badge or brighter highlights appear.
- The memory guard uses a rough estimate (RAW bytes x frames + 40 bytes per pixel); tune it from real logs.
- Video thresholds (300 MB start, 120 MB stop, severe heat) are conservative guesses to tune on the phone. Camera2Interop.Extender is the older CameraX interop API; if CameraX 1.6 reports it as deprecated, it is a warning only.
