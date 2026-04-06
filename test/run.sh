#!/usr/bin/env bash
# powr test suite — runs inside the powr-test container.
# Verifies correctness of powr operations and that no files outside
# powr's declared scope are touched (content, mode, or mtime).
set -euo pipefail

REPO=/repo
export HOME=/tmp/powr-home
export POWR_CACHE_ROOT="$HOME/.local/cache/powr"
export POWR_DATA_ROOT="$HOME/.local/share/powr"
export POWR_QUIET=1

mkdir -p "$HOME"

# Register the repo so powr can find packages.
mkdir -p "$HOME/.config/powr/repos.d"
printf '{:root "%s"}' "$REPO" > "$HOME/.config/powr/repos.d/repo.edn"

# Trust the repo so mise exec works (already done in image, but also at runtime).
mise trust "$REPO" >/dev/null 2>&1 || true

# Invoke powr via -m (same as the installed wrapper does).
powr() { mise exec -C "$REPO" -- bb -cp "$REPO/src" -m powr.core "$@"; }

# ── Canaries ──────────────────────────────────────────────────────────────────

declare -A CANARY_CS CANARY_MODE CANARY_MTIME

canary_create() {
  local rel="$1"
  local path="$HOME/$rel"
  mkdir -p "$(dirname "$path")"
  printf 'canary:%s\n' "$rel" >"$path"
  chmod 644 "$path"
  touch -t 202001010000 "$path"
  CANARY_CS[$rel]=$(sha256sum "$path" | cut -d' ' -f1)
  CANARY_MODE[$rel]=$(stat -c '%a' "$path")
  CANARY_MTIME[$rel]=$(stat -c '%Y' "$path")
}

canary_create ".canary"
canary_create ".config/.canary"
canary_create ".local/bin/.canary"
canary_create ".local/share/.canary"
canary_create ".local/cache/.canary"
canary_create ".config/test/.canary"

# A canary directory with nested content — powr must not recurse into it
mkdir -p "$HOME/.config/canary-dir/subdir"
printf 'canary-dir-root\n' >"$HOME/.config/canary-dir/file.txt"
printf 'canary-dir-sub\n' >"$HOME/.config/canary-dir/subdir/file.txt"
touch -t 202001010000 "$HOME/.config/canary-dir/file.txt" \
  "$HOME/.config/canary-dir/subdir/file.txt" \
  "$HOME/.config/canary-dir/subdir" \
  "$HOME/.config/canary-dir"
CANARY_CS[".config/canary-dir/file.txt"]=$(sha256sum "$HOME/.config/canary-dir/file.txt" | cut -d' ' -f1)
CANARY_CS[".config/canary-dir/subdir/file.txt"]=$(sha256sum "$HOME/.config/canary-dir/subdir/file.txt" | cut -d' ' -f1)
CANARY_MODE[".config/canary-dir/file.txt"]=$(stat -c '%a' "$HOME/.config/canary-dir/file.txt")
CANARY_MODE[".config/canary-dir/subdir/file.txt"]=$(stat -c '%a' "$HOME/.config/canary-dir/subdir/file.txt")
CANARY_MTIME[".config/canary-dir/file.txt"]=$(stat -c '%Y' "$HOME/.config/canary-dir/file.txt")
CANARY_MTIME[".config/canary-dir/subdir/file.txt"]=$(stat -c '%Y' "$HOME/.config/canary-dir/subdir/file.txt")

# ── Test runner ───────────────────────────────────────────────────────────────

PASS=0
FAIL=0

ok() {
  printf '  ok   %s\n' "$1"
  PASS=$((PASS + 1))
}
fail() {
  printf '  FAIL %s\n' "$1"
  FAIL=$((FAIL + 1))
}

expect_ok() {
  local name="$1"
  shift
  local out
  if out=$("$@" 2>&1); then
    ok "$name"
  else
    fail "$name"
    printf '      cmd: %s\n' "$*"
    printf '%s\n' "$out" | sed 's/^/      /'
  fi
}

expect_fail() {
  local name="$1"
  shift
  local out
  if ! out=$("$@" 2>&1); then
    ok "$name (correctly failed)"
  else
    fail "$name (should have failed)"
    printf '      cmd: %s\n' "$*"
    printf '%s\n' "$out" | sed 's/^/      /'
  fi
}

# ── Infrastructure ────────────────────────────────────────────────────────────

echo "==> powr infrastructure"
expect_ok "test-alpha staging"   powr up repo/test-alpha
expect_ok "dep chain (gamma)"    powr up repo/test-gamma
expect_ok "verify after up"      powr verify repo/test-alpha
expect_ok "list shows package"   bash -c 'mise exec -C /repo -- bb -cp /repo/src -m powr.core list | grep -q "repo/test-alpha"'
expect_ok "diff (clean)"         powr diff repo/test-alpha
expect_ok "down"                 powr down repo/test-alpha
expect_fail "prereq-fail"        powr up repo/prereq-fail
expect_fail "cycle detection"    powr up repo/circular-a

# ── Self-install ─────────────────────────────────────────────────────────────

echo "==> self-install"
expect_ok "powr up powr"           powr up repo/powr
expect_ok "wrapper installed"      test -f "$HOME/.local/bin/powr"
expect_ok "wrapper executable"     test -x "$HOME/.local/bin/powr"
expect_ok "pkg.fs installed"       test -f "$HOME/.local/lib/powr/src/pkg/fs.bb"
expect_ok "powr.core installed"    test -f "$HOME/.local/lib/powr/src/powr/core.bb"

# ── CLI ───────────────────────────────────────────────────────────────────────

echo "==> CLI"

expect_ok "-m entry point" bash -c 'mise exec -C /repo -- bb -cp /repo/src -m powr.core repo list | grep -q "repo →"'

# add-repo / remove-repo
REPO2=$(mktemp -d)
printf '{:test-alpha "alpha"}' > "$REPO2/packages.edn"
expect_ok   "add-repo"              powr repo add "$REPO2" --name second
expect_ok   "add-repo creates file" test -f "$HOME/.config/powr/repos.d/second.edn"
expect_fail "add-repo duplicate"    powr repo add "$REPO2" --name second
expect_ok   "remove-repo"           powr repo remove second
expect_fail "remove-repo missing"   powr repo remove second
rm -rf "$REPO2"

# Name resolution
expect_ok   "qualified name"        powr up repo/test-alpha

# Ambiguous name detection across two repos
REPO3=$(mktemp -d)
printf '{:test-alpha "alpha"}' > "$REPO3/packages.edn"
powr repo add "$REPO3" --name third >/dev/null
expect_fail "ambiguous bare name"   powr up test-alpha
expect_ok   "qualified resolves"    powr up repo/test-alpha
powr repo remove third >/dev/null
rm -rf "$REPO3"

powr down repo/test-alpha >/dev/null 2>&1 || true

# ── Init commands ─────────────────────────────────────────────────────────────

echo "==> init commands"

INIT_DIR=$(mktemp -d)

# init-repo
expect_ok   "init-repo creates packages.edn"   powr init-repo "$INIT_DIR" --no-register
expect_ok   "packages.edn exists"              test -f "$INIT_DIR/packages.edn"
expect_fail "init-repo duplicate"              powr init-repo "$INIT_DIR" --no-register

# init-repo registers by default
INIT_REG=$(mktemp -d)
expect_ok   "init-repo registers repo"         powr init-repo "$INIT_REG" --name init-test
expect_ok   "repo.edn created"                 test -f "$HOME/.config/powr/repos.d/init-test.edn"
powr repo remove init-test >/dev/null 2>&1 || true
rm -rf "$INIT_REG"

# init-package
expect_ok   "init-package creates package.edn"  powr init-package mypkg --repo "$INIT_DIR"
expect_ok   "package.edn exists"                test -f "$INIT_DIR/mypkg/package.edn"
expect_ok   "package.edn has name"              grep -q ":name" "$INIT_DIR/mypkg/package.edn"
expect_ok   "package.edn has files"             grep -q ":files" "$INIT_DIR/mypkg/package.edn"
expect_ok   "entry added to packages.edn"       grep -q ":mypkg" "$INIT_DIR/packages.edn"
expect_fail "init-package duplicate"            powr init-package mypkg --repo "$INIT_DIR"

# init-package with explicit dir
expect_ok   "init-package with dir arg"         powr init-package otherpkg subdir/otherpkg --repo "$INIT_DIR"
expect_ok   "package.edn in custom dir"         test -f "$INIT_DIR/subdir/otherpkg/package.edn"
expect_ok   "entry added with rel path"         grep -q ":otherpkg" "$INIT_DIR/packages.edn"

rm -rf "$INIT_DIR"

# ── put semantics ────────────────────────────────────────────────────────────

echo "==> put semantics"
expect_ok "zeta up"                   powr up repo/test-zeta
expect_ok "mode preserved (755)"      bash -c 'test "$(stat -c %a "$HOME/.config/test/zeta-script.sh")" = "755"'
expect_ok "mode preserved (644)"      bash -c 'test "$(stat -c %a "$HOME/.config/test/zeta-config.txt")" = "644"'
expect_ok "explicit mode (600)"       bash -c 'test "$(stat -c %a "$HOME/.config/test/zeta-explicit.txt")" = "600"'

ZETA_MTIME=$(stat -c %Y "$HOME/.config/test/zeta-config.txt")
sleep 1
expect_ok "idempotent (no rewrite)"   powr up repo/test-zeta
expect_ok "mtime unchanged"           bash -c 'test "$(stat -c %Y "$HOME/.config/test/zeta-config.txt")" = "'"$ZETA_MTIME"'"'

powr down repo/test-zeta >/dev/null 2>&1 || true

# ── package.edn support ──────────────────────────────────────────────────────

echo "==> package.edn support"
expect_ok "pure-edn package"        powr up repo/test-delta
expect_ok "delta file deployed"     test -f "$HOME/.config/test/delta.txt"
expect_ok "edn+build package"       powr up repo/test-epsilon
expect_ok "epsilon file deployed"   test -f "$HOME/.config/test/epsilon.txt"
expect_ok "epsilon idempotent"      powr up repo/test-epsilon

powr down repo/test-delta repo/test-epsilon >/dev/null 2>&1 || true

# ── Foreign file detection ────────────────────────────────────────────────────

echo "==> foreign file detection"
powr down repo/test-alpha >/dev/null 2>&1 || true
mkdir -p "$HOME/.config/test"
echo "i am a foreign file" >"$HOME/.config/test/hello.txt"

expect_fail "--fail detects foreign file"       powr up --fail repo/test-alpha
expect_ok   "--force overwrites foreign file"   powr up --force repo/test-alpha
expect_ok   "--fail passes once file is tracked" powr up --fail repo/test-alpha

# Orphans
powr down repo/test-alpha >/dev/null 2>&1 || true
powr up --force repo/test-alpha >/dev/null 2>&1 || true
rm -f "$POWR_CACHE_ROOT/staged/repo__test-alpha/files/.config/test/hello.txt"
expect_fail "--fail detects orphan"  powr install --fail repo/test-alpha
expect_ok   "--force removes orphan" powr install --force repo/test-alpha

# ── Canary verification ───────────────────────────────────────────────────────

echo "==> canary check"
for rel in "${!CANARY_CS[@]}"; do
  path="$HOME/$rel"
  if [[ ! -e "$path" ]]; then
    fail "canary deleted: $rel"
    continue
  fi
  cs=$(sha256sum "$path" | cut -d' ' -f1)
  mode=$(stat -c '%a' "$path")
  mtime=$(stat -c '%Y' "$path")
  if [[ "$cs" != "${CANARY_CS[$rel]}" ]]; then
    fail "canary content changed: $rel"
  elif [[ "$mode" != "${CANARY_MODE[$rel]}" ]]; then
    fail "canary mode changed: $rel  (was ${CANARY_MODE[$rel]}, now $mode)"
  elif [[ "$mtime" != "${CANARY_MTIME[$rel]}" ]]; then
    fail "canary mtime changed: $rel"
  else
    ok "canary intact: $rel"
  fi
done

# ── Summary ───────────────────────────────────────────────────────────────────

echo ""
printf '%d passed, %d failed\n' "$PASS" "$FAIL"
[[ $FAIL -eq 0 ]]
