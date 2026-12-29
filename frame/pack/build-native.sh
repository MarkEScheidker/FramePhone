#!/usr/bin/env bash
# Build and install the native headset tools.
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
build=${FRAMEPHONE_BUILD_DIR:-"$root/build/linux-native"}
prefix=${FRAMEPHONE_INSTALL_DIR:-"$build/install"}
cmake -S "$root" -B "$build" -DCMAKE_BUILD_TYPE=Release \
    -DBUILD_TESTING=ON \
    -DCMAKE_INSTALL_PREFIX="$prefix" "$@"
cmake --build "$build" --parallel "${FRAMEPHONE_BUILD_JOBS:-2}"
ctest --test-dir "$build" --output-on-failure
cmake --install "$build"
