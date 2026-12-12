#!/usr/bin/env bash
# The rename guard (#658): the product is Sovereign Notes, and its old name must
# not come back in a path or in a file's contents.
#
# Usage: scripts/test-no-old-name.sh [--self-test-only]
#
# Fails on any spelling of the old name (hyphenated, joined, underscored or spaced, in
# any case) and on the rejected short form, anywhere in the files git tracks.
# The allowlist is exactly two things, and adding a third is a decision:
#
#   1. The legacy database import, which has to name the old database, role,
#      network and container to copy from them: deploy/docker-compose.legacy-db.yml.
#   2. The bored board, whose slug keeps the old name until the board itself is
#      renamed: its URL, and the one link in AGENTS.md whose text is the slug.
#
# The patterns below are written so that this file does not match itself.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

OLD_NAME='v[-_]?note|(^|[^a-z])v[ ]note|sov''notes'
ALLOWED_FILE='deploy/docker-compose.legacy-db.yml'
BOARD_SLUG='v[-]notes'
BOARD_URL="bored\\.desync\\.link/boards/$BOARD_SLUG"
BOARD_LINK_TEXT="\\[$BOARD_SLUG\\]\\(https://$BOARD_URL"

# Print every offending `path` or `path:line:text` in the repository at $1.
offences() {
  local repo="$1"
  git -C "$repo" ls-files | grep -Ei -- "$OLD_NAME" || true
  # -I: skip binary files. `|| true`: no match is the passing case.
  { git -C "$repo" grep -nIEi -e "$OLD_NAME" -- . ":(exclude)$ALLOWED_FILE" || true; } |
    while IFS= read -r hit; do
      text="${hit#*:*:}"
      # Remove the board's link text and URL, then look again: a line may hold
      # an allowed link *and* something that is not.
      rest="$(printf '%s' "$text" | sed -E "s#$BOARD_LINK_TEXT#(#g; s#$BOARD_URL##g")"
      if printf '%s' "$rest" | grep -qEi -- "$OLD_NAME"; then
        printf '%s\n' "$hit"
      fi
    done
}

# The guard is only worth having if it fails when it should. Prove it on a
# throwaway repository: every spelling is caught, in content and in a path, and
# neither allowlist entry hides anything beyond itself.
self_test() {
  local work failures=0 hyphen under joined
  work="$(mktemp -d)"
  trap 'rm -rf "$work"' RETURN
  hyphen="v""-note" under="V""_NOTE" joined="VNo""te"
  git -C "$work" init -q
  mkdir -p "$work/deploy" "$work/docs" "$work/src/$joined"
  printf 'image: %s-server\n' "$hyphen" > "$work/a.yml"
  printf '%s_HOST=x\n' "$under" > "$work/b.env"
  printf 'class %sApplication\n' "$joined" > "$work/c.kt"
  printf 'short form: %s\n' "sov""notes" > "$work/d.md"
  printf 'clean\n' > "$work/src/$joined/path-only.txt"
  printf 'POSTGRES_DB: %s\n' "${under,,}" > "$work/$ALLOWED_FILE"
  printf '[board](https://bored.desync.link/boards/%ss?card=1)\n' "$hyphen" > "$work/docs/allowed.md"
  printf '[%ss](https://bored.desync.link/boards/%ss)\n' "$hyphen" "$hyphen" >> "$work/docs/allowed.md"
  printf '[board](https://bored.desync.link/boards/%ss) and the %s image\n' "$hyphen" "$hyphen" > "$work/docs/mixed.md"
  printf 'the %ss board\n' "$hyphen" > "$work/docs/bare-slug.md"
  printf 'Sovereign Notes, sovereign-notes, sovereign_notes, an env note\n' > "$work/clean.md"
  git -C "$work" add -A

  local found
  found="$(offences "$work")"
  for expected in 'a.yml:1:' 'b.env:1:' 'c.kt:1:' 'd.md:1:' "src/$joined/path-only.txt" \
    'docs/mixed.md:1:' 'docs/bare-slug.md:1:'; do
    if ! grep -qF -- "$expected" <<<"$found"; then
      echo "  FAIL — self-test: '$expected' was not reported" >&2
      failures=$((failures + 1))
    fi
  done
  for allowed in "$ALLOWED_FILE" 'docs/allowed.md' 'clean.md'; do
    if grep -qF -- "$allowed" <<<"$found"; then
      echo "  FAIL — self-test: '$allowed' was reported but is allowed" >&2
      failures=$((failures + 1))
    fi
  done
  if [ "$failures" -ne 0 ]; then
    echo "rename guard self-test: $failures check(s) failed" >&2
    return 1
  fi
  echo "  ok   — self-test: every spelling is caught and the allowlist hides only itself"
}

self_test
[ "${1:-}" = "--self-test-only" ] && exit 0

found="$(offences "$ROOT")"
if [ -n "$found" ]; then
  echo "$found" >&2
  echo "rename guard: the old product name appears in $(wc -l <<<"$found") place(s) above (#658)." >&2
  echo "Use Sovereign Notes / sovereign-notes / sovereign_notes; see scripts/test-no-old-name.sh for the allowlist." >&2
  exit 1
fi
echo "  ok   — no old product name outside the allowlist"
