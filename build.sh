#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
APP="$ROOT/app"

winpath() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"
elif command -v javac >/dev/null 2>&1; then
  JAVAC="$(command -v javac)"
else
  echo "ERROR: javac not found" >&2; exit 1
fi
JAVABIN="$(cd "$(dirname "$JAVAC")" && pwd)"
JAVA="$JAVABIN/java"
[ -x "$JAVA" ] || JAVA="$(command -v java)"
KEYTOOL="$JAVABIN/keytool"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  for c in "$HOME/AppData/Local/Android/Sdk" "/opt/android-sdk" "/usr/local/lib/android/sdk"; do
    [ -d "$c" ] && SDK="$c" && break
  done
fi
[ -n "$SDK" ] || { echo "ERROR: Android SDK not found" >&2; exit 1; }

ANDROID_JAR="$(ls -1 "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1)"
D8_JAR="$(ls -1 "$SDK"/build-tools/*/lib/d8.jar 2>/dev/null | sort -V | tail -n 1)"
APKSIGNER_JAR="$(ls -1 "$SDK"/build-tools/*/lib/apksigner.jar 2>/dev/null | sort -V | tail -n 1)"
BT_DIR="$(dirname "$(dirname "$D8_JAR")")"
AAPT2="$BT_DIR/aapt2"
[ -x "$AAPT2" ] || AAPT2="$BT_DIR/aapt2.exe"
ZIPALIGN="$BT_DIR/zipalign"
[ -x "$ZIPALIGN" ] || ZIPALIGN="$BT_DIR/zipalign.exe"

[ -f "$ANDROID_JAR" ] || { echo "ERROR: android.jar not found" >&2; exit 1; }
[ -f "$D8_JAR" ] || { echo "ERROR: d8.jar not found" >&2; exit 1; }
[ -f "$APKSIGNER_JAR" ] || { echo "ERROR: apksigner.jar not found" >&2; exit 1; }

PY=""
command -v python3 >/dev/null 2>&1 && PY="$(command -v python3)"
[ -n "$PY" ] || command -v python >/dev/null 2>&1 && PY="$(command -v python)"
[ -n "$PY" ] || { echo "ERROR: python not found" >&2; exit 1; }

echo "JAVA      : $JAVA"
echo "ANDROID   : $ANDROID_JAR"
echo "BUILD-TOOL: $BT_DIR"

BUILD="$ROOT/build"
rm -rf "$BUILD/app-classes"
mkdir -p "$BUILD/app-classes"

# 1. Compile Java -> classes.dex
"$JAVAC" --release 8 -Xlint:-options -cp "$(winpath "$ANDROID_JAR")" \
  -d "$(winpath "$BUILD/app-classes")" \
  "$(winpath "$APP/src/com/autocharger/ble/BleService.java")" \
  "$(winpath "$APP/src/com/autocharger/ble/MainActivity.java")"

find "$BUILD/app-classes" -name '*.class' | while IFS= read -r f; do winpath "$f"; done > "$BUILD/classes.txt"

"$JAVA" -cp "$(winpath "$D8_JAR")" com.android.tools.r8.D8 \
  --min-api 26 --lib "$(winpath "$ANDROID_JAR")" \
  --output "$(winpath "$BUILD")" "@$(winpath "$BUILD/classes.txt")"

# 2. Link manifest into base APK
"$AAPT2" link \
  -o "$(winpath "$BUILD/base.apk")" \
  -I "$(winpath "$ANDROID_JAR")" \
  --manifest "$(winpath "$APP/AndroidManifest.xml")" \
  --min-sdk-version 26 --target-sdk-version 34

# 3. Inject classes.dex
"$PY" - "$BUILD/base.apk" "$BUILD/merged.apk" "$BUILD/classes.dex" <<'PYEOF'
import sys, zipfile
base, merged, dex = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(base, "r") as zin, zipfile.ZipFile(merged, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, "classes.dex", compress_type=zipfile.ZIP_STORED)
PYEOF

"$ZIPALIGN" -f -p 4 "$(winpath "$BUILD/merged.apk")" "$(winpath "$BUILD/aligned.apk")" >/dev/null

# 4. Sign APK
KEYSTORE="$APP/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  "$KEYTOOL" -genkeypair -keystore "$(winpath "$KEYSTORE")" -alias autocharger \
    -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android \
    -dname "CN=AutoCharger" -storetype PKCS12 >/dev/null 2>&1
fi
"$JAVA" -jar "$(winpath "$APKSIGNER_JAR")" sign \
  --ks "$(winpath "$KEYSTORE")" --ks-key-alias autocharger \
  --ks-pass pass:android --key-pass pass:android \
  --out "$(winpath "$ROOT/auto_charger.apk")" "$(winpath "$BUILD/aligned.apk")"

echo "APK    : $ROOT/auto_charger.apk ($(wc -c < "$ROOT/auto_charger.apk") bytes)"

# 5. Package Magisk module zip
"$PY" - "$ROOT" <<'PYEOF'
import os, sys, zipfile
root = sys.argv[1]
files = ["module.prop", "config.template", "auto_charger.apk", "install.sh",
         "ble.sh", "service.sh", "action.sh", "uninstall.sh"]
out = os.path.join(root, "dist", "auto_charger_ble_5859.zip")
os.makedirs(os.path.dirname(out), exist_ok=True)
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for name in files:
        path = os.path.join(root, name)
        info = zipfile.ZipInfo(name)
        info.compress_type = zipfile.ZIP_DEFLATED
        mode = 0o100755 if name.endswith(".sh") else 0o100644
        info.external_attr = mode << 16
        with open(path, "rb") as f:
            z.writestr(info, f.read())
print("ZIP    :", out, os.path.getsize(out), "bytes")
PYEOF
echo "BUILD OK"
