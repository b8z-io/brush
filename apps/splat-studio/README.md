# Splat Studio

A standalone Android app for Gaussian splats: **record** with ARCore, **train on the phone** with Brush, and **explore** the result. It also opens `.ply` and `.splat` files and capture zips from other apps.

This lives in the b8z-io fork of [Brush](https://github.com/ArthurBrussee/brush). Brush does the training and viewing (Rust, wgpu, Apache-2.0); Splat Studio is the Android shell around it. Captures use the same format as [splat-recorder](https://github.com/b8z-io/splat-recorder), so they work with splatkit and desktop Brush too.

## Using it

- **Measure a room for Recurve**: aim at each corner of the ceiling, and at the speakers, from two places. The phone works out where the lines cross and saves a room file that [Recurve](https://github.com/b8z-io/recurve) opens. It needs no splat, and bare walls are no trouble. `RoomActivity` + `src/main/cpp/room.cpp`, tested by `room_test.cpp`.

1. **Record**: move sideways and slowly, overlap a lot, and finish where you began. **Tips** on the record screen says how to scan a room. Green dots show what has been seen; the blue line is your path.
2. **Train**: pick a preset. Brush opens and trains, showing the splat as it grows.
   - *Quick look*: 3k steps at 720 px. Checks whether the capture worked.
   - *Standard*: 8k steps at 1080 px.
   - *Detail*: 20k steps at 1440 px. Leave the phone on charge.

   Checkpoints are saved as training runs, so stopping early still leaves a usable splat.
3. **Explore**: tap a splat to open it in Brush's viewer. Use *Play all checkpoints* to watch it train.
4. **Share or upload**: send a capture zip or a `.ply` to any app, or to a `splatkit serve` inbox on your LAN (set its address in Settings).

Back in Brush asks before closing, because closing stops training.

## Files

Everything lives in `Android/data/io.b8z.splatstudio/files/` (reachable over USB):

| Path | Contents |
|---|---|
| `captures/<name>/` and `<name>.zip` | recorder output: `images/`, `transforms.json` (Nerfstudio, metric, Z-up), `points.ply`, `capture.json` |
| `splats/<name>_<preset>/` | Brush checkpoints from phone training, `<name>_<step>.ply` |
| `splats/<name>_<preset>.json` | which capture and settings each run used |
| `imported/` | files brought in from other apps (`.splat` files are converted to `.ply`) |

## How it fits together

- `StudioActivity`: library (home), import, settings.
- `RecordActivity` + `CaptureSession`: the ARCore recorder from splat-recorder.
- `Align.kt` + `src/main/cpp/align.cpp`: before the first training, lines the photos up with each other, because ARCore drifts by a few degrees over a minute, and evens out their brightness and tint. It checks itself on pairs of photos it was not shown, and keeps the recorded positions if it cannot beat them. The zip is never changed. `align_test.cpp` tests it in a made-up room.
- `BrushActivity`: upstream Brush's `com.splats.app.MainActivity`, compiled in unchanged from `apps/brush-app/app/src/main/java`, running in its own `:brush` process.
- **Hand-off**: `BrushLauncher` writes Brush CLI arguments, one per line, to `files/brush_args.txt` and starts `BrushActivity`. `apps/brush-app/src/android.rs` reads them once at startup and runs `brush_cli::build_process`, exactly like `brush <path> --total-train-iters ...` on desktop. Any Brush flag works, and the presets are in `Brush.kt`.
- winit allows one event loop per process, so Brush always gets a fresh process. The launcher stops any old one first, and `BrushActivity` ends its process when it closes.

## Building

Needs the Android SDK (platform 35), NDK 25.2.9519653, JDK 17+, Rust with the `aarch64-linux-android` target, and `cargo-ndk`.

```bash
# 1. Brush's Rust core -> jniLibs (long the first time)
cd apps/brush-app
cargo ndk -t arm64-v8a -P 26 -o ../splat-studio/app/src/main/jniLibs build --release -p brush-app

# 2. The app
cd ../splat-studio
./gradlew :app:testDebugUnitTest :app:assembleRelease
# -> app/build/outputs/apk/release/app-release.apk
```

Release builds are signed with the debug key unless the `SIGNING_*` environment variables point at a keystore. To keep upgrades installing over each other, build every APK with the same key; CI takes it from the `SIGNING_KEYSTORE_B64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD` secrets.

CI (`.github/workflows/splat-studio.yml`) builds the APK on pushes to `main` that touch Brush or the app, and attaches it to a release for `studio-v*` tags. Forks start with Actions turned off; enable them under the repo's Actions tab.

## Changes to upstream Brush code

Kept small so upstream merges stay easy:

- `apps/brush-app/src/android.rs`: reads the hand-off file above, and keeps the last panic for `Crash.kt` to show.
- `crates/rrfd/src/android.rs` and `JNI_OnLoad`: ported to jni 0.22. Upstream moved to jni 0.22 without updating the Android code, so upstream's Android build doesn't compile at the moment (it isn't covered by upstream CI).
- `crates/brush-process/src/train_stream.rs`: one `map_or_default` written as `map_or(Default::default(), ...)`, so it builds on Rust older than 1.100.

## Status

- Built and unit-tested on Linux. The `.splat` converter matches splatkit's reader on a real 2.5M-splat file, apart from clamping of fully transparent or zero-size splats.
- CI opens Brush in an x86_64 emulator and checks that it stays open.
- *Quick look* has trained a real scan of a room on a Galaxy Fold 8 (306 photos, 216k splats). Drawn from 12 of its own cameras it scored 22 dB against the photos. *Standard* has been tried once and froze at step 1150 of 8000; the cause is not known yet.
- GameActivity must match the `android-activity` release in `Cargo.lock`. With 2.0.2 in place of 4.4.0 Brush quit as it started.

## Licence

Apache-2.0, the same as Brush (see `LICENSE` at the repo root). The recorder code also appears in splat-recorder under MIT; both copies are ours.
