#!/usr/bin/env bash
# Runs on a booted Android emulator (API 34, test-keys image, started with
# -writable-system). Installs the LightOS emulator as a system app, installs
# the Tunnelcasts debug build, then checks the tunnel config flow end to end:
#   - an upload in the tool's Tool Manager folder is read, stored encrypted
#     and deleted
#   - the stored file holds no key in the clear
#   - "Test tunnel" gets through a real WireGuard peer (on the CI runner)
#   - "Remove config" leaves no file and no usable key behind
#   - no key appears anywhere in logcat
# Usage: EMU_APK=... TOOL_APK=... CONF=... OUT=... ci/emulator/e2e.sh
set -euo pipefail
: "${EMU_APK:?}" "${TOOL_APK:?}" "${CONF:?}" "${OUT:?}"
PKG=com.davidleemartins.tunnelcasts
HERE=$(cd "$(dirname "$0")" && pwd)
UI="python3 $HERE/ui.py"
mkdir -p "$OUT"

step() { echo; echo "=== $*"; }
shot() { adb exec-out screencap -p > "$OUT/$1.png" || true; }
# Waits up to four minutes for Android to finish booting. If it doesn't, saves
# what it can about why and stops, instead of sitting until the job times out.
wait_boot() {
  local deadline=$((SECONDS + 240))
  timeout 120 adb wait-for-device || true
  until [ "$(timeout 10 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "FAIL: Android didn't finish booting within four minutes"
      timeout 20 adb shell getprop init.svc.bootanim || true
      timeout 30 adb logcat -d -b crash > "$OUT/boot-crash.txt" 2>&1 || true
      timeout 30 adb logcat -d -t 400 > "$OUT/boot-logcat.txt" 2>&1 || true
      grep -iE "FATAL|privapp|Signature|sharedUser|LightOSEmulator|PackageManager" "$OUT/boot-crash.txt" "$OUT/boot-logcat.txt" | tail -60 || true
      exit 1
    fi
    sleep 2
  done
  sleep 5
}
runas() { adb shell run-as "$PKG" "$@"; }
# Write stdin to a file as the tool's own user. adb joins its arguments into one
# command line, so the inner command is quoted as a single string, and the
# content travels as base64 in it (small files only). Fails if the file isn't there after.
runas_write() {
  local b64; b64=$(base64 -w0)
  adb shell "run-as $PKG sh -c 'mkdir -p $(dirname "$1") && echo $b64 | base64 -d > $1 && ls -l $1'" >/dev/null
  runas ls "$1" >/dev/null || { echo "FAIL: could not write $1"; exit 1; }
}
fail() { echo "FAIL: $*"; shot failure; $UI texts || true; exit 1; }

step "Image"
adb shell getprop ro.build.description

step "Install the LightOS emulator as a privileged system app"
# The first remount on a fresh image turns verity off and sets up overlayfs, then
# needs a reboot before /system is writable. Try up to three rounds.
system_writable() { adb shell 'mkdir -p /system/priv-app/LightOSEmulator && touch /system/priv-app/LightOSEmulator/.w && rm /system/priv-app/LightOSEmulator/.w' 2>/dev/null; }
adb root; sleep 3; adb wait-for-device
for round in 1 2 3; do
  adb remount || adb disable-verity || true
  if system_writable; then break; fi
  [ "$round" = 3 ] && { echo "FAIL: /system is still read-only after three remounts"; exit 1; }
  echo "/system not writable yet, rebooting (round $round)"
  adb reboot; wait_boot
  adb root; sleep 3; adb wait-for-device
done
adb push "$EMU_APK" /system/priv-app/LightOSEmulator/LightOSEmulator.apk
# A priv-app has to have its privileged permissions allowlisted, or system_server
# refuses to start. These are the two the emulator app and Light's server library ask for.
cat > "$OUT/privapp-permissions-lightos-emulator.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <privapp-permissions package="com.thelightphone.sdk.emulator">
        <permission name="android.permission.MEDIA_CONTENT_CONTROL"/>
        <permission name="android.permission.DELETE_PACKAGES"/>
    </privapp-permissions>
</permissions>
XML
adb push "$OUT/privapp-permissions-lightos-emulator.xml" /system/etc/permissions/privapp-permissions-lightos-emulator.xml
adb reboot; wait_boot
adb root; sleep 3; adb wait-for-device
adb shell pm path com.thelightphone.sdk.emulator
adb shell dumpsys package com.thelightphone.sdk.emulator | grep -m1 "userId=" || true

step "Screen size of the Light Phone III"
# 1080 x 1240 at 3x, the size Light's own UI previews use, so the screens and
# screenshots have the phone's shape rather than the emulator's default.
adb shell wm size 1080x1240
adb shell wm density 480
adb shell wm size

step "Install Tunnelcasts"
adb install -r "$TOOL_APK"

# Every key in the test config, base64 as in the file, to look for later.
grep -E '^(PrivateKey|PresharedKey) *=' "$CONF" | sed 's/^[^=]*= *//' > "$OUT/.keys"
trap 'rm -f "$OUT/.keys"' EXIT

adb logcat -c
adb logcat -v threadtime > "$OUT/logcat.txt" 2>&1 &
LOGCAT=$!

step "Upload the config into the tool's Tool Manager folder"
# On the phone Tool Manager writes here; run-as writes the same file as the tool's own user.
runas_write files/shared/tunnel-config/vpn.conf < "$CONF"
runas ls -l files/shared/tunnel-config

step "Open Tunnelcasts"
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null
$UI wait "Sign in" 60 || fail "sign-in screen didn't show"
shot 01-sign-in

step "The upload was read and deleted"
for i in $(seq 20); do
  [ -z "$(runas ls files/shared/tunnel-config 2>/dev/null | tr -d '\r')" ] && break
  sleep 1
done
left=$(runas ls files/shared/tunnel-config 2>/dev/null | tr -d '\r')
[ -z "$left" ] || fail "upload still there: $left"
runas ls -l files/tunnel
runas ls files/tunnel | tr -d '\r' | grep -qx config.tcc || fail "no stored config"

step "The stored file holds no key in the clear"
adb exec-out run-as "$PKG" cat files/tunnel/config.tcc > "$OUT/.stored"
python3 - "$OUT/.stored" "$OUT/.keys" <<'PY'
import base64, sys
data = open(sys.argv[1], "rb").read()
for line in open(sys.argv[2]):
    k = line.strip()
    if not k:
        continue
    if k.encode() in data or base64.b64decode(k) in data:
        sys.exit("key material found in the stored file")
print(f"stored file: {len(data)} bytes, starts {data[:4]!r}, no key in it")
PY
cp "$OUT/.stored" "$OUT/.stored-copy"
rm "$OUT/.stored"

step "Tunnel screen"
# Signed out, Slowcast opens on its sign-in screen; Tunnelcasts adds "Set up tunnel" under the form.
$UI tap "Set up tunnel"
$UI wait "Config loaded" 30 || fail "Tunnel screen doesn't show the config"
$UI wait "Server: " 5
$UI wait "Read from your upload " 5
$UI wait "Loaded the uploaded config" 5 || echo "(import message not shown; it may have been picked up before this screen)"
shot 02-tunnel-loaded

step "Test tunnel"
$UI tap "Test tunnel"
$UI wait "Country: " 90 || fail "test tunnel didn't pass"
country=$($UI wait "Country: " 1); city=$($UI wait "City: " 1); ip=$($UI wait "IP: " 1)
echo "$country / $city / $ip" | tee "$OUT/probe.txt"
shot 03-tunnel-tested

step "Remove config"
$UI tap "Remove config"
$UI tap "Tap again to remove"
$UI wait "No config loaded" 20 || fail "config still shown after removing"
shot 04-removed
sleep 2
[ -z "$(runas ls files/tunnel 2>/dev/null | tr -d '\r')" ] || fail "files left in files/tunnel: $(runas ls files/tunnel)"
[ -z "$(runas ls files/shared/tunnel-config 2>/dev/null | tr -d '\r')" ] || fail "files left in the upload folder"

step "The old encrypted file is useless once its key is gone"
runas_write files/tunnel/config.tcc < "$OUT/.stored-copy"
rm "$OUT/.stored-copy"
$UI tap "Check for upload"
sleep 3
$UI wait "No config loaded" 10 || fail "an old file opened after its key was deleted"
runas rm files/tunnel/config.tcc

step "No key in logcat"
sleep 2
kill "$LOGCAT" || true
python3 - "$OUT/logcat.txt" "$OUT/.keys" <<'PY'
import base64, sys
log = open(sys.argv[1], "rb").read()
for line in open(sys.argv[2]):
    k = line.strip()
    if not k:
        continue
    raw = base64.b64decode(k)
    for needle in (k.encode(), raw, raw.hex().encode(), base64.b64encode(raw).rstrip(b"=")):
        if needle in log:
            sys.exit("key material found in logcat")
print(f"logcat: {len(log)} bytes, no key in it")
PY
grep -ciE "tunnel|wireguard|tunnelcasts" "$OUT/logcat.txt" || true

echo
echo "EMULATOR E2E PASSED"
