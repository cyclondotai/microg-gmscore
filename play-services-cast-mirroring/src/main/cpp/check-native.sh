#!/bin/bash
# SPDX-FileCopyrightText: 2026 microG Project Team
# SPDX-License-Identifier: Apache-2.0
#
# Builds libcyclon_openscreen.so without Gradle and checks what ships: it exports the JNI functions of OpenScreen.kt and
# nothing else, its segments fit 16 KB pages, and it needs only the libraries every Android device has.
# With "host" as the ABI it builds the library for this machine, which MirroringLoopbackTest runs against a receiver.
set -euo pipefail
[ $# = 3 ] || { echo "usage: $0 <abi|host> <Open Screen checkout> <build directory>" >&2; exit 2; }
abi=$1 openscreen=$(realpath "$2") out=$3
here=$(cd "$(dirname "$0")" && pwd)
sdk=${ANDROID_HOME:?Set ANDROID_HOME}
ndk=$sdk/ndk/30.0.16248370
cmake=$sdk/cmake/3.22.1/bin/cmake
bin=$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin

args=(-S "$here" -B "$out" -G Ninja -DCMAKE_MAKE_PROGRAM="$sdk/cmake/3.22.1/bin/ninja" -DOPENSCREEN_DIR="$openscreen" -DCMAKE_BUILD_TYPE=RelWithDebInfo)
[ "$abi" = host ] || args+=(-DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-29)
"$cmake" "${args[@]}" > "$out.configure.log" 2>&1 || { cat "$out.configure.log" >&2; exit 1; }
"$cmake" --build "$out" --target cyclon_openscreen
[ "$abi" = host ] && exit

so=$out/libcyclon_openscreen.so
"$bin/llvm-strip" --strip-unneeded -o "$out/stripped.so" "$so"
expected=$(sed -n 's/^ *@JvmStatic external fun \([A-Za-z]*\).*/Java_org_microg_gms_cast_mirroring_OpenScreen_\1/p' \
  "$here/../kotlin/org/microg/gms/cast/mirroring/OpenScreen.kt" | sort)
exported=$("$bin/llvm-nm" -D --defined-only --format=just-symbols "$out/stripped.so" | sort)
[ -n "$expected" ] && [ "$exported" = "$expected" ] || { diff <(echo "$expected") <(echo "$exported") >&2; echo "FAIL: exported symbols" >&2; exit 1; }
"$bin/llvm-readelf" -lW "$out/stripped.so" | awk '$1 == "LOAD" && $NF != "0x4000" { bad = 1 } $1 == "LOAD" { n++ } END { exit !n || bad }' \
  || { echo "FAIL: a LOAD segment is not aligned for 16 KB pages" >&2; exit 1; }
needed=$("$bin/llvm-readelf" -dW "$out/stripped.so" | sed -n 's/.*NEEDED.*\[\(.*\)\]/\1/p' | sort | paste -sd' ')
[ "$needed" = "libc.so libdl.so liblog.so libm.so" ] || { echo "FAIL: needs $needed" >&2; exit 1; }
echo "OK: $abi, $(stat -c %s "$out/stripped.so") bytes, $(echo "$exported" | wc -l) exports, 16 KB pages, needs $needed"
