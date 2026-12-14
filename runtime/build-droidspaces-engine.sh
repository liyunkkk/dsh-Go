#!/usr/bin/env bash
# Builds a standalone Droidspaces container engine archive (dsh-engine-<abi>.tar.xz)
# containing only the isolated Node + DSH + pnpm + dsh-go-bridge runtime for
# /opt/dsh-go-runtime/releases/<version>, without Ubuntu base rootfs or proot.
#
# Usage:
#   bash runtime/build-droidspaces-engine.sh arm64-v8a [output-dir]
set -euo pipefail

HERE="$(CDPATH= cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ABI="${1:-arm64-v8a}"
OUT_DIR="${2:-$HERE/out-droidspaces-engine}"

case "$ABI" in
  arm64-v8a|x86_64) ;;
  *) echo "unsupported ABI: $ABI (expected arm64-v8a or x86_64)" >&2; exit 1 ;;
esac

echo "[droidspaces-engine] building base engine inputs via runtime/build-runtime.sh $ABI"
bash "$HERE/build-runtime.sh" "$ABI"

MANIFEST="$HERE/out/$ABI/assets/runtime/manifest.json"
ROOTFS_ARCHIVE="$(python3 -c 'import json,sys; m=json.load(open(sys.argv[1])); print(m.get("rootfs") or m["layers"]["engine"]["asset"])' "$MANIFEST")"
RUNTIME_VER="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["runtimeVersion"])' "$MANIFEST")"
ARCHIVE_PATH="$HERE/out/$ABI/assets/runtime/$ROOTFS_ARCHIVE"

STAGE="$(mktemp -d "${TMPDIR:-/tmp}/dsh-ds-engine.XXXXXX")"
trap 'rm -rf "$STAGE"' EXIT

echo "[droidspaces-engine] extracting isolated engine subset from $ROOTFS_ARCHIVE"
tar -xf "$ARCHIVE_PATH" -C "$STAGE" \
  opt/node \
  opt/dsh \
  opt/dsh-go \
  etc/dsh-app \
  usr/local/lib/node_modules/pnpm

mkdir -p "$STAGE/bin"
cat > "$STAGE/bin/dsh" <<'EOF'
#!/bin/sh
CUR=$(readlink -f /opt/dsh-go-runtime/current 2>/dev/null || echo /opt/dsh-go-runtime/current)
if [ "$1" = web ]; then
  if [ -z "${NODE_COMPILE_CACHE:-}" ]; then
    CC_DIR="/var/cache/dsh-node-compile-cache"
    if mkdir -p "$CC_DIR" 2>/dev/null && [ -w "$CC_DIR" ]; then
      export NODE_COMPILE_CACHE="$CC_DIR"
    elif [ -n "${HOME:-}" ]; then
      CC_DIR="$HOME/.cache/dsh-node-compile-cache"
      mkdir -p "$CC_DIR" 2>/dev/null && [ -w "$CC_DIR" ] && export NODE_COMPILE_CACHE="$CC_DIR"
    fi
  fi
  TARGET="$$"
  BIG=""
  ALL=""
  if command -v taskset >/dev/null 2>&1; then
    MIN_F=""
    for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq; do
      [ -r "$f" ] || continue
      v=$(cat "$f" 2>/dev/null) || continue
      [ -z "$MIN_F" ] || [ "$v" -lt "$MIN_F" ] && MIN_F="$v"
    done
    for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq; do
      [ -r "$f" ] || continue
      d=${f%/cpufreq/cpuinfo_max_freq}
      c=${d##*cpu}
      ALL="${ALL:+$ALL,}$c"
      v=$(cat "$f" 2>/dev/null) || continue
      [ "$v" -gt "$MIN_F" ] && BIG="${BIG:+$BIG,}$c"
    done
  fi
  BOOSTED=0
  if [ -n "$BIG" ] && [ -n "$ALL" ]; then
    taskset -pc "$BIG" "$TARGET" >/dev/null 2>&1 && BOOSTED=1 || true
    renice -n -5 -p "$TARGET" >/dev/null 2>&1 || true
  fi
  if command -v uclampset >/dev/null 2>&1; then
    uclampset -m 1024 -p "$TARGET" >/dev/null 2>&1 && BOOSTED=1 || true
  fi
  if [ "$BOOSTED" = 1 ]; then
    ( (
      sleep 8
      [ -n "$ALL" ] && taskset -apc "$ALL" "$TARGET" >/dev/null 2>&1 || true
      command -v uclampset >/dev/null 2>&1 && uclampset -m 0 -p "$TARGET" >/dev/null 2>&1 || true
      renice -n 0 -p "$TARGET" >/dev/null 2>&1 || true
      for cp in $(pgrep -P "$TARGET" 2>/dev/null || true); do
        [ -n "$ALL" ] && taskset -apc "$ALL" "$cp" >/dev/null 2>&1 || true
        command -v uclampset >/dev/null 2>&1 && uclampset -m 0 -p "$cp" >/dev/null 2>&1 || true
        renice -n 0 -p "$cp" >/dev/null 2>&1 || true
      done
    ) </dev/null >/dev/null 2>&1 & )
  fi
  exec "$CUR/opt/node/bin/node" --import="$CUR/opt/dsh-go/boot-cache.mjs" "$CUR/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" "$@"
fi
exec "$CUR/opt/node/bin/node" "$CUR/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" "$@"
EOF
chmod 755 "$STAGE/bin/dsh"

for name in node npm npx corepack; do
  ln -sfn "../opt/node/bin/$name" "$STAGE/bin/$name"
done
ln -sfn "../usr/local/lib/node_modules/pnpm/bin/pnpm.mjs" "$STAGE/bin/pnpm"
ln -sfn "../usr/local/lib/node_modules/pnpm/bin/pnpx.mjs" "$STAGE/bin/pnpx"
ln -sfn "../usr/local/lib/node_modules/pnpm/bin/pnpm.mjs" "$STAGE/bin/pn"
ln -sfn "../usr/local/lib/node_modules/pnpm/bin/pnpx.mjs" "$STAGE/bin/pnx"

if [ -f "$STAGE/etc/dsh-app/dsh-web.patch.yml" ]; then
  sed 's|/opt/dsh-go/dsh-go-bridge|/opt/dsh-go-runtime/current/opt/dsh-go/dsh-go-bridge|g' \
    "$STAGE/etc/dsh-app/dsh-web.patch.yml" > "$STAGE/etc/dsh-app/dsh-web.droidspaces.patch.yml"
fi

printf '%s\n' "$RUNTIME_VER" > "$STAGE/.dsh-go-version"

mkdir -p "$OUT_DIR"
OUT_ARCHIVE="$OUT_DIR/dsh-engine-$ABI.tar.xz"
echo "[droidspaces-engine] packing $OUT_ARCHIVE"
tar -C "$STAGE" -cf - \
  opt/node \
  opt/dsh \
  opt/dsh-go \
  etc/dsh-app \
  usr/local/lib/node_modules/pnpm \
  bin \
  .dsh-go-version | xz -6 -T4 > "$OUT_ARCHIVE"

(cd "$OUT_DIR" && sha256sum "dsh-engine-$ABI.tar.xz" > "dsh-engine-$ABI.tar.xz.sha256")
ls -lh "$OUT_ARCHIVE"
