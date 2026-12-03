# GStreamer bundles

The archives themselves live on the `assets` release; only each bundle's `version.txt`,
`packages.txt` and `sha256.txt` are tracked here.

- `android-arm64` is built by the existing CI flow.
- `android-armv7` is built by `.github/workflows/gstreamer-assets.yml` or locally by
  `scripts/gstreamer/build-android-bundles.sh`.
- The Android universal APK needs both Android bundles before `cargo xtask package-android`
  can run.
