#!/usr/bin/env bash
# Test scripts/smoke-android-live.sh without a deployment, an emulator or adb.
#
# Why this exists: like the other post-deploy smokes, the Android one (#457)
# only ever runs after a deployment, against shared infrastructure, so a broken
# assertion in it would be found by the next bad deploy passing rather than by
# CI. Everything it asks of the device goes through `adb`, so `adb`, `emulator`
# and `avdmanager` are replaced on PATH by stubs that answer as a device would,
# and the deployed host by a local stub serving /health and /dl/apk:
#
#   missing-*        → a required variable is unset      → fails before anything runs
#   app-down         → /health never answers 2xx         → fails, emulator never boots
#   stale-apk        → /dl/apk names another release     → fails, emulator never boots
#   no-disposition   → /dl/apk has no Content-Disposition → fails, emulator never boots
#   slow-apk-router  → /dl/apk lacks the header at first  → retries, passes
#   no-avd           → the image holds no AVD            → fails, emulator never boots
#   emulator-exits / never-boots → the device never boots → fails with the emulator's output
#   healthy          → installs, starts, taps the menu, reads "Server healthy" → passes
#   slow-health      → the verdict arrives after "Checking…" → passes
#   install-fails / wrong-version / start-fails / crash / dead / wrong-screen /
#   not-resumed / unhealthy / other-host → each fails
#
# `pkill` is stubbed too: the script's cleanup would otherwise signal whatever
# real emulator the machine running this test happens to have.

set -euo pipefail

cd "$(dirname "$0")/.."

PORT="${TEST_PORT:-18457}"
WORK=$(mktemp -d)
STUB_PID=""
RELEASE=0.100.7
PACKAGE=link.desync.sovereignnotes.dev
ACTIVITY=link.desync.sovereignnotes.MainActivity
failures=0

cleanup() {
  [ -n "$STUB_PID" ] && kill "$STUB_PID" 2>/dev/null || true
  rm -rf "$WORK"
}
trap cleanup EXIT

mkdir -p "$WORK/bin" "$WORK/state"

cat > "$WORK/bin/emulator" <<'STUB'
#!/usr/bin/env bash
echo "emulator $*" >> "$STUB_LOG"
echo "emulator: stub emulator output"
# A real emulator stays up; the stub does when a case needs it to.
[ -z "${STUB_EMULATOR_STAYS_SEC:-}" ] || exec sleep "$STUB_EMULATOR_STAYS_SEC"
STUB
cat > "$WORK/bin/avdmanager" <<'STUB'
#!/usr/bin/env bash
[ -n "${STUB_NO_AVD:-}" ] || echo "    Name: sovereign-notes-ci-api-36"
STUB
cat > "$WORK/bin/pkill" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB

# The device. Its screen is one line of XML, as `uiautomator dump` writes it:
# the signed-out library until the menu button is tapped, then the menu, whose
# health line reads "Checking…" for STUB_CHECKING_POLLS dumps before the verdict.
cat > "$WORK/bin/adb" <<'STUB'
#!/usr/bin/env bash
node() { # node <text> <content-desc> <bounds>
  printf '<node index="0" text="%s" resource-id="" class="android.view.View" package="link.desync.sovereignnotes.dev" content-desc="%s" clickable="true" bounds="%s" />' "$1" "$2" "$3"
}
screen() {
  printf '<?xml version="1.0" encoding="UTF-8" standalone="yes" ?><hierarchy rotation="0">'
  if [ -e "$STUB_STATE/tapped" ]; then
    polls=$(cat "$STUB_STATE/polls" 2>/dev/null || echo 0)
    echo $((polls + 1)) > "$STUB_STATE/polls"
    if [ "$polls" -lt "${STUB_CHECKING_POLLS:-0}" ]; then
      node "Checking server health…" "" "[0,231][600,300]"
    else
      node "${STUB_HEALTH-Server healthy at $STUB_BASE_URL}" "" "[0,231][600,300]"
    fi
  else
    node "" "Open main menu" "[0,84][147,231]"
    node "Sovereign Notes" "" "[147,84][900,231]"
    node "${STUB_SCREEN_TITLE-Sign in to continue}" "" "[42,300][1038,400]"
  fi
  printf '</hierarchy>'
}
case "$*" in
  "emu kill" | "logcat -c" | "devices -l") ;;
  "shell getprop sys.boot_completed") [ -n "${STUB_NEVER_BOOTS:-}" ] || printf '1\r\n' ;;
  "shell input keyevent 82") ;;
  "shell input tap "*)
    echo "adb $*" >> "$STUB_LOG"
    touch "$STUB_STATE/tapped"
    ;;
  "install "*)
    echo "adb $*" >> "$STUB_LOG"
    exit "${STUB_INSTALL_EXIT:-0}"
    ;;
  "shell dumpsys package "*)
    echo "adb $*" >> "$STUB_LOG"
    printf 'Packages:\r\n  Package [%s] (abc):\r\n    versionCode=100007 minSdk=26 targetSdk=36\r\n    versionName=%s\r\n' "$4" "$STUB_VERSION_NAME"
    ;;
  "shell am start "*)
    echo "adb $*" >> "$STUB_LOG"
    printf '%s\r\n' "${STUB_AM_START-Status: ok}"
    ;;
  "logcat -d -b crash")
    if [ -n "${STUB_CRASH:-}" ]; then
      printf 'E AndroidRuntime: FATAL EXCEPTION: main\nE AndroidRuntime: Process: %s, PID: 4242\n' "$STUB_CRASH"
      # A deep trace after the matching line: more than one pipe buffer, so a
      # reader that stops at the first match leaves this writer with SIGPIPE.
      for i in $(seq 1 "${STUB_CRASH_FRAMES:-0}"); do
        echo "E AndroidRuntime:     at link.desync.sovereignnotes.Frame.call$i(Frame.kt:$i)"
      done
    fi
    ;;
  "logcat -d -t 200") echo "stub logcat line" ;;
  "shell pidof "*) [ -n "${STUB_DEAD:-}" ] || printf '4242\r\n' ;;
  "shell uiautomator dump "*) ;;
  "exec-out cat "*) screen ;;
  "shell dumpsys activity activities")
    printf '  topResumedActivity=ActivityRecord{1a2b3c u0 %s t12}\r\n' "${STUB_RESUMED-link.desync.sovereignnotes.dev/link.desync.sovereignnotes.MainActivity}"
    # As above: plenty after the match, and on lines the script's own
    # 'ResumedActivity' filter lets through — that filter is the writer.
    for i in $(seq 1 20000); do printf '    ResumedActivity: ActivityRecord{other #%s}\r\n' "$i"; done
    ;;
  *)
    echo "unexpected adb call: $*" >> "$STUB_LOG"
    exit 64
    ;;
esac
STUB
chmod +x "$WORK/bin/emulator" "$WORK/bin/avdmanager" "$WORK/bin/pkill" "$WORK/bin/adb"

# The deployed host: /health, and /dl/apk with whatever Content-Disposition the
# file named by argv[2] holds (none when the file is empty). Requests are logged
# to argv[3] so the test can see which URL was asked for. While the file named
# by argv[4] exists, /dl/apk answers as the app's catch-all would while the APK
# router is not back — no header — and the file is removed: one miss per touch.
python3 - "$PORT" "$WORK/disposition" "$WORK/requests" "$WORK/apk-router-down" <<'PY' &
import os
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        with open(sys.argv[3], "a") as log:
            log.write(self.path + "\n")
        if self.path == "/health":
            self.send_response(200)
            self.end_headers()
        elif self.path.split("?")[0] == "/dl/apk":
            self.send_response(200)
            disposition = open(sys.argv[2]).read().strip()
            if os.path.exists(sys.argv[4]):
                os.remove(sys.argv[4])
                disposition = ""
            if disposition:
                self.send_header("Content-Disposition", disposition)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.end_headers()
            self.wfile.write(b"not really an apk")
        else:
            self.send_response(404)
            self.end_headers()

    def log_message(self, *_):
        pass


HTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
PY
STUB_PID=$!

for _ in $(seq 1 50); do
  curl -fsS -o /dev/null "http://127.0.0.1:$PORT/health" 2>/dev/null && break
  sleep 0.1
done

check() {
  if [ "$1" = 0 ]; then
    echo "  ok   — $2"
  else
    echo "  FAIL — $2"
    failures=$((failures + 1))
  fi
}

# run <mode> [env overrides…] — runs the script against a healthy host and
# device, then applies the overrides (`VAR=` unsets by emptying). The host
# serves this release's APK unless $WORK/disposition was rewritten first.
run() {
  local mode=$1
  shift
  : > "$WORK/log"
  : > "$WORK/requests"
  rm -f "$WORK/state/tapped" "$WORK/state/polls"
  set +e
  env PATH="$WORK/bin:$PATH" ANDROID_HOME="$WORK/no-sdk" \
    STUB_LOG="$WORK/log" STUB_STATE="$WORK/state" \
    STUB_BASE_URL="http://127.0.0.1:$PORT" STUB_VERSION_NAME="$RELEASE" \
    SOVEREIGN_NOTES_HOST="127.0.0.1:$PORT" SOVEREIGN_NOTES_RELEASE="$RELEASE" \
    SMOKE_SCHEME=http SMOKE_ATTEMPTS=2 SMOKE_DELAY=0 \
    SMOKE_SCREEN_TIMEOUT_SEC=1 SMOKE_POLL_DELAY=1 \
    "$@" ./scripts/smoke-android-live.sh > "$WORK/out" 2>&1
  status=$?
  set -e
  if grep -q '^unexpected adb call' "$WORK/log"; then
    check 1 "$mode: only asks the device what the stub knows ($(grep '^unexpected adb call' "$WORK/log" | head -n 1))"
  fi
}

serve_release() {
  if [ -n "$1" ]; then
    printf 'attachment; filename="sovereign-notes-%s-dev-debug.apk"\n' "$1" > "$WORK/disposition"
  else
    : > "$WORK/disposition"
  fi
}

booted() { grep -q '^emulator ' "$WORK/log"; }
installed() { grep -q '^adb install ' "$WORK/log"; }
says() { grep -qF -- "$1" "$WORK/out"; }

# fails <mode> <what the output must say> — the run failed, and said why.
fails() {
  [ "$status" != 0 ]
  check $? "$1: fails"
  says "$2"
  check $? "$1: says '$2'"
}

serve_release "$RELEASE"

echo "==> missing inputs fail before anything runs"
for var in SOVEREIGN_NOTES_HOST SOVEREIGN_NOTES_RELEASE; do
  run "missing-$var" "$var="
  fails "missing-$var" "$var must be set"
  ! booted && [ ! -s "$WORK/requests" ]
  check $? "missing-$var: asks nothing of the host or the device"
done

echo "==> a host that never becomes healthy fails before the emulator boots"
run app-down SOVEREIGN_NOTES_HOST="127.0.0.1:1"
fails app-down "/health never answered 2xx"
! booted
check $? "app-down: the emulator never boots"

echo "==> an APK that is not this release fails before the emulator boots"
serve_release 0.99.4
run stale-apk
fails stale-apk "is not release $RELEASE"
says 'sovereign-notes-0.99.4-dev-debug.apk'
check $? "stale-apk: names the release the host served"
! booted && ! installed
check $? "stale-apk: the emulator never boots and nothing is installed"

serve_release ""
run no-disposition
fails no-disposition "Content-Disposition is '<absent>'"
! booted
check $? "no-disposition: the emulator never boots"

# The filename must be the whole value, not a prefix of it.
printf 'attachment; filename="sovereign-notes-%s-dev-debug.apk.old"\n' "$RELEASE" > "$WORK/disposition"
run near-miss-disposition
fails near-miss-disposition "is not release $RELEASE"
serve_release "$RELEASE"

echo "==> an APK router that is not back yet is waited for"
touch "$WORK/apk-router-down"
run slow-apk-router
check "$status" "slow-apk-router: passes once /dl/apk serves the release"
[ "$(grep -c '^/dl/apk' "$WORK/requests")" = 2 ]
check $? "slow-apk-router: asked /dl/apk again after the answer without the header"

echo "==> an image without the AVD fails before the emulator boots"
run no-avd STUB_NO_AVD=1
fails no-avd "AVD sovereign-notes-ci-api-36 is not in this image"
! booted
check $? "no-avd: the emulator never boots"

echo "==> an emulator that never boots fails, with its own output"
run emulator-exits STUB_NEVER_BOOTS=1
fails emulator-exits "the emulator exited before the device booted"
says "emulator: stub emulator output"
check $? "emulator-exits: prints the emulator's output"
! installed
check $? "emulator-exits: nothing is installed"

run never-boots STUB_NEVER_BOOTS=1 STUB_EMULATOR_STAYS_SEC=5 BOOT_TIMEOUT_SEC=1 SMOKE_BOOT_POLL_DELAY=1
fails never-boots "emulator boot timed out after 1s"
says "emulator: stub emulator output"
check $? "never-boots: prints the emulator's output"

echo "==> a healthy deployment passes"
run healthy
check "$status" "healthy: passes"
grep -qx "/dl/apk?release=$RELEASE" "$WORK/requests"
check $? "healthy: downloads /dl/apk for this release from the host"
grep -q '^emulator -avd sovereign-notes-ci-api-36 -no-window ' "$WORK/log"
check $? "healthy: boots the pre-baked AVD headless"
grep -Eq '^adb install -r -t .*/app\.apk$' "$WORK/log"
check $? "healthy: installs the downloaded APK"
grep -qx "adb shell dumpsys package $PACKAGE" "$WORK/log"
check $? "healthy: reads the installed version of the dev package"
grep -qx "adb shell am start -W -n $PACKAGE/$ACTIVITY" "$WORK/log"
check $? "healthy: starts MainActivity of the dev package"
# The stub's menu button is [0,84][147,231].
grep -qx 'adb shell input tap 73 157' "$WORK/log"
check $? "healthy: taps the centre of the menu button"
says "the installed app reached http://127.0.0.1:$PORT/health from the device"
check $? "healthy: reports the app's own health verdict"

echo "==> a verdict that takes a few polls still passes"
run slow-health STUB_CHECKING_POLLS=2 SMOKE_SCREEN_TIMEOUT_SEC=10
check "$status" "slow-health: waits through 'Checking server health…'"

echo "==> each way the install or launch can go wrong fails"
run install-fails STUB_INSTALL_EXIT=1
fails install-fails "adb install of the downloaded APK failed"

run wrong-version STUB_VERSION_NAME=0.99.4
fails wrong-version "is version '0.99.4', expected $RELEASE"

run start-fails STUB_AM_START="Error type 3"
fails start-fails "could not start $PACKAGE/$ACTIVITY"

run crash STUB_CRASH="$PACKAGE"
fails crash "$PACKAGE crashed after launch"
says "FATAL EXCEPTION"
check $? "crash: prints the crash buffer"

# The trace runs on long after the line that names the package.
run deep-crash STUB_CRASH="$PACKAGE" STUB_CRASH_FRAMES=20000
fails deep-crash "$PACKAGE crashed after launch"

# Another app's crash on the same device is not this smoke's failure.
run other-crash STUB_CRASH="com.android.systemui"
check "$status" "other-crash: another package's crash does not fail the smoke"

run dead STUB_DEAD=1
fails dead "the $PACKAGE process is not running"

run wrong-screen STUB_SCREEN_TITLE="Checking access"
fails wrong-screen "the app never showed the signed-out screen"
says 'text="Checking access"'
check $? "wrong-screen: prints what the screen showed instead"

run not-resumed STUB_RESUMED="com.android.launcher3/.Launcher"
fails not-resumed "$PACKAGE/$ACTIVITY is not the resumed activity"

echo "==> an app that cannot reach the deployed host fails"
run unhealthy STUB_HEALTH="Health check failed: Unable to resolve host"
fails unhealthy "the app did not reach http://127.0.0.1:$PORT/health from the device"
says "Health check failed: Unable to resolve host"
check $? "unhealthy: gives the app's reason"

# Healthy, but against a host other than the one deployed: an APK built for
# another environment.
run other-host STUB_HEALTH="Server healthy at https://elsewhere.example"
fails other-host "the app did not reach http://127.0.0.1:$PORT/health from the device"

run no-verdict STUB_CHECKING_POLLS=1000
fails no-verdict "the app never showed a server health verdict"

if [ "$failures" != 0 ]; then
  echo
  echo "smoke-android-live test FAILED ($failures check(s))"
  exit 1
fi
echo
echo "smoke-android-live test OK"
