import Foundation
import AVFoundation
import CryptoKit
import ZIPFoundation

typealias JSON = [String: Any]
let files = FileManager.default
let documents = files.urls(for: .documentDirectory, in: .userDomainMask)[0]
let staging = files.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("Pending")
func bootNS() -> Int64 { Int64(ProcessInfo.processInfo.systemUptime * 1e9) }
func ns(_ time: CMTime) -> Int64 { CMTimeConvertScale(time, timescale: 1_000_000_000, method: .default).value }
func stampDate(_ ms: Int64) -> Date { Date(timeIntervalSince1970: Double(ms) / 1000) }

struct CaptureError: LocalizedError {
    let errorDescription: String?
    init(_ message: String) { errorDescription = message }
}

func save(_ value: Any, _ file: URL) throws {
    try JSONSerialization.data(withJSONObject: value, options: [.sortedKeys]).write(to: file, options: .atomic)
}
func loadJSON(_ file: URL) throws -> JSON {
    guard let value = try JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? JSON else {
        throw CaptureError("Unreadable capture metadata")
    }
    return value
}

// Accumulate small samples instead of issuing a write for every motion event.
final class Log {
    private var bytes = Data()
    private let handle: FileHandle
    init(_ url: URL, _ header: String = "") throws {
        try Data(header.utf8).write(to: url)
        handle = try FileHandle(forWritingTo: url)
        try handle.seekToEnd()
    }
    func add(_ line: String) throws {
        bytes.append(contentsOf: line.utf8)
        bytes.append(10)
        if bytes.count >= 65536 { try flush() }
    }
    func flush() throws {
        if !bytes.isEmpty { try handle.write(contentsOf: bytes); bytes.removeAll(keepingCapacity: true) }
    }
    func close() throws { try flush(); try handle.close() }
}

let headings = [
    "accelerometer": ["Acceleration x (m/s^2)", "Acceleration y (m/s^2)", "Acceleration z (m/s^2)"],
    "gyroscope": ["Gyroscope x (rad/s)", "Gyroscope y (rad/s)", "Gyroscope z (rad/s)"],
    "magnetometer": ["Magnetic field x (uT)", "Magnetic field y (uT)", "Magnetic field z (uT)"],
    "pressure": ["Pressure (hPa)"],
    "rotation_vector": ["x","y","z","w","heading_accuracy_rad"]
]

struct SampleStats {
    var first: Int64 = 0, last: Int64 = 0, gap: Int64 = 0
    var count = 0, discarded = 0
    mutating func accept(_ t: Int64) -> Bool {
        if count == 0 { first = t }
        else if t <= last { discarded += 1; return false }
        else { gap = max(gap, t - last) }
        last = t
        count += 1
        return true
    }
    var json: JSON {
        var value: JSON = ["first_t_ns": first, "last_t_ns": last, "count": count,
                           "nonmonotonic_discarded": discarded, "max_gap_ns": gap, "mean_hz": NSNull()]
        if last > first { value["mean_hz"] = Double(count-1) * 1e9 / Double(last-first) }
        return value
    }
}

// A single capture queue owns these objects until the recorder has finalized.
final class Evidence {
    let dir: URL
    let start = bootNS()
    let utc = Int64(Date().timeIntervalSince1970 * 1000)
    let video: Bool, stamp: Bool, audio: Bool
    let imu: Log, camera: Log, recorder: Log
    var stats = [String: SampleStats]()
    var photos = [JSON](), marks = [JSON](), revisits = [JSON]()
    var manifest: JSON
    var origin: Int64?
    var events = [JSON]()
    var warnings = [String]()
    var lastFlush: Int64 = 0
    var readings = ""
    var values = [String: Double]()
    var lastLabel: Int64 = 0
    var dropped = 0

    init(video: Bool, stamp: Bool, audio: Bool, lens: String, available: [String], synthetic: Bool = false) throws {
        self.video = video
        self.stamp = stamp
        self.audio = audio
        let id = UUID().uuidString.lowercased()
        dir = staging.appendingPathComponent(id, isDirectory: true)
        try files.createDirectory(at: dir.appendingPathComponent("images"), withIntermediateDirectories: true)
        imu = try Log(dir.appendingPathComponent("imu.jsonl"))
        camera = try Log(dir.appendingPathComponent("camera-clock.csv"), "camera_ns,callback_boot_ns\n")
        recorder = try Log(dir.appendingPathComponent("recorder-clock.csv"), "callback_boot_ns,recorded_duration_ns,audio_state\n")
        let mode = video ? "video" : "photo"
        manifest = [
            "schema_version": "1.2", "session_id": id, "site_name": "\(mode.capitalized) · \(stampDate(utc).formatted())",
            "start_boot_ns": start, "start_utc_ms": utc, "created_at": ISO8601DateFormatter().string(from: stampDate(utc)),
            "mode": mode, "status": "recording", "platform": "ios", "device": "iPhone · \(ProcessInfo.processInfo.operatingSystemVersionString)",
            "synthetic": synthetic, "clock": "elapsedRealtimeNanos", "native_clock": "CoreMotion uptime + CMClock host time",
            "coordinate_frame": "ios_device", "acceleration": "specific_force_including_gravity_m_s2",
            "attitude_reference": "xArbitraryZVertical", "sensors": available, "requested_imu_hz": 200,
            "capabilities": headings.keys.sorted().map { ["sensor": $0, "available": available.contains($0)] as JSON },
            "audio_requested": audio, "auto_archive": true, "stamp": stamp, "depth": ["status": "not_implemented"]
        ]
        events.append(["type":"start", "t_ns":start])
        try save(["available":true, "camera_id":lens, "timestamp_realtime":true,
                  "timestamp_source":"host clock mapped to Core Motion uptime",
                  "intrinsics_status":"not_calibrated", "camera_to_device_extrinsics":NSNull()] as JSON, path("camera.json"))
        try save([], path("audio.json"))
        try checkpoint()
    }
    func path(_ relative: String) -> URL { dir.appendingPathComponent(relative) }
    func date(_ t: Int64) -> Date { stampDate(utc + (t - start)/1_000_000) }

    func sample(_ name: String, _ t: Int64, _ data: [Double]) throws {
        guard t >= start, data.allSatisfy({ $0.isFinite }), stats[name, default: SampleStats()].accept(t) else { return }
        let numbers = data.map { String($0) }.joined(separator: ",")
        try imu.add("{\"sensor\":\"\(name)\",\"t_ns\":\(t),\"values\":[\(numbers)],\"accuracy\":-1}")
        if name == "pressure" { values[name] = data.first }
        if name == "gyroscope" || name == "accelerometer" { values[name] = sqrt(data.reduce(0) { $0 + $1*$1 }) }
        if t - lastLabel >= 500_000_000 {
            lastLabel = t
            readings = [("accelerometer","%.1f m/s²"),("gyroscope","%.2f rad/s"),("pressure","%.1f hPa")]
                .compactMap { key, format in values[key].map { String(format: format, $0) } }.joined(separator: "   ·   ")
        }
        if t - lastFlush >= 1_000_000_000 {
            lastFlush = t
            try imu.flush(); try camera.flush(); try recorder.flush()
        }
    }
    func mark(_ name: String, revisit: Bool) throws {
        let time = bootNS()
        if revisit {
            guard let match = marks.last(where: { $0["label"] as? String == name }) else {
                throw CaptureError("Mark this label before revisiting it")
            }
            revisits.append(["landmark_id":match["id"]!, "t_ns":time, "source":"manual"])
        } else {
            marks.append(["id":UUID().uuidString, "label":name, "t_ns":time,
                          "related_photo_id":photos.last?["id"] ?? NSNull(), "association":"last_photo_reference_not_spatial_confirmation"])
        }
        try checkpoint()
    }
    func checkpoint() throws {
        try save(photos, path("photos.json"))
        try save(marks, path("landmarks.json"))
        try save(revisits, path("loop_closures.json"))
        manifest["recording_events"] = events
        manifest["sensor_summary"] = stats.mapValues { $0.json }
        manifest["warnings"] = warnings
        try save(manifest, path("manifest.json"))
    }
    func close(interrupted: Bool) throws {
        try imu.close(); try camera.close(); try recorder.close()
        let now = bootNS()
        let status = interrupted ? "interrupted" : "complete"
        manifest["status"] = status
        manifest["end_boot_ns"] = now
        manifest["stop_reason"] = interrupted ? "Capture interrupted" : "User stopped"
        manifest["finished_at"] = ISO8601DateFormatter().string(from: Date())
        events.append(["type":interrupted ? "interrupted" : "stop", "t_ns":now])
        if dropped > 0 { warnings.append("\(dropped) samples dropped under encoder load") }
        if video {
            try save(["path":"video.mp4", "requested_ns":start, "estimated_origin_ns":origin ?? start,
                      "duration_ns":now-(origin ?? start), "audio_requested":audio, "status":status,
                      "finalized_ns":now, "stamp":stamp] as JSON, path("video.json"))
        }
        try checkpoint()
    }
}
