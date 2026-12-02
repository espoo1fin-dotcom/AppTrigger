#!/usr/bin/env bash
# Manual aapt2 build for AppTrigger (no gradle). Usage:
#   ./build_apptrigger.sh <version-code> <version-name> <out.apk>
set -euo pipefail
# Usage: ./build_apptrigger.sh <version-code> <version-name> <out.apk> [debug|release]
#   debug   (default) — android:debuggable=true, signed with the PUBLIC Android debug
#                       key. For DUT testing only (allows `run-as`, JDWP attach).
#   release           — debuggable=false, signed with .signing/apptrigger-release.jks.
#                       NEVER distribute a debug-signed build (S-01 in
#                       docs/SECURITY_REVIEW_AppTrigger_v1.0.md).
VC="${1:?usage: build.sh VERSION_CODE VERSION_NAME OUT_APK [debug|release]}"
VN="${2:?usage: build.sh VERSION_CODE VERSION_NAME OUT_APK [debug|release]}"
OUT="${3:?usage: build.sh VERSION_CODE VERSION_NAME OUT_APK [debug|release]}"
MODE="${4:-debug}"
case "$MODE" in
  debug)   DBGFLAG="--debug-mode" ;;
  release) DBGFLAG="" ;;
  *) echo "mode must be debug or release (got: $MODE)"; exit 2 ;;
esac
ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK=/c/tools/android-sdk-windows
BT=$SDK/build-tools/36.1.0-rc1
AJ=$SDK/platforms/android-33/android.jar
W="$ROOT/.build_v$VC"
rm -rf "$W"; mkdir -p "$W/gen" "$W/classes"

sed 's|<manifest xmlns:android="http://schemas.android.com/apk/res/android">|<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.apptrigger">|' \
  "$ROOT/app/src/main/AndroidManifest.xml" > "$W/AndroidManifest.xml"
"$BT/aapt2" compile --dir "$ROOT/app/src/main/res" -o "$W/res.zip"
"$BT/aapt2" link -o "$W/base.apk" -I "$AJ" --manifest "$W/AndroidManifest.xml" -R "$W/res.zip" \
  --java "$W/gen" --auto-add-overlay --version-code "$VC" --version-name "$VN" \
  --min-sdk-version 29 --target-sdk-version 28 $DBGFLAG
JAVAC_LOG="$W/javac.log"
if ! javac -source 8 -target 8 -bootclasspath "$AJ" -d "$W/classes" \
  $(find "$ROOT/app/src/main/java" "$W/gen" -name '*.java') > "$JAVAC_LOG" 2>&1; then
  echo "=== javac FAILED ==="; cat "$JAVAC_LOG"; exit 1
fi
grep -v '警告\|warning\|^Note:' "$JAVAC_LOG" | head -5 || true
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --min-api 29 --lib "$AJ" \
  --output "$W" $(find "$W/classes" -name '*.class')
python -c "import zipfile,sys;z=zipfile.ZipFile(sys.argv[1],'a',zipfile.ZIP_DEFLATED);z.write(sys.argv[2],'classes.dex');z.close()" \
  "$W/base.apk" "$W/classes.dex"
"$BT/zipalign.exe" -f 4 "$W/base.apk" "$W/aligned.apk"
if [ "$MODE" = "release" ]; then
  KS="$ROOT/.signing/apptrigger-release.jks"
  [ -f "$KS" ] || { echo "missing release keystore: $KS"; exit 3; }
  KSPASS="${APPTRIGGER_KS_PASS:-$(cat "$ROOT/.signing/.kspass" 2>/dev/null || true)}"
  [ -n "$KSPASS" ] || { echo "set APPTRIGGER_KS_PASS or create .signing/.kspass"; exit 3; }
  java -jar "$BT/lib/apksigner.jar" sign --ks "$KS" --ks-key-alias apptrigger \
    --ks-pass "pass:$KSPASS" --key-pass "pass:$KSPASS" \
    --out "$OUT" "$W/aligned.apk"
else
  java -jar "$BT/lib/apksigner.jar" sign --ks "$HOME/.android/debug.keystore" \
    --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android \
    --out "$OUT" "$W/aligned.apk"
fi
ls -l "$OUT"; md5sum "$OUT"

# Guard rail (S-01): refuse to hand out a build that is debuggable or debug-signed.
if "$BT/aapt2" dump badging "$OUT" 2>/dev/null | grep -q "application-debuggable"; then
  echo "!! WARNING: $OUT is android:debuggable=true — do NOT distribute (mode=$MODE)"
fi
java -jar "$BT/lib/apksigner.jar" verify --print-certs "$OUT" 2>&1 \
  | grep -E "certificate DN" | head -1
