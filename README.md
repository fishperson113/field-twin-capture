# Field Twin Capture

An offline Android camera for collecting indoor mapping evidence. Open the camera, choose **Video** or **Photo** and tap the shutter. No site form, cloud account or second sensor app is required. Capture keeps the original media and records time references separately. Reconstruction and ASR can run later on a computer.

## Capture

1. Grant camera access. Video is selected initially. Turn the microphone off before recording in private areas. Android requests microphone permission on first use. If declined, video can continue silently.
2. Tap the red shutter to record, then the square to save. Use the white shutter during video when the device supports simultaneous capture. The flag button adds optional markers or revisits. Each standalone photo starts and saves its own capture.
3. **⋯ → Sensors only** records motion, pressure when available and optional mono PCM audio without using the camera. The app reads Android sensors directly, independently of phyphox.
4. Tap the thumbnail to open the latest photo or video in the phone viewer. The camera switch appears on phones with both front and rear cameras. **⋯ → Show timestamp** controls the preview.
5. **⋯ → Export latest ZIP** opens the Android document picker. Select **Export earlier capture** for a different session. Stay in the foreground while recording.

### Gallery and privacy

**Save to gallery** is on by default. New JPEGs and finalized videos are copied into `DCIM/Field Twin` using Android MediaStore. Your phone's gallery or backup service may sync them. Turn off **⋯ → Save to gallery** before recording private areas. Android 8 and 9 require storage permission for public copies. Android 10 and newer use scoped storage without requesting access to the rest of your library.

Private originals and timestamps remain available for export if the public copy is edited or deleted. This uses extra storage. Sensor logs, timing tables and separate PCM tracks stay private. Existing captures are never backfilled. Export any valued sessions before uninstalling or changing signing keys.

The live timestamp is a preview label. Keeping it outside the pixels avoids obscuring signs and architectural details. The package contains the MP4 with optional sound, any JPEGs, IMU samples, sensor CSVs, camera timing, a time mapping, checksums and capture warnings. Read [the v1.2 contract](docs/camera-timeline.md) for clock semantics, unsupported hardware and interrupted recordings.

## Use on a computer

Drop the ZIP into Field Twin Studio or unpack it into a private directory. For local processing use uv with Python 3.11 or newer. Install FFmpeg on PATH for media extraction. Use a fresh output directory outside the input session.

```sh
uv run --no-project python pipeline/map_session.py validate site
uv run --no-project python pipeline/extract_timeline.py site prepared --every 2 --limit 36
uv run --no-project python pipeline/map_session.py prepare-agent site agent-package
```

The extraction command reads a video capture and produces selected JPEG frames, a timeline and a mono 16 kHz WAV if sound exists. An ASR provider can consume the WAV separately. No third-party model receives the files automatically. Review the time mapping before linking transcripts to movement.

## Build and verify

Use JDK 17 or 21, Android SDK 35 and Build Tools 35.0.0. The minimum device version is Android 8.0. The repository includes the Gradle 8.11.1 wrapper.

```sh
sh gradlew :app:testDebugUnitTest :app:assembleCompact
uv run --no-project python -m unittest discover -s pipeline -v
```

[GitHub Actions](https://github.com/fishperson113/field-twin-capture/actions/workflows/build-apk.yml) publishes the compact test APK for 14 days. This build enables R8 code and resource shrinking and uses a temporary debug key. A different signing key on a later CI run can prevent in-place updates. A CI build tests the software contract. Use the [device check](docs/camera-timeline.md#device-check) to assess synchronization on a particular phone.

The legacy [corridor example](examples/corridor) is synthetic. The [evidence graph](contracts/evidence-graph.schema.json) and [agent guide](.agents/skills/reconstruct-indoor-map/SKILL.md) describe the portable handoff. The phone does not infer geometry or run a positioning model.
