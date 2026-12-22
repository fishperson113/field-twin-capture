# Field Twin Capture

An offline Android camera for collecting indoor mapping evidence. A photo or a video becomes a Studio-ready ZIP automatically. No account, network connection or separate sensor app is required.

## Capture and share

1. Choose **Video** or **Photo** and tap the shutter. Tap the square to stop a video. The microphone is optional. Stay in the foreground while recording. Leaving the app interrupts a take.
2. During a video, use the white shutter for snapshots on supported devices or the flag to log a marker or revisit. Snapshots belong to the video ZIP. Each standalone photo gets its own ZIP.
3. Find the finished ZIP in **Files → Downloads → Field Twin**. The progress ring indicates that the archive is being written. You can start another capture while the previous one saves.
4. Tap **Share** at the lower right of the viewfinder to send the latest ZIP. Use **⋯ → Share captures…** to select one or more earlier sessions. Android lists installed apps that accept ZIPs. Each destination controls file types, attachment limits and multi-file support. Capture never sends a file automatically.
5. Tap the thumbnail to open the latest media or **View** in the capture list to inspect an archived photo or video. The viewer gets temporary read access to the primary media only. Share sends the whole ZIP, including sound, timestamps, device metadata, markers and sensor logs.

### Storage and privacy

The ZIP is the only permanent media copy. Capture stores JPEG and MP4 entries without recompressing them. A seekable, read-only Android content provider exposes the recorded byte range to a compatible viewer. Viewing the primary media does not require extracting a second file. A video session opens its video. Additional snapshots are inside its ZIP.

Gallery apps do not generally index media inside ZIP or TAR archives. Open a capture from the thumbnail or **View** to send its media stream to your phone’s viewer. Capture does not create a second copy in DCIM. Existing album files from older versions are untouched. The ZIP in Downloads may contain sensitive data.

The app uses [MediaStore Downloads](https://developer.android.com/training/data-storage/shared/media) on Android 10 and later. On Android 8 and 9, denying shared storage access keeps ZIPs private and shareable. Older private sessions are only packaged on request. Save them before uninstalling or changing signing keys.

Temporary capture data is removed after a successful archive write and receipt. Keep free space for staging and the ZIP. If saving fails, free space and try Share again or restart Capture. Do not delete the ZIP unless you intend to discard the session.

### Timestamp and sensor stamp

**⋯ → Stamp photos & videos** is on by default. It adds local capture time and available acceleration magnitude (including gravity), angular speed and pressure. CameraX composites the video stamp during recording. The photo worker stamps and re-encodes JPEGs after capture, using a memory limit that can downsample large images. The stamp is permanent. Turn it off before capture to preserve clean pixels for mapping.

The overlay is a visual reference. Use the raw timestamps and [session 1.2 timing tables](docs/camera-timeline.md) for alignment and ASR. The two camera modes collect available sensors directly. The reader retains support for old sensor-only sessions.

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
