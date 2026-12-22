import AVFoundation
import CoreMotion
import UIKit

final class Motion {
    private let manager = CMMotionManager()
    private let altimeter = CMAltimeter()
    private let queue = OperationQueue()
    init(_ target: DispatchQueue) {
        queue.maxConcurrentOperationCount = 1
        queue.underlyingQueue = target
    }
    var available: [String] {
        var result = [String]()
        if manager.isAccelerometerAvailable { result.append("accelerometer") }
        if manager.isGyroAvailable { result.append("gyroscope") }
        if manager.isMagnetometerAvailable { result.append("magnetometer") }
        if manager.isDeviceMotionAvailable { result.append("rotation_vector") }
        if CMAltimeter.isRelativeAltitudeAvailable() { result.append("pressure") }
        return result
    }
    func start(_ send: @escaping (String, TimeInterval, [Double]) -> Void) {
        manager.accelerometerUpdateInterval = 0.005
        manager.gyroUpdateInterval = 0.005
        manager.magnetometerUpdateInterval = 0.02
        manager.deviceMotionUpdateInterval = 0.01
        if manager.isAccelerometerAvailable {
            manager.startAccelerometerUpdates(to:queue) { sample, _ in
                guard let s = sample else { return }
                let a = s.acceleration
                send("accelerometer",s.timestamp,[-a.x*9.80665,-a.y*9.80665,-a.z*9.80665])
            }
        }
        if manager.isGyroAvailable {
            manager.startGyroUpdates(to:queue) { sample, _ in
                guard let s = sample else { return }
                let r = s.rotationRate
                send("gyroscope",s.timestamp,[r.x,r.y,r.z])
            }
        }
        if manager.isMagnetometerAvailable {
            manager.startMagnetometerUpdates(to:queue) { sample, _ in
                guard let s = sample else { return }
                let m = s.magneticField
                send("magnetometer",s.timestamp,[m.x,m.y,m.z])
            }
        }
        if manager.isDeviceMotionAvailable {
            manager.startDeviceMotionUpdates(using:.xArbitraryZVertical, to:queue) { sample, _ in
                guard let s = sample else { return }
                let q = s.attitude.quaternion
                send("rotation_vector",s.timestamp,[q.x,q.y,q.z,q.w])
            }
        }
        if CMAltimeter.isRelativeAltitudeAvailable() {
            altimeter.startRelativeAltitudeUpdates(to:queue) { sample, _ in
                guard let s = sample else { return }
                send("pressure",s.timestamp,[s.pressure.doubleValue * 10])
            }
        }
    }
    func stop() {
        manager.stopAccelerometerUpdates()
        manager.stopGyroUpdates()
        manager.stopMagnetometerUpdates()
        manager.stopDeviceMotionUpdates()
        altimeter.stopRelativeAltitudeUpdates()
    }
}

final class Camera: NSObject, ObservableObject, AVCaptureVideoDataOutputSampleBufferDelegate,
                    AVCaptureAudioDataOutputSampleBufferDelegate {
    let session = AVCaptureSession()
    private let queue = DispatchQueue(label:"camera.io",qos:.userInitiated)
    private let archive = DispatchQueue(label:"capture.zip",qos:.utility)
    private lazy var motion = Motion(queue)
    private var media: Media?
    private var take: Evidence?
    private var request: Int64?
    private var lastUpdate: Int64 = 0
    private var cameraInput: AVCaptureDeviceInput?
    private var microphone: AVCaptureDeviceInput?
    private let frames = AVCaptureVideoDataOutput()
    private let samples = AVCaptureAudioDataOutput()
    private var hostDelta: Int64 = 0
    private var foreground = false
    private var busy = false

    @Published var ready = false
    @Published var denied = false
    @Published var recording = false
    @Published var liveMic = false
    @Published var working = false
    @Published var hasFront = false
    @Published var elapsed = 0
    @Published var readings = ""
    @Published var notice = ""
    @Published var captures = [URL]()
    @Published var saving = 0

    override init() {
        super.init()
        NotificationCenter.default.addObserver(self,selector:#selector(interrupt),name:AVCaptureSession.wasInterruptedNotification,object:session)
        NotificationCenter.default.addObserver(self,selector:#selector(interrupt),name:AVCaptureSession.runtimeErrorNotification,object:session)
        // Snapshot previous sessions before a new take can start. A delayed directory
        // scan could otherwise recover and delete the active take while it saves a photo.
        let pending = (try? files.contentsOfDirectory(at:staging,includingPropertiesForKeys:nil)) ?? []
        archive.async {
            self.list()
            for dir in pending where files.fileExists(atPath:dir.appendingPathComponent("manifest.json").path) {
                self.publish(dir)
            }
        }
    }

    private func list() {
        let urls = ((try? files.contentsOfDirectory(at:documents, includingPropertiesForKeys:nil)) ?? [])
            .filter { $0.pathExtension == "zip" && $0.lastPathComponent.hasPrefix("FT_") }
            .sorted { $0.lastPathComponent > $1.lastPathComponent }
        DispatchQueue.main.async { self.captures = urls }
    }
    private func publish(_ dir: URL) {
        DispatchQueue.main.async { self.saving += 1 }
        do { _ = try PackageWriter.publish(dir); list() }
        catch { message("ZIP pending · free space and reopen Capture. \(error.localizedDescription)") }
        DispatchQueue.main.async { self.saving -= 1 }
    }
    func message(_ text: String) { DispatchQueue.main.async { self.notice = text } }
    func activate() {
        queue.async { self.foreground = true }
        AVCaptureDevice.requestAccess(for:.video) { allowed in
            DispatchQueue.main.async { self.denied = !allowed }
            guard allowed else { return }
            self.queue.async {
                guard self.foreground else { return }
                do {
                    if self.cameraInput == nil { try self.configure(.back) }
                    if !self.session.isRunning { self.session.startRunning() }
                    let running = self.session.isRunning
                    DispatchQueue.main.async { self.ready = running }
                } catch { self.message(error.localizedDescription) }
            }
        }
        archive.async { self.list() }
    }
    func deactivate() {
        ready = false
        queue.async {
            self.foreground = false
            if self.take != nil { self.stop(true) }
            if self.session.isRunning { self.session.stopRunning() }
        }
    }
    @objc private func interrupt(_ note: Notification) {
        queue.async { if self.take != nil { self.stop(true) } }
    }
    private func configure(_ position: AVCaptureDevice.Position) throws {
        let front = AVCaptureDevice.default(.builtInWideAngleCamera,for:.video,position:.front)
        let back = AVCaptureDevice.default(.builtInWideAngleCamera,for:.video,position:.back)
        guard let device = position == .front ? front : (back ?? front) else { throw CaptureError("Camera unavailable") }
        let input = try AVCaptureDeviceInput(device:device)
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        if let old = cameraInput { session.removeInput(old) }
        guard session.canAddInput(input) else {
            if let old = cameraInput { session.addInput(old) }
            throw CaptureError("Cannot change camera")
        }
        session.addInput(input)
        cameraInput = input
        if session.canSetSessionPreset(.hd1920x1080) { session.sessionPreset = .hd1920x1080 }
        else if session.canSetSessionPreset(.hd1280x720) { session.sessionPreset = .hd1280x720 }
        if !session.outputs.contains(frames) {
            frames.alwaysDiscardsLateVideoFrames = true
            frames.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String:kCVPixelFormatType_32BGRA]
            frames.setSampleBufferDelegate(self,queue:queue)
            guard session.canAddOutput(frames) else { throw CaptureError("Video output unavailable") }
            session.addOutput(frames)
        }
        frames.connection(with:.video)?.videoOrientation = .portrait
        DispatchQueue.main.async { self.hasFront = front != nil && back != nil }
    }
    func flip() {
        ready = false
        queue.async {
            do { try self.configure(self.cameraInput?.device.position == .back ? .front : .back) }
            catch { self.message(error.localizedDescription) }
            DispatchQueue.main.async { self.ready = true }
        }
    }

    // The microphone is attached only for a take with permission and sound enabled.
    private func setAudio(_ on: Bool) -> Bool {
        guard on != (microphone != nil) else { return on }
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        if let mic = microphone {
            session.removeInput(mic); session.removeOutput(samples); microphone = nil
        }
        guard on, let device = AVCaptureDevice.default(for:.audio),
              let mic = try? AVCaptureDeviceInput(device:device), session.canAddInput(mic) else { return false }
        session.addInput(mic)
        guard session.canAddOutput(samples) else { session.removeInput(mic); return false }
        samples.setSampleBufferDelegate(self,queue:queue)
        session.addOutput(samples)
        microphone = mic
        return true
    }

    func start(video: Bool, mic: Bool, stamp: Bool) {
        guard ready, !working, !recording else { return }
        working = true
        let begin: (Bool) -> Void = { allowed in
            self.queue.async {
                guard self.foreground, !self.busy, self.take == nil else {
                    DispatchQueue.main.async { self.working = false }; return
                }
                do {
                    let audio = self.setAudio(allowed)
                    if video && mic && !audio { self.message("Recording without microphone") }
                    self.hostDelta = bootNS() - ns(CMClockGetTime(CMClockGetHostTimeClock()))
                    let take = try Evidence(video:video,stamp:stamp,audio:audio,
                        lens:self.cameraInput?.device.position == .front ? "front":"back", available:self.motion.available)
                    self.media = try Media(take)
                    self.take = take
                    self.request = video ? nil : take.start
                    self.motion.start { [weak self, weak take] name, t, values in
                        guard let self, let take, self.take === take else { return }
                        do { try take.sample(name,Int64(t*1e9),values) }
                        catch { self.message(error.localizedDescription); self.stop(true) }
                    }
                    DispatchQueue.main.async {
                        self.liveMic = audio; self.recording = video; self.working = !video; self.elapsed = 0
                    }
                    self.queue.asyncAfter(deadline:.now()+5) { [weak self, weak take] in
                        if let self, let take, self.take === take, take.origin == nil {
                            self.message("Camera did not deliver a frame"); self.stop(true)
                        }
                    }
                } catch {
                    _ = self.setAudio(false)
                    self.message(error.localizedDescription)
                    DispatchQueue.main.async { self.working = false }
                }
            }
        }
        if video && mic { AVCaptureDevice.requestAccess(for:.audio,completionHandler:begin) }
        else { begin(false) }
    }
    func snapshot() { queue.async { if self.take?.video == true { self.request = bootNS() } } }
    func marker(_ label: String, revisit: Bool) {
        queue.async {
            do { try self.take?.mark(label,revisit:revisit); self.message(revisit ? "Revisit saved":"Marker saved") }
            catch { self.message(error.localizedDescription) }
        }
    }
    func finish() { working = true; queue.async { self.stop(false) } }
    private func stop(_ interrupted: Bool) {
        guard let take, let media else { return }
        busy = true
        self.take = nil; self.media = nil; request = nil
        motion.stop()
        DispatchQueue.main.async { self.recording = false; self.working = true; self.readings = "" }
        media.finish { success in
            self.queue.async {
                _ = self.setAudio(false)
                do {
                    try take.close(interrupted:interrupted || !success)
                    self.archive.async { self.publish(take.dir) }
                } catch { self.message(error.localizedDescription) }
                self.busy = false
                DispatchQueue.main.async { self.working = false }
            }
        }
    }
    func captureOutput(_ output: AVCaptureOutput, didOutput buffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard let media, let take, buffer.presentationTimeStamp.isNumeric else { return }
        let pts = buffer.presentationTimeStamp
        let host = session.synchronizationClock.map { CMSyncConvertTime(pts,from:$0,to:CMClockGetHostTimeClock()) } ?? pts
        guard host.isNumeric else { return }
        let t = ns(host) + hostDelta
        do {
            if output === samples { try media.sound(buffer,at:t); return }
            guard let pixel = buffer.imageBuffer, t >= take.start else { return }
            try media.frame(pixel,at:t,snapshot:request)
            if let r = request, t >= r {
                request = nil
                if !take.video { stop(false); return }
                message("Photo saved")
            }
            if t - lastUpdate > 250_000_000 {
                lastUpdate = t
                let line = take.readings
                let elapsed = Int((t - take.start)/1_000_000_000)
                DispatchQueue.main.async { self.elapsed = elapsed; self.readings = line }
            }
        } catch { message(error.localizedDescription); stop(true) }
    }
}
