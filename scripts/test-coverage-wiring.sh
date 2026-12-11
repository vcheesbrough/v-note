#!/bin/sh
# CI `coverage-wiring-validation`: the coverage report (#338) is wired into the
# test runs and stays a report.
#
# The report is two tables in two step logs: `rust-test` (cargo-llvm-cov, in
# Dockerfile.rust-ci) and `build-android` (JaCoCo, in Dockerfile.android). Nothing
# reads them, so nothing fails when one stops being printed, and the two ways it
# could turn harmful are just as quiet: a threshold flag would make a measurement
# a gate, and `enableAndroidTestCoverage` would ship a JaCoCo-instrumented APK.
# This holds all of it, then breaks a copy of each file to prove every check bites.
#
# POSIX sh, no dependencies.
set -eu

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
RUST_CI=Dockerfile.rust-ci
ANDROID=Dockerfile.android
GRADLE=android/app/build.gradle.kts

# Dockerfile instructions only: comments may name anything.
code() {
  grep -v '^[[:space:]]*\(#\|//\)' "$1"
}

# check <root>: prints one line per broken rule, exits non-zero if any.
check() {
  root="$1"
  bad=0
  rule() {
    echo "  broken: $1"
    bad=1
  }

  rust="$(code "$root/$RUST_CI")"
  # The suite runs once, instrumented, with the selection the lint stage also
  # uses. A bare `cargo test` beside it would compile and run everything twice;
  # one instead of it would drop the report.
  echo "$rust" | grep -qF 'cargo llvm-cov --no-report -p protocol -p frontend -p server --features server/postgres-tests' ||
    rule "$RUST_CI: tests do not run under cargo llvm-cov with the full selection"
  echo "$rust" | grep -q 'cargo test' &&
    rule "$RUST_CI: a bare cargo test runs beside the instrumented one"
  echo "$rust" | grep -qF 'cargo llvm-cov report --summary-only' ||
    rule "$RUST_CI: the coverage table is not printed"
  echo "$rust" | grep -q -e '--fail-under' -e '--fail-uncovered' &&
    rule "$RUST_CI: a coverage threshold makes the report a gate"
  echo "$rust" | grep -q '^ARG CARGO_LLVM_COV_SHA256=[0-9a-f]\{64\}$' ||
    rule "$RUST_CI: cargo-llvm-cov is not pinned to a sha256"
  echo "$rust" | grep -qF 'sha256sum -c' ||
    rule "$RUST_CI: the cargo-llvm-cov download is not verified"

  code "$root/$ANDROID" | grep -qF ':app:devDebugUnitTestCoverageSummary' ||
    rule "$ANDROID: the builder does not print the unit-test coverage table"

  gradle="$(code "$root/$GRADLE")"
  echo "$gradle" | grep -q 'enableUnitTestCoverage = true' ||
    rule "$GRADLE: unit-test coverage is off"
  echo "$gradle" | grep -q 'enableAndroidTestCoverage' &&
    rule "$GRADLE: enableAndroidTestCoverage would instrument the APK that ships"

  return "$bad"
}

FAILED=0
pass() { echo "ok: $1"; }
fail() {
  echo "FAIL: $1" >&2
  FAILED=1
}

if out="$(check "$ROOT")"; then
  pass "the repo's coverage wiring holds"
else
  echo "$out" >&2
  fail "the repo's coverage wiring is broken"
fi

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# mutant <name> <file> <sed script>: a copy of the three files with one edit
# must be refused. `cmp` first: a sed script that no longer matches anything
# would otherwise pass as "refused" without mutating.
mutant() {
  name="$1"
  file="$2"
  script="$3"
  dir="$TMP/$name"
  mkdir -p "$dir/android/app"
  for f in "$RUST_CI" "$ANDROID" "$GRADLE"; do cp "$ROOT/$f" "$dir/$f"; done
  sed "$script" "$ROOT/$file" >"$dir/$file"
  if cmp -s "$ROOT/$file" "$dir/$file"; then
    fail "mutant '$name' changed nothing in $file"
  elif check "$dir" >/dev/null; then
    fail "mutant '$name' was accepted"
  else
    pass "refuses: $name"
  fi
}

mutant "tests back on plain cargo test" "$RUST_CI" \
  's/cargo llvm-cov --no-report/cargo test/'
mutant "a crate dropped from the measured run" "$RUST_CI" \
  's/ -p frontend -p server --features/ -p server --features/'
mutant "a cargo test added beside the instrumented run" "$RUST_CI" \
  's/^\(.*\)cargo llvm-cov --no-report\(.*\)$/\1cargo test; cargo llvm-cov --no-report\2/'
mutant "the Rust table not printed" "$RUST_CI" \
  's/cargo llvm-cov report --summary-only/cargo llvm-cov report --lcov/'
mutant "a Rust coverage threshold" "$RUST_CI" \
  's/report --summary-only/report --summary-only --fail-under-lines 80/'
mutant "cargo-llvm-cov unpinned" "$RUST_CI" \
  's/^ARG CARGO_LLVM_COV_SHA256=.*/ARG CARGO_LLVM_COV_SHA256=/'
mutant "the cargo-llvm-cov download unverified" "$RUST_CI" \
  's/sha256sum -c/true/'
mutant "the Android table not printed" "$ANDROID" \
  '/:app:devDebugUnitTestCoverageSummary/d'
mutant "Android unit-test coverage off" "$GRADLE" \
  's/enableUnitTestCoverage = true/enableUnitTestCoverage = false/'
mutant "an instrumented APK" "$GRADLE" \
  's/^\( *\)enableUnitTestCoverage = true/&\n\1enableAndroidTestCoverage = true/'

if [ "$FAILED" -ne 0 ]; then
  echo "coverage wiring: FAILED" >&2
  exit 1
fi
echo "coverage wiring OK"
