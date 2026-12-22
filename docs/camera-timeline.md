# Camera timeline · session 1.2

The capture unit is one video with optional snapshots, one standalone photo or one sensor recording. Identifiers and timestamps bind the evidence. File modification times and the wall clock are unsuitable for stream alignment. The private session includes sensor and timing files. The optional phone gallery copy contains the JPEG or MP4 only and follows the phone’s backup settings.

| File | Interpretation |
| --- | --- |
| manifest.json | Session ID, mode, UTC and elapsed-realtime anchors, capabilities, events, sensor statistics and completion state |
| video.mp4 | Original CameraX recording with an optional audio track. Both tracks use the media presentation timeline |
| video.json | Recording request, start and finalization callbacks, duration, audio state, estimated media origin and error status |
| camera.json, camera-clock.csv | Camera timestamp domain, available hardware calibration and capture-result timestamps with callback times. Preview, dropped and still exposures may also appear |
| recorder-clock.csv | Periodic pairs of elapsed time at callback delivery and recorded duration, plus the CameraX audio state |
| frames.csv, audio-packets.csv | Encoded sample number, actual PTS in microseconds and keyframe flag from MediaExtractor. An encoded sample index need not equal a decoded image index |
| photos.json, images/ | Original JPEGs, orientation, request and callback intervals, camera time, time relative to session start and estimated UTC |
| imu.jsonl | Raw Android sensor events with integer boot nanoseconds, accuracy and device-axis values |
| sensors/*.csv | One table per available stream with a phyphox-style Time (s) column, named channels, original boot nanoseconds and accuracy. This is an independent export format |
| sync.json | Clock mapping, matched samples, timing quality, relative file paths, available tracks and warnings |
| audio/track.pcm, audio/anchors.jsonl | Sensors mode only, when microphone capture succeeds. Mono signed little-endian PCM at 16 kHz with BOOTTIME anchors where available |
| landmarks.json, loop_closures.json | Manual labels and revisits on the boot clock |
| index.json, evidence-graph.json | Asset lengths, SHA-256 hashes, modalities and provenance |

## Mapping

Android sensor events use elapsed realtime including suspend. At session start Capture records a nearby UTC millisecond reading. Use UTC for display and approximate chronology across sessions. Boot timestamps apply only to the same boot. Clock changes on the device must never move observations within a clip.

For a readable MP4, the working origin is media PTS zero expressed in boot nanoseconds. Calculate a sensor's video time as `(t_ns - origin_boot_ns) / 1e9`. Negative values are expected before the first frame. A media timestamp maps to `origin_boot_ns + pts_us * 1000`. The `photos` list in sync.json uses the same origin for stills taken during recording. A photo's `session_time_ns` uses `start_boot_ns`, which can differ from the media origin. Use `camera_t_ns` only when its clock is explicitly realtime. Otherwise retain the request to callback interval.

- **camera_pts_candidate** compares up to 90 initial encoded timestamps with a bounded Camera2 exposure log. Only Android REALTIME clocks are eligible. A candidate needs at least eight observations, 90% support within 1.5 ms and a distinct timing pattern. Capture checks the candidate on every thirtieth encoded sample throughout the clip and downgrades it if fewer than 90% match nearby exposures. The residual measures the initial fit alone. It cannot certify the actual exposure error or clock drift across a whole recording.
- **callback_estimate** uses the earliest callback time minus positive recorded duration, falling back to the recording request. Encoder latency and scheduling can shift it. A periodic cadence may leave several equally plausible offsets. Preserve this uncertainty and avoid claiming pose accuracy.
- **session_start** uses the session boot anchor for photos, sensor sessions and unavailable video timelines. With unreadable video, keep the independent streams and report the warning.

Raw capture runs concurrently. The MP4 sample tables and CSV projections are generated locally at export after the recording has finalized. The app does not perform ASR. On desktop, the extraction helper preserves decoded presentation times, pads audio gaps using FFmpeg and aligns the WAV origin to media zero. For a cue at second s in that WAV use `origin_boot_ns + round(s * 1e9)`. For variable-rate video use actual presentation timestamps. Inspect gap statistics, silenced audio events and discontinuities before fusing observations. Preserve the source and the sync quality with every derivative.

## Device check

Record a short pan with two visible claps or taps at the beginning and end. Include a brief rotation and a still when supported. Export while idle. Inspect the audio peaks against the visible events, rotation against gyroscope peaks, and compare the offsets at both ends. Repeat with microphone denied, a device missing pressure, a short clip and an interrupted capture. Treat gaps, ambiguous alignment and unavailable streams as review items. Never assume that two devices have identical timing.

The local ZIP and CSV projections need additional free storage. Extract only trusted archives to a fresh folder. The desktop validator still reads v1.0 and v1.1 sessions. No migration or changes to their raw files are required.
