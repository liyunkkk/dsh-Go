#!/usr/bin/env python3
"""Generate a slim schema-3 Droidspaces-only runtime manifest (no rootfs archive or proot JNI)."""

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import sys


ROOT = Path(__file__).resolve().parent.parent
BUILD_RUNTIME_SH = ROOT / "runtime" / "build-runtime.sh"
ABIS = ("arm64-v8a", "x86_64")


def read_default_var(script_text: str, name: str) -> str:
    match = re.search(rf'^{name}="\$\{{{name}:-([^}}]+)\}}"', script_text, re.MULTILINE)
    if not match:
        raise RuntimeError(f"could not read default {name} from {BUILD_RUNTIME_SH}")
    return match.group(1)


def generate(abi: str, out_root: Path) -> Path:
    script_text = BUILD_RUNTIME_SH.read_text(encoding="utf-8")
    revision = os.environ.get("RUNTIME_REVISION") or read_default_var(script_text, "RUNTIME_REVISION")
    dsh_version = os.environ.get("DSH_VERSION") or read_default_var(script_text, "DSH_VERSION")
    node_version = os.environ.get("NODE_VERSION") or read_default_var(script_text, "NODE_VERSION")
    runtime_version = f"{revision}-dsh{dsh_version}-node{node_version}-droidspaces"

    bundle = out_root / abi
    assets = bundle / "assets" / "runtime"
    jni_dir = bundle / "jniLibs"
    if assets.exists():
        for stale in assets.glob("*.tar.*"):
            stale.unlink()
    if jni_dir.exists():
        shutil.rmtree(jni_dir)
    assets.mkdir(parents=True, exist_ok=True)

    manifest = {
        "schema": 3,
        "runtimeFlavor": "work-only",
        "runtimeMode": "droidspaces",
        "abi": abi,
        "runtimeVersion": runtime_version,
        "dshVersion": dsh_version,
        "nodeVersion": node_version,
        "jniLibs": {},
        "launch": {"argv": [], "env": {}},
    }
    digest = os.environ.get('WORK_ENGINE_SHA')
    if digest:
        run = os.environ['GITHUB_RUN_ID']
        size = int(os.environ['WORK_ENGINE_BYTES'])
        if (not re.fullmatch('[0-9a-f]{64}', digest) or not run.isdecimal() or not 0 < size <= 536870912
                or abi != 'arm64-v8a' or os.environ.get('GITHUB_REPOSITORY') != 'liyunkkk/dsh-go-build'):
            raise ValueError('invalid standalone artifact identity')
        manifest['engineUpdate'] = {'run': run, 'sha256': digest, 'bytes': size}
    manifest_path = assets / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"droidspaces-only manifest written: {manifest_path} ({runtime_version})")
    return manifest_path


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("abis", nargs="*", default=["arm64-v8a"], choices=ABIS)
    parser.add_argument("--out", type=Path, default=ROOT / "runtime" / "out")
    args = parser.parse_args()

    # Clear stale tawcroot output so libtawcroot.so never leaks into a slim Droidspaces APK.
    tawc_out = ROOT / "runtime" / "out-tawcroot"
    if tawc_out.exists():
        shutil.rmtree(tawc_out)

    for abi in args.abis:
        generate(abi, args.out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
