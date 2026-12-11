#!/usr/bin/env bash
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../.." && pwd)"
KOTLINC="${KOTLINC:-kotlinc}"
RUNTIME="$REPO/app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime"
SOURCES=(
  "$RUNTIME"/{DshProcess,LogRedactor,CrashClassifier,RuntimeLogs,ProotTempFiles,LaunchDiagnostics,DirectLaunch,L2sMigration,RuntimeProcessOwnership,SpeechGuest,TawcrootLaunch,TawcrootLinks,ChrootLaunch}.kt
  "$HERE"/cleanup-probe/{AndroidContext,AndroidOs,AndroidProcess,UnusedPhoneContract,DroidspacesContract}.kt
  "$HERE"/startup-probe/*.kt
)
if [[ ${1:-} == --list-sources ]]; then printf '%s\n' "${SOURCES[@]}"; exit 0; fi
OUT="${1:?output jar path required}"
mkdir -p "$(dirname "$OUT")"
"$KOTLINC" "${SOURCES[@]}" -include-runtime -d "$OUT"
