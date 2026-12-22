# Field Twin Capture for iPhone

Capture runs on iPhone with iOS 16 or later. The SwiftUI viewfinder opens in **Video** mode. Choose **Photo** for a standalone still. The camera collects available motion and pressure readings automatically. The phone needs no connection during capture.

## Install and share the app

The [Build iOS workflow](https://github.com/fishperson113/field-twin-capture/actions/workflows/build-ios.yml) produces an unsigned ARM64 IPA for signing and a separate Simulator build. Download the **Field-Twin-iPhone-unsigned** artifact from a successful run. The unsigned IPA cannot be installed by opening it on an iPhone. Never put a private certificate, account password or a list of device identifiers in this public repository.

| Who will use it | How to install |
| --- | --- |
| A team of testers | Use [TestFlight](https://developer.apple.com/testflight/). Enroll in the Apple Developer Program, register an app and bundle ID in App Store Connect, then archive and upload the signed build from Xcode. Invite testers after processing and any required beta review. Users install via TestFlight. |
| A fixed set of registered iPhones | Use [Ad Hoc distribution](https://developer.apple.com/help/account/provisioning-profiles/create-an-ad-hoc-provisioning-profile/). Register each device, archive with a distribution certificate and export an IPA for the registered devices. Install via Apple Configurator or Xcode. Keep the signed package private because its profile contains device identifiers. |
| Your own iPhone | Connect it to a Mac, enable Developer Mode if prompted, choose your team and device in Xcode, and run the project. [Personal Team provisioning](https://developer.apple.com/support/compare-memberships/) expires after seven days. |
| A tester who already uses personal signing | A compatible sideloading tool can re-sign an unsigned IPA with that tester’s own Apple account. Each tester manages signing and renewal independently. |

### Build locally

Install Xcode and XcodeGen on a Mac, then run the following from the repository root.

```sh
cd ios
xcodegen generate
open FieldTwin.xcodeproj
```

Select the **FieldTwin** target and configure **Signing & Capabilities** with your Apple team and a bundle ID available to that team. For distribution choose **Product → Archive → Distribute App**. The generated Xcode project and Info.plist are disposable. Make persistent changes in [project.yml](../ios/project.yml). ZIPFoundation is pinned to a revision and resolved with Swift Package Manager.

## Record and transfer a capture

- Tap the red shutter to start and the square to finish. Allow the microphone for narration or mute it. Use the white shutter during recording for snapshots. Tap the flag for markers and revisits. Keep the app in the foreground.
- **⋯ → Stamp photos & videos** controls the timestamp and sensor label in the pixels. Turn it off for clean imagery. The app encodes portrait frames at the session resolution, targeting 1080p. Stills use a camera frame, so they can differ in resolution from Android CameraX photographs.
- Each session becomes a ZIP in **Files → On My iPhone → Field Twin Capture**. The thumbnail opens the primary JPEG or MP4 directly from the archive. Tap **Share** for the latest ZIP or **⋯ → Share captures…** for several. Transfer any important archives before deleting the app. No copy is added to Photos.
- If a save is interrupted, keep the app installed, free space if necessary and reopen Capture. Check the status and warnings in the resulting package. Sensor data may survive even if an incomplete MP4 cannot be decoded.

## Session 1.2

The app writes the same [session files](camera-timeline.md) used by the Android reader. The platform is `ios`, with frame `ios_device`. Keep the native clock and reference frame when processing a mixed-device survey.

- The contract label `elapsedRealtimeNanos` identifies a per-session monotonic nanosecond axis. On iOS the native source is Core Motion uptime. Sample-buffer times convert from the capture session clock through the host clock into that axis. The first accepted video frame anchors MP4 time zero. The exporter reads encoded samples for the video and audio tables. The conservative alignment label remains `callback_estimate`. This is not a measured exposure calibration.
- Acceleration is converted from g to Android-style specific force in m/s², including gravity. Angular rates use rad/s, magnetic field uses µT and pressure uses hPa. Quaternion order is x, y, z, w with an arbitrary horizontal reference and vertical Z. Accuracy −1 means no directly equivalent Android accuracy code. Missing streams are omitted.
- CI creates a synthetic photo and a video with a test tone, then checks archive seeking and thumbnails, actual media timestamps, sensor tables, snapshots, markers, the shared Python validator and agent preparation. The fixture path is compiled only for Simulator. Check permissions, synchronization, dropped frames, orientation and thermal behavior on a physical iPhone before a survey.
