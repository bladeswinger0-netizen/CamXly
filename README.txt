CamXly Kotlin Setter Collision Fix

This patch renames the custom methods that collide with Kotlin-generated property setters:
- CameraEngine: setMacroShots, setAspect, setGeotag, setMirror
- ComputeCamera: setFocus

It also renames matching call sites in Kotlin source files.

In Termux, unzip this package, then run:
  bash apply-fix.sh "$HOME/CamXly-upload"

The script requires Python 3 in Termux and checks the expected source files before editing.
It does not modify Git branches or push anything.
