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

STAGE="$(mktemp -d "${TMPDIR:-/tmp}/dsh-ds-engine.XXXXXX")"
trap 'rm -rf "$STAGE"' EXIT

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
  # The inherited cpuset may be narrower than all CPUs on this device.
  while read -r field value; do
    if [ "$field" = Cpus_allowed_list: ]; then ALL=$value; break; fi
  done < /proc/self/status
  if command -v taskset >/dev/null 2>&1; then
    MIN_F=""
    for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq; do
      [ -r "$f" ] || continue
      read -r v < "$f" || continue
      [ -z "$MIN_F" ] || [ "$v" -lt "$MIN_F" ] && MIN_F="$v"
    done
    for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq; do
      [ -r "$f" ] || continue
      d=${f%/cpufreq/cpuinfo_max_freq}
      c=${d##*cpu}
      read -r v < "$f" || continue
      [ "$v" -gt "$MIN_F" ] && BIG="${BIG:+$BIG,}$c"
    done
  fi
  BOOSTED=0
  # Do not change nice permanently. Node threads inherit the launch thread's nice level.
  if [ -n "$BIG" ] && [ -n "$ALL" ]; then
    taskset -pc "$BIG" "$TARGET" >/dev/null 2>&1 && BOOSTED=1 || true
  fi
  if command -v uclampset >/dev/null 2>&1; then
    uclampset -m 1024 -p "$TARGET" >/dev/null 2>&1 && BOOSTED=1 || true
  fi
  if [ "$BOOSTED" = 1 ]; then
    # The preloader signals readiness inside this private per-launch directory.
    # A failed or disabled preloader must not leave the process pinned.
    SIGNAL_DIR=$(mktemp -d "/tmp/dsh-boot-$TARGET.XXXXXXXX" 2>/dev/null) || SIGNAL_DIR=''
    export DSH_GO_BOOST_DIR="$SIGNAL_DIR"
    ( (
      ticks=0
      while [ "$ticks" -lt 32 ] && kill -0 "$TARGET" 2>/dev/null; do
        [ -n "$SIGNAL_DIR" ] && [ -d "$SIGNAL_DIR/ready" ] && break
        sleep 0.25 || break
        ticks=$((ticks + 1))
      done
      if [ -n "$SIGNAL_DIR" ]; then rmdir "$SIGNAL_DIR/ready" "$SIGNAL_DIR" 2>/dev/null || true; fi
      [ "$(readlink /proc/"$TARGET"/exe)" = "$CUR/opt/node/bin/node" ] || exit 0
      for cp in "$TARGET" $(pgrep -P "$TARGET" 2>/dev/null || true); do
        [ -n "$ALL" ] && taskset -apc "$ALL" "$cp" >/dev/null 2>&1 || true
        command -v uclampset >/dev/null 2>&1 && uclampset -a -m 0 -p "$cp" >/dev/null 2>&1 || true
      done
    ) </dev/null >/dev/null 2>&1 & )
  fi
  exec "$CUR/opt/node/bin/node" --import="$CUR/opt/dsh-go/boot-cache.mjs" "$CUR/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" "$@"
fi
exec "$CUR/opt/node/bin/node" "$CUR/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" "$@"
EOF
chmod 755 "$STAGE/bin/dsh"

mkdir -p "$OUT_DIR"
OUT_ARCHIVE="$OUT_DIR/dsh-engine-$ABI.tar.xz"
echo "[droidspaces-engine] packing $OUT_ARCHIVE"
bash "$HERE/build-runtime.sh" --droidspaces "$ABI" "$STAGE/bin/dsh" "$OUT_ARCHIVE"

(cd "$OUT_DIR" && sha256sum "dsh-engine-$ABI.tar.xz" > "dsh-engine-$ABI.tar.xz.sha256")
ls -lh "$OUT_ARCHIVE"
