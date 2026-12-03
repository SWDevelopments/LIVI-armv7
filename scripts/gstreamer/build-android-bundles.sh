#!/usr/bin/env bash
set -euo pipefail

# Builds the Android GStreamer bundles that native/xtask fetches, for both ABIs.
# This is the local equivalent of .github/workflows/gstreamer-assets.yml.
#
# Requirements: ANDROID_NDK_HOME, curl, tar, pkg-config, cmake, meson, ninja and the
# host glib tools (glib-mkenums, glib-genmarshal, gobject-query).
#
#   GST_VERSION=1.28.9 scripts/gstreamer/build-android-bundles.sh
#
# Without GST_VERSION the latest stable version is resolved from gstreamer.freedesktop.org.

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
NDK="${ANDROID_NDK_HOME:?ANDROID_NDK_HOME not set}"
ANDROID_API="${ANDROID_API:-24}"
CACHE="${GST_CACHE:-$ROOT/tmp/gstreamer}"
VERSION="${GST_VERSION:-}"

if [[ -z "$VERSION" ]]; then
  VERSION=$(curl -fsSL --retry 5 --retry-all-errors --retry-delay 5 \
    https://gstreamer.freedesktop.org/data/pkg/android/ \
    | grep -oE 'href="[0-9]+\.[0-9]+\.[0-9]+/"' \
    | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' \
    | awk -F. '$2 % 2 == 0' \
    | sort -V \
    | tail -1)
fi
[[ -n "$VERSION" ]] || { echo "no stable Android GStreamer version found" >&2; exit 1; }

mkdir -p "$CACHE" "$ROOT/assets/gstreamer"
sdk="$CACHE/gstreamer-1.0-android-universal-${VERSION}.tar.xz"
base="https://gstreamer.freedesktop.org/data/pkg/android/${VERSION}"
if [[ ! -f "$sdk" ]]; then
  echo "downloading GStreamer $VERSION Android universal SDK"
  curl -fL -C - --retry 10 --retry-all-errors --retry-delay 5 -o "$sdk" "$base/$(basename "$sdk")"
  want=$(curl -fsSL --retry 5 --retry-all-errors --retry-delay 5 "$base/$(basename "$sdk").sha256sum" | cut -d' ' -f1)
  got=$(sha256sum "$sdk" | cut -d' ' -f1)
  [[ "$want" == "$got" ]] || { echo "GStreamer SDK checksum mismatch" >&2; rm -f "$sdk"; exit 1; }
fi

for pair in "arm64 arm64-v8a" "armv7 armeabi-v7a"; do
  set -- $pair
  sdk_arch="$1"
  abi="$2"
  gst_root="$CACHE/gst-android/$sdk_arch"
  if [[ ! -d "$gst_root" ]]; then
    mkdir -p "$CACHE/gst-android"
    tar -xJf "$sdk" -C "$CACHE/gst-android" "$sdk_arch"
  fi

  export ANDROID_ABI="$abi"
  export ANDROID_API
  export ANDROID_NDK_HOME="$NDK"
  faad="$CACHE/faad-$sdk_arch"
  out="$ROOT/assets/gstreamer/android-$sdk_arch"

  echo "== building $sdk_arch bundle (ANDROID_ABI=$abi) =="
  rm -rf "$faad" "$out"
  "$ROOT/scripts/gstreamer/build-faad-android.sh" "$gst_root" "$faad"
  FAAD_DIR="$faad" "$ROOT/scripts/gstreamer/package-android.sh" "$gst_root" "$out"
  "$ROOT/scripts/gstreamer/smoke-test-android.sh" "$out"

  # A local .fetched marker keeps native/xtask from trying to download the asset again.
  tar -C "$ROOT/assets/gstreamer" -czf "$CACHE/gstreamer-android-$sdk_arch.tar.gz" "android-$sdk_arch"
  sum=$(sha256sum "$CACHE/gstreamer-android-$sdk_arch.tar.gz" | cut -d' ' -f1)
  printf '%s\n' "$sum" > "$out/sha256.txt"
  printf '%s\n' "$sum" > "$out/.fetched"
  echo "== $sdk_arch bundle ready: $out =="
done
