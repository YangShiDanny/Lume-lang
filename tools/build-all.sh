#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "==> Kotlin KMP frontend"
./gradlew build

echo "==> Rust backends"
cargo build --release

echo "==> C++ GPU engine"
cmake -S core/gpu -B core/gpu/build
cmake --build core/gpu/build
