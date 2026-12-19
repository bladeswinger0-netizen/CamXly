# RECOVERY_INSTRUCTIONS
1. Unzip. The repo root is the folder holding settings.gradle.kts.
2. Push it to a GitHub repo, open Actions, run "Build CamXly APK", download the CamXly-APK artifact, install app-debug.apk.
3. If the build fails: read KNOWN_ISSUES.md first (CameraX 1.6.2 -> 1.6.1 fallback; compileSdk 36 needs AGP 8.9.x with Gradle 8.11.1). Send the log to Claude.
4. Where things live: native engine app/src/main/cpp (e70_core.cpp), capture app/src/main/java/com/camxly/app/ComputeCamera.kt, RAW+ screen ComputeScreen.kt, CameraX modes and video CameraEngine.kt.
5. PC tests for the engine: tools/host-test/README.md. Phone tests: TESTING.md. Next steps: NEXT_STEPS.md.
