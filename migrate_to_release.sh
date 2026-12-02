#!/usr/bin/env bash
# Migrate AppTrigger from the debug-signed build to the release-signed build (S-01).
#
# Usage:
#   ./migrate_to_release.sh <serial> <release.apk>            # dry run: list what will be lost
#   ./migrate_to_release.sh <serial> <release.apk> --yes      # do it
#
# Why uninstall is mandatory: switching the signing key makes `install -r` fail with
# INSTALL_FAILED_UPDATE_INCOMPATIBLE (measured 2026-12-01 on Nokia X20 / v70.33).
# Everything below the signature line dies with the data dir and has to be redone.
set -uo pipefail
SER="${1:?usage: migrate_to_release.sh SERIAL APK [--yes]}"
APK="${2:?usage: migrate_to_release.sh SERIAL APK [--yes]}"
DOIT="${3:-}"
PKG=com.example.apptrigger
A11Y=$PKG/$PKG.TriggerAccessibilityService
TILE=$PKG/$PKG.WifiTileService
A="adb -s $SER"
STAMP=$(date +%Y%m%d-%H%M%S)

$A shell true >/dev/null 2>&1 || { echo "!! $SER not reachable"; exit 1; }
[ -f "$APK" ] || { echo "!! apk not found: $APK"; exit 1; }

echo "=== device: $SER ($($A shell getprop ro.product.model | tr -d '\r'), sdk $($A shell getprop ro.build.version.sdk | tr -d '\r'))"
echo "=== installed: $($A shell dumpsys package $PKG | grep -m1 versionName | tr -d '\r')"
echo "=== signing of the INSTALLED build:"
$A shell "dumpsys package $PKG | grep -E 'apkSigningVersion|signatures' | head -2"

BACKUP="$(dirname "$0")/backup"
mkdir -p "$BACKUP"
OUT="$BACKUP/${SER}-prefs-${STAMP}.xml"
$A shell "run-as $PKG cat shared_prefs/apptrigger_prefs.xml" 2>/dev/null > "$OUT"
if [ -s "$OUT" ]; then echo "=== prefs archived -> $OUT"; else rm -f "$OUT"; echo "=== prefs: not readable (not debuggable? already migrated?)"; fi

echo
echo "=== WILL BE LOST on uninstall (= must be redone by hand)"
echo "  - shared_prefs (target package list, monitoring switch, idle timeout)"
echo "  - accessibility service binding (must be re-enabled in Settings)"
echo "  - usage-access grant (script re-grants it)"
echo "  - WRITE_SECURE_SETTINGS grant (script re-grants it)"
echo "  - QS tile slot (script re-adds it if sdk < 37)"
echo "  - FGS / notification permission state (auto on first start)"

if [ "$DOIT" != "--yes" ]; then
  echo
  echo "=== DRY RUN — nothing changed. Re-run with --yes to execute."
  exit 0
fi

echo
echo "=== uninstall"
$A uninstall $PKG
echo "=== install release"
$A install "$APK" | tail -2
echo "=== grant WRITE_SECURE_SETTINGS"
$A shell "pm grant $PKG android.permission.WRITE_SECURE_SETTINGS"
echo "=== grant usage access (appops)"
$A shell "appops set $PKG GET_USAGE_STATS allow"
echo "=== re-enable accessibility (preserving the other services)"
CUR=$($A shell "settings get secure enabled_accessibility_services" | tr -d '\r')
case "$CUR" in
  *"$A11Y"*) NEW="$CUR" ;;
  "null"|"")  NEW="$A11Y" ;;
  *)         NEW="$CUR:$A11Y" ;;
esac
$A shell "settings put secure enabled_accessibility_services '$NEW'"
$A shell "settings put secure accessibility_enabled 1"
echo "   -> $NEW"
SDK=$($A shell getprop ro.build.version.sdk | tr -d '\r')
if [ "$SDK" -lt 37 ]; then
  echo "=== re-add QS tile"
  $A shell "cmd statusbar add-tile $TILE" 2>&1 | tail -1
fi

echo
echo "=== VERIFY"
$A shell "dumpsys package $PKG | grep -m1 versionName"
$A shell "dumpsys package $PKG | grep -E 'WRITE_SECURE_SETTINGS|PACKAGE_USAGE_STATS' | head -2"
$A shell "appops get $PKG GET_USAGE_STATS"
$A shell "settings get secure enabled_accessibility_services"
$A shell "settings get secure sysui_qs_tiles | tr ',' '\n' | grep -c apptrigger"
$A shell "dumpsys package $PKG | grep -A2 enabledComponents | grep -c WifiTileService"

echo
echo "=== STILL MANUAL (2 UI steps)"
echo "  1) ConfigActivity -> 'Monitoring (start/stop)' 打开（Prefs.enabled 默认 false，watcher 不会自己跑）"
echo "  2) ConfigActivity -> 'Pick installed app(s)…' 重新选目标应用（prefs 已清空）"
