#!/usr/bin/env python3
"""Build libkoyori_wakeword.so for armeabi-v7a and arm64-v8a using Android NDK."""

from __future__ import annotations

import os
import platform
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
NATIVE_DIR = ROOT / "native" / "koyori"
KOYORI_SRC = NATIVE_DIR / "third_party" / "Koyori-CMD" / "src"


def find_ndk_bin() -> Path:
    exe_suffix = ".exe" if os.name == "nt" else ""
    host_candidates = {
        "windows": ["windows-x86_64"],
        "linux": ["linux-x86_64"],
        "darwin": ["darwin-x86_64", "darwin-aarch64"],
    }.get(platform.system().lower(), ["linux-x86_64", "darwin-x86_64", "windows-x86_64"])

    ndk_roots: list[Path] = []
    for env_key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
        val = os.environ.get(env_key)
        if val:
            ndk_roots.append(Path(val))

    sdk_candidates: list[Path] = []
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_key)
        if val:
            sdk_candidates.append(Path(val))
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        sdk_candidates.append(Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk")
    home = Path.home()
    sdk_candidates.extend([home / "Android" / "Sdk", home / "Library" / "Android" / "sdk"])

    for sdk in sdk_candidates:
        ndk_dir = sdk / "ndk"
        if ndk_dir.is_dir():
            ndk_roots.extend(sorted((p for p in ndk_dir.iterdir() if p.is_dir()), reverse=True))

    for ndk in ndk_roots:
        for host in host_candidates:
            bin_dir = ndk / "toolchains" / "llvm" / "prebuilt" / host / "bin"
            if (bin_dir / f"clang++{exe_suffix}").is_file():
                return bin_dir

    raise RuntimeError("Android NDK not found.")


def build_abi(ndk_bin: Path, abi: str, target: str) -> None:
    exe_suffix = ".exe" if os.name == "nt" else ""
    cxx = str(ndk_bin / f"clang++{exe_suffix}")
    strip = str(ndk_bin / f"llvm-strip{exe_suffix}")
    out_dir = ROOT / "app" / "src" / "main" / "jniLibs" / abi
    out_dir.mkdir(parents=True, exist_ok=True)
    so_out = out_dir / "libkoyori_wakeword.so"

    arch_flags = ["-march=armv7-a", "-mfpu=neon", "-mfloat-abi=softfp"] if abi == "armeabi-v7a" else []
    common_flags = [
        f"--target={target}",
        "-std=c++17",
        "-O3",
        "-ffp-contract=off",
        "-fPIC",
        "-fno-exceptions",
        "-fno-rtti",
        "-ffunction-sections",
        "-fdata-sections",
        "-DNDEBUG",
        *arch_flags,
        f"-I{KOYORI_SRC}",
        f"-I{NATIVE_DIR}",
    ]

    with tempfile.TemporaryDirectory(prefix=f"koyori-{abi}-") as tmp_str:
        tmp = Path(tmp_str)
        sources = [
            KOYORI_SRC / "KoyoriCMD.cpp",
            NATIVE_DIR / "koyori_wakeword_jni.cpp",
        ]
        objs: list[str] = []
        for src in sources:
            obj = tmp / f"{src.stem}.o"
            cmd = [cxx, *common_flags, "-c", str(src), "-o", str(obj)]
            res = subprocess.run(cmd, capture_output=True, text=True)
            if res.returncode != 0:
                raise RuntimeError(f"Compile failed for {src} ({abi}):\n{res.stderr}")
            objs.append(str(obj))

        exports_map = tmp / "exports.map"
        exports_map.write_text(
            "{\n"
            "  global:\n"
            "    Java_jp_nuits_echomuse_wakeword_KoyoriWakeWordNative_*;\n"
            "  local: *;\n"
            "};\n",
            encoding="utf-8",
        )

        link_cmd = [
            cxx,
            f"--target={target}",
            "-shared",
            "-Wl,-soname,libkoyori_wakeword.so",
            "-static-libstdc++",
            "-o",
            str(so_out),
            *objs,
            "-Wl,-z,max-page-size=16384",
            "-Wl,--gc-sections",
            "-Wl,-O1",
            f"-Wl,--version-script={exports_map}",
            "-Wl,-z,defs",
            "-Wl,-z,noexecstack",
            "-Wl,-z,relro,-z,now",
            "-lm",
            "-llog",
        ]
        res = subprocess.run(link_cmd, capture_output=True, text=True)
        if res.returncode != 0:
            raise RuntimeError(f"Link failed ({abi}):\n{res.stderr}")
        subprocess.run([strip, "--strip-unneeded", str(so_out)], check=True)

    print(f"SUCCESS: {so_out} ({so_out.stat().st_size:,} bytes)")


def main() -> None:
    ndk_bin = find_ndk_bin()
    print(f"Using NDK toolchain: {ndk_bin}")
    build_abi(ndk_bin, "armeabi-v7a", "armv7a-linux-androideabi30")
    build_abi(ndk_bin, "arm64-v8a", "aarch64-linux-android30")


if __name__ == "__main__":
    main()
