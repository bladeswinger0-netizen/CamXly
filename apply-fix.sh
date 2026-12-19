#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

ROOT="${1:-$HOME/CamXly-upload}"
cd "$ROOT"

if [[ ! -f "app/src/main/java/com/camxly/app/CameraEngine.kt" || ! -f "app/src/main/java/com/camxly/app/ComputeCamera.kt" ]]; then
  echo "ERROR: CamXly source not found at: $ROOT"
  echo "Pass your project directory as the first argument."
  exit 1
fi

python - <<'PY'
from pathlib import Path

replacements = {
    "setMacroShots(": "updateMacroShots(",
    "setAspect(": "updateAspect(",
    "setGeotag(": "updateGeotag(",
    "setMirror(": "updateMirror(",
    "setFocus(": "updateFocus(",
}
root = Path(".")
changed = []
for path in root.rglob("*.kt"):
    if any(part in {".gradle", "build"} for part in path.parts):
        continue
    old = path.read_text(encoding="utf-8")
    new = old
    for before, after in replacements.items():
        new = new.replace(before, after)
    if new != old:
        path.write_text(new, encoding="utf-8")
        changed.append(str(path))

engine = Path("app/src/main/java/com/camxly/app/CameraEngine.kt").read_text()
compute = Path("app/src/main/java/com/camxly/app/ComputeCamera.kt").read_text()
checks = {
    "CameraEngine.updateMacroShots": "fun updateMacroShots(" in engine,
    "CameraEngine.updateAspect": "fun updateAspect(" in engine,
    "CameraEngine.updateGeotag": "fun updateGeotag(" in engine,
    "CameraEngine.updateMirror": "fun updateMirror(" in engine,
    "ComputeCamera.updateFocus": "fun updateFocus(" in compute,
}
for name, ok in checks.items():
    print(("PASS " if ok else "FAIL ") + name)
if not all(checks.values()):
    raise SystemExit("Patch validation failed.")
print(f"\nUpdated {len(changed)} Kotlin file(s):")
for name in changed:
    print(" -", name)
PY

echo
echo "Kotlin setter-collision patch applied."
echo "Next run: gradle :app:assembleDebug --stacktrace"
