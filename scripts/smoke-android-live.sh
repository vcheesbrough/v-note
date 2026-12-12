#!/usr/bin/env bash
# Post-deploy smoke, Android half (#457): does the APK the deployed host serves
# install, start, and reach that host from a device?
#
# Every Android test before this one ran before the deploy, against
# MockWebServer (the instrumented lanes) or a local container
# (e2e/tests/android-apk.spec.ts). Nothing installed the APK a deployment
# publishes, and nothing on a device ever spoke to a deployed host. This does,
# on an emulator:
#
#   1. downloads /dl/apk from the deployed host and checks it is THIS release
#      (the Content-Disposition filename) — a stale APK that passed the rest
#      would read as a green deploy;
#   2. installs it and checks the installed versionName is the release;
#   3. starts it: no crash for the package in logcat, the process alive,
#      MainActivity resumed on the signed-out screen;
#   4. opens the app's menu and waits for its own /health verdict on the host
#      the APK was built for. That is the installed app, on the device's network
#      stack and trust store, completing a TLS request to the deployed server.
#
# It signs nobody in: no credential reaches this script, so its output and the
# device's logcat can be printed freely on a failure. Signing in through the
# Custom Tab is a separate piece of work (see docs/DEPLOY.md → Post-deploy smoke).
#
# Runs inside `Dockerfile.android --target emulator` (the emulator and a system
# image, nothing of the repo); .woodpecker/verify-tag-deploy.yml copies this
# file in over stdin. scripts/test-smoke-android-live.sh drives it against
# stubs.
#
# Usage (see docs/DEPLOY.md → Post-deploy smoke for running it by hand):
#   SOVEREIGN_NOTES_HOST=sovereign-notes-dev.desync.link SOVEREIGN_NOTES_RELEASE=0.100.3 \
#     ./scripts/smoke-android-live.sh

set -euo pipefail

fail() {
  echo "FAIL — $1" >&2
  exit 1
}

HOST="${SOVEREIGN_NOTES_HOST:-}"
RELEASE="${SOVEREIGN_NOTES_RELEASE:-}"
[ -n "$HOST" ] || fail "SOVEREIGN_NOTES_HOST must be set (e.g. sovereign-notes-dev.desync.link)"
[ -n "$RELEASE" ] || fail "SOVEREIGN_NOTES_RELEASE must be set (the deployed release, e.g. \$(cat .release-tag))"

export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$ANDROID_HOME/emulator:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
export ADB_INSTALL_TIMEOUT=120

ANDROID_API_LEVEL="${ANDROID_API_LEVEL:-36}"
AVD_NAME="${AVD_NAME:-sovereign-notes-ci-api-${ANDROID_API_LEVEL}}"
BOOT_TIMEOUT_SEC="${BOOT_TIMEOUT_SEC:-900}"
BOOT_POLL_DELAY="${SMOKE_BOOT_POLL_DELAY:-5}"
# The dev flavour: applicationId link.desync.sovereignnotes + ".dev", activity classes in
# the unsuffixed namespace (android/app/build.gradle.kts).
PACKAGE="${SOVEREIGN_NOTES_ANDROID_PACKAGE:-link.desync.sovereignnotes.dev}"
ACTIVITY="link.desync.sovereignnotes.MainActivity"

ATTEMPTS="${SMOKE_ATTEMPTS:-10}"
DELAY="${SMOKE_DELAY:-6}"
# How long the app gets to show each screen, polled every POLL_DELAY seconds.
# The health verdict needs the longest: the app retries /health for about 15 s
# before it reports a failure (ServerHealthProbe).
SCREEN_TIMEOUT_SEC="${SMOKE_SCREEN_TIMEOUT_SEC:-120}"
POLL_DELAY="${SMOKE_POLL_DELAY:-2}"
# Always https in the pipeline; scripts/test-smoke-android-live.sh points it at
# a local stub.
SCHEME="${SMOKE_SCHEME:-https}"
BASE_URL="$SCHEME://$HOST"
EXPECTED_DISPOSITION="attachment; filename=\"sovereign-notes-${RELEASE}-dev-debug.apk\""

WORK=$(mktemp -d)
EMULATOR_PID=""
cleanup() {
  if [ -n "$EMULATOR_PID" ]; then
    adb emu kill >/dev/null 2>&1 || true
    kill "$EMULATOR_PID" >/dev/null 2>&1 || true
    pkill -f "emulator.*${AVD_NAME}" >/dev/null 2>&1 || true
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT

# --- 1. the APK the deployed host serves, and that it is this release --------

# deploy-dev already gated on the container's health, but Traefik can take a
# moment to route to a recreated container. Same budget as the other smokes.
ready=""
for attempt in $(seq 1 "$ATTEMPTS"); do
  if curl -fsS -o /dev/null --max-time 10 "$BASE_URL/health"; then
    ready=1
    break
  fi
  echo "waiting for $BASE_URL/health (attempt $attempt/$ATTEMPTS)"
  sleep "$DELAY"
done
[ -n "$ready" ] || fail "$BASE_URL/health never answered 2xx"

# /dl/apk is not the app: it is the APK container (nginx) behind its own Traefik
# router, which deploy-dev recreates but does not health-gate. Until that router
# is back the request falls through to the app, which answers without the
# header — so the download gets the same budget as /health, and only the last
# answer is judged.
#
# Checked before the emulator boots: the wrong APK is the cheapest failure to
# find and the most misleading one to let through.
APK="$WORK/app.apk"
APK_URL="$BASE_URL/dl/apk?release=$RELEASE"
problem=""
for attempt in $(seq 1 "$ATTEMPTS"); do
  if curl -fsS --max-time 300 -D "$WORK/headers" -o "$APK" "$APK_URL"; then
    disposition=$(tr -d '\r' <"$WORK/headers" | grep -i '^content-disposition:' | tail -n 1 \
      | sed -E 's/^[^:]*:[[:space:]]*//' || true)
    if [ "$disposition" = "$EXPECTED_DISPOSITION" ]; then
      problem=""
      break
    fi
    problem="$APK_URL is not release $RELEASE: Content-Disposition is '${disposition:-<absent>}', expected '$EXPECTED_DISPOSITION'"
  else
    problem="could not download $APK_URL"
  fi
  echo "waiting for $APK_URL to serve release $RELEASE (attempt $attempt/$ATTEMPTS)"
  sleep "$DELAY"
done
[ -z "$problem" ] || fail "$problem"
echo "ok — $APK_URL serves release $RELEASE ($(wc -c <"$APK" | tr -d ' ') bytes)"

# --- 2. a booted emulator, with the APK installed -----------------------------

# Everything the device can tell about a failure. Safe to print: nobody signed
# in, so neither the screen nor the log holds a credential.
diagnostics() {
  {
    echo "--- screen (texts and descriptions) ---"
    screen_texts || true
    echo "--- logcat: crash buffer ---"
    adb logcat -d -b crash 2>/dev/null | tail -n 80 || true
    echo "--- logcat: last 200 lines ---"
    adb logcat -d -t 200 2>/dev/null || true
  } >&2
}

fail_on_device() {
  echo "FAIL — $1" >&2
  diagnostics
  exit 1
}

# The emulator's own output is the only thing that says why it did not boot
# (no KVM permission, a bad AVD, a missing library), so a boot failure prints it.
fail_to_boot() {
  echo "FAIL — $1" >&2
  {
    echo "--- adb devices ---"
    adb devices -l 2>&1 || true
    echo "--- emulator output ---"
    cat "$WORK/emulator.log" 2>/dev/null || true
  } >&2
  exit 1
}

# One budget for the whole boot, from process start to sys.boot_completed. There
# is no `adb wait-for-device`: it has no timeout, so an emulator that died at
# start would hang the step until the pipeline's own limit.
wait_for_emulator() {
  local elapsed=0 booted
  while :; do
    booted=$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
    [ "$booted" != 1 ] || break
    kill -0 "$EMULATOR_PID" 2>/dev/null \
      || fail_to_boot "the emulator exited before the device booted"
    [ "$elapsed" -lt "$BOOT_TIMEOUT_SEC" ] \
      || fail_to_boot "emulator boot timed out after ${BOOT_TIMEOUT_SEC}s"
    sleep "$BOOT_POLL_DELAY"
    elapsed=$((elapsed + BOOT_POLL_DELAY))
  done
  adb shell input keyevent 82 >/dev/null 2>&1 || true
}

# Output is captured and then matched throughout this script, never piped into
# `grep -q`: grep exits at the first match, the writer is killed by SIGPIPE if
# it has more to say, and under `pipefail` that turns a match into a failure.
avds=$(avdmanager list avd 2>/dev/null || true)
grep -q "Name: ${AVD_NAME}" <<<"$avds" \
  || fail "AVD ${AVD_NAME} is not in this image — run inside \`Dockerfile.android --target emulator\` built for API ${ANDROID_API_LEVEL}"

# The same emulator the instrumented lanes boot
# (scripts/run-android-instrumented-ci.sh).
EMULATOR_ARGS=(
  -avd "$AVD_NAME"
  -no-window
  -no-audio
  -no-boot-anim
  -gpu swiftshader_indirect
  -no-snapshot-save
  -no-snapshot-load
)
if [ -c /dev/kvm ]; then
  EMULATOR_ARGS+=(-accel on)
else
  echo "WARNING: /dev/kvm not available — x86_64 emulator will be slow without hardware acceleration" >&2
  EMULATOR_ARGS+=(-accel off -no-accel)
fi

BOOT_START=$(date +%s)
emulator "${EMULATOR_ARGS[@]}" >"$WORK/emulator.log" 2>&1 &
EMULATOR_PID=$!
wait_for_emulator
echo "timing: emulator boot took $(($(date +%s) - BOOT_START))s"

adb install -r -t "$APK" || fail "adb install of the downloaded APK failed"
installed=$(adb shell dumpsys package "$PACKAGE" | tr -d '\r' \
  | sed -n 's/^[[:space:]]*versionName=//p' | head -n 1)
[ "$installed" = "$RELEASE" ] \
  || fail "the installed $PACKAGE is version '${installed:-<not installed>}', expected $RELEASE"
echo "ok — installed $PACKAGE $installed"

# --- 3. it starts, stays up, and shows the signed-out screen ------------------

# The window's accessibility tree as XML. Empty when the dump fails, which it
# does while a window is animating; callers poll.
ui_dump() {
  adb shell uiautomator dump /data/local/tmp/smoke-ui.xml >/dev/null 2>&1 || return 0
  adb exec-out cat /data/local/tmp/smoke-ui.xml 2>/dev/null || true
}

# One node per line, so a node's attributes can be read together.
ui_nodes() {
  ui_dump | sed 's/>/>\n/g'
}

screen_texts() {
  ui_nodes | grep -oE '(text|content-desc)="[^"]+"' || true
}

# A crash is the package's FATAL EXCEPTION (or native crash) in the crash
# buffer, or the process gone. Checked on every poll, so a crash a few seconds
# after a good first frame still fails.
assert_alive() {
  local crashes
  crashes=$(adb logcat -d -b crash 2>/dev/null || true)
  if grep -qF "Process: $PACKAGE," <<<"$crashes"; then
    fail_on_device "$PACKAGE crashed after launch"
  fi
  [ -n "$(adb shell pidof "$PACKAGE" 2>/dev/null | tr -d '\r')" ] \
    || fail_on_device "the $PACKAGE process is not running"
}

# wait_for_screen <what, for the failure message> <grep -E pattern over nodes>
# Prints the first matching node.
wait_for_screen() {
  local what=$1 pattern=$2 elapsed=0 node
  while :; do
    assert_alive
    node=$(ui_nodes | grep -E "$pattern" | head -n 1 || true)
    if [ -n "$node" ]; then
      printf '%s\n' "$node"
      return 0
    fi
    [ "$elapsed" -lt "$SCREEN_TIMEOUT_SEC" ] \
      || fail_on_device "the app never showed $what (waited ${SCREEN_TIMEOUT_SEC}s)"
    sleep "$POLL_DELAY"
    elapsed=$((elapsed + POLL_DELAY))
  done
}

adb logcat -c >/dev/null 2>&1 || true
# `am start` exits 0 even when it could not start the activity.
started=$(adb shell am start -W -n "$PACKAGE/$ACTIVITY" 2>&1 | tr -d '\r') || true
grep -q '^Status: ok' <<<"$started" \
  || fail_on_device "could not start $PACKAGE/$ACTIVITY: $started"

# A fresh install holds no session, so this is the screen it must settle on.
wait_for_screen "the signed-out screen ('Sign in to continue')" 'text="Sign in to continue"' >/dev/null
resumed=$(adb shell dumpsys activity activities | tr -d '\r' | grep 'ResumedActivity' || true)
grep -qF "$PACKAGE/$ACTIVITY" <<<"$resumed" \
  || fail_on_device "$PACKAGE/$ACTIVITY is not the resumed activity"
echo "ok — $PACKAGE started and shows the signed-out screen"

# --- 4. the installed app reaches the deployed host ---------------------------

# The menu's health line is the app's own GET /health against the host the APK
# was built for (BuildConfig.BASE_URL), retried before it reports a failure.
menu=$(wait_for_screen "its menu button" 'content-desc="Open main menu"')
bounds=$(printf '%s\n' "$menu" \
  | sed -nE 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/p')
[ -n "$bounds" ] || fail_on_device "could not read the menu button's bounds from: $menu"
# shellcheck disable=SC2086 # four integers, split on purpose
set -- $bounds
adb shell input tap "$((($1 + $3) / 2))" "$((($2 + $4) / 2))"

verdict=$(wait_for_screen "a server health verdict in its menu" 'text="(Server healthy at |Health check failed: )' \
  | grep -oE 'text="[^"]*"' | head -n 1)
[ "$verdict" = "text=\"Server healthy at $BASE_URL\"" ] \
  || fail_on_device "the app did not reach $BASE_URL/health from the device: its menu says $verdict"
assert_alive
echo "ok — the installed app reached $BASE_URL/health from the device"

echo "Android live smoke passed: $PACKAGE $RELEASE from $BASE_URL"
