import UIKit
import AVFoundation
import CoreImage

// Shared by live capture and the simulator contract test. Input frames are portrait.
final class Media {
    #if targetEnvironment(simulator)
    // Hosted simulators may have no Metal device. Keep the iPhone renderer hardware accelerated.
    static let context = CIContext(options: [.cacheIntermediates:false, .useSoftwareRenderer:true])
    #else
    static let context = CIContext(options: [.cacheIntermediates:false])
    #endif
    private let capture: Evidence
    private let writer: AVAssetWriter?
    private let realtime: Bool
    private var video: AVAssetWriterInput?
    private var audio: AVAssetWriterInput?
    private var adaptor: AVAssetWriterInputPixelBufferAdaptor?
    private var lastStatus: Int64 = 0
    private var cachedLabel = ""
    private var cachedImage: CIImage?
    private let formatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "yyyy-MM-dd  HH:mm:ss"
        return f
    }()

    init(_ capture: Evidence) throws {
        self.capture = capture
        realtime = capture.manifest["synthetic"] as? Bool != true
        writer = capture.video ? try AVAssetWriter(outputURL:capture.path("video.mp4"), fileType:.mp4) : nil
    }

    // Redraw the small label only when its text changes. No UIKit image of a full video frame.
    private func composite(_ image: CIImage, at time: Int64) -> CIImage {
        guard capture.stamp else { return image }
        let text = formatter.string(from:capture.date(time))
        let key = text + capture.readings
        let scale = image.extent.width / 360
        if key != cachedLabel || cachedImage == nil {
            let fmt = UIGraphicsImageRendererFormat()
            fmt.scale = scale
            let detail = capture.readings
            let height: CGFloat = detail.isEmpty ? 30 : 46
            let stamp = UIGraphicsImageRenderer(size:CGSize(width:266,height:height), format:fmt).image { _ in
                UIColor.black.withAlphaComponent(0.63).setFill()
                UIBezierPath(roundedRect:CGRect(x:0,y:0,width:266,height:height),cornerRadius:7).fill()
                (text as NSString).draw(at:CGPoint(x:10,y:6), withAttributes:[
                    .font:UIFont.monospacedDigitSystemFont(ofSize:14,weight:.semibold),.foregroundColor:UIColor.white])
                (detail as NSString).draw(at:CGPoint(x:10,y:26), withAttributes:[
                    .font:UIFont.systemFont(ofSize:11,weight:.medium),.foregroundColor:UIColor.white])
            }
            cachedImage = CIImage(image:stamp)?.transformed(by:CGAffineTransform(translationX:12*scale,y:12*scale))
            cachedLabel = key
        }
        return cachedImage?.composited(over:image) ?? image
    }

    private func configure(_ width: Int, _ height: Int) throws {
        guard let writer else { return }
        let input = AVAssetWriterInput(mediaType:.video, outputSettings:[
            AVVideoCodecKey:AVVideoCodecType.h264, AVVideoWidthKey:width, AVVideoHeightKey:height,
            AVVideoCompressionPropertiesKey:[AVVideoAllowFrameReorderingKey:false]])
        input.expectsMediaDataInRealTime = realtime
        guard writer.canAdd(input) else { throw CaptureError("H.264 recording unavailable") }
        writer.add(input)
        video = input
        adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput:input, sourcePixelBufferAttributes:[
            kCVPixelBufferPixelFormatTypeKey as String:kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey as String:width, kCVPixelBufferHeightKey as String:height,
            kCVPixelBufferIOSurfacePropertiesKey as String: [:] as JSON])
        if capture.audio {
            let mic = AVAssetWriterInput(mediaType:.audio, outputSettings:[AVFormatIDKey:kAudioFormatMPEG4AAC,
                AVSampleRateKey:44100, AVNumberOfChannelsKey:1, AVEncoderBitRateKey:96000])
            mic.expectsMediaDataInRealTime = realtime
            if writer.canAdd(mic) { writer.add(mic); audio = mic }
            else { capture.warnings.append("AAC unavailable") }
        }
        guard writer.startWriting() else { throw writer.error ?? CaptureError("Cannot start recording") }
        writer.startSession(atSourceTime:.zero)
    }

    private func ready(_ input: AVAssetWriterInput) throws -> Bool {
        if realtime || input.isReadyForMoreMediaData { return input.isReadyForMoreMediaData }
        // A synthetic source can pause its clock. Never block a live camera callback.
        let deadline = bootNS() + 5_000_000_000
        while !input.isReadyForMoreMediaData {
            guard writer?.status == .writing, bootNS() < deadline else {
                throw writer?.error ?? CaptureError("Encoder timed out waiting for \(input.mediaType.rawValue)")
            }
            Thread.sleep(forTimeInterval:0.002)
        }
        return true
    }

    func frame(_ pixel: CVPixelBuffer, at time: Int64, snapshot: Int64? = nil) throws {
        guard time >= capture.start else { return }
        let width = CVPixelBufferGetWidth(pixel), height = CVPixelBufferGetHeight(pixel)
        let image = composite(CIImage(cvPixelBuffer:pixel), at:time)
        if let writer {
            if video == nil { try configure(width,height) }
            guard writer.status == .writing else { throw writer.error ?? CaptureError("Video interrupted") }
            if let video, try ready(video), let adaptor {
                var buffer = pixel
                if capture.stamp {
                    var destination: CVPixelBuffer?
                    guard let pool = adaptor.pixelBufferPool,
                          CVPixelBufferPoolCreatePixelBuffer(nil,pool,&destination) == kCVReturnSuccess,
                          let destination else { throw CaptureError("Video buffer unavailable") }
                    Self.context.render(image,to:destination)
                    buffer = destination
                }
                let relative = time - (capture.origin ?? time)
                guard adaptor.append(buffer, withPresentationTime:CMTime(value:relative,timescale:1_000_000_000)) else {
                    throw writer.error ?? CaptureError("Cannot append frame")
                }
                if capture.origin == nil { capture.origin = time; capture.events.append(["type":"video_start","t_ns":time]) }
                let now = bootNS()
                try capture.camera.add("\(time),\(now)")
                if time - lastStatus >= 500_000_000 {
                    lastStatus = time
                    try capture.recorder.add("\(now),\(relative),\(audio == nil ? 0 : 1)")
                }
            } else { capture.dropped += 1 }
        }
        if let request = snapshot, time >= request {
            let id = UUID().uuidString.lowercased()
            let path = "images/\(id).jpg"
            guard let jpeg = Self.context.jpegRepresentation(of:image, colorSpace:CGColorSpaceCreateDeviceRGB()) else {
                throw CaptureError("Cannot encode the camera frame as JPEG")
            }
            try jpeg.write(to:capture.path(path), options:.atomic)
            let photo: JSON = ["id":id, "path":path, "request_t_ns":request, "returned_t_ns":max(time,bootNS()),
                "camera_t_ns":time,"session_time_ns":time-capture.start,"estimated_utc_ms":capture.utc+(time-capture.start)/1_000_000,
                "camera_clock_id":"elapsedRealtimeNanos","timestamp_quality":"sample_pts_host_clock",
                "quality":capture.stamp ? "stamped_jpeg":"original_jpeg", "width":width,"height":height,
                "rotation_degrees":0, "crop_rect":"0 0 \(width) \(height)","camera_metadata_path":"camera.json"]
            capture.photos.append(photo)
            try capture.checkpoint()
        }
    }

    func sound(_ sample: CMSampleBuffer, at time: Int64) throws {
        guard let audio, let origin = capture.origin, time >= origin else { return }
        guard try ready(audio) else { capture.dropped += 1; return }
        var timing = CMSampleTimingInfo()
        guard CMSampleBufferGetSampleTimingInfo(sample, at:0, timingInfoOut:&timing) == noErr else {
            throw CaptureError("Missing audio timestamp")
        }
        timing.presentationTimeStamp = CMTime(value:time-origin,timescale:1_000_000_000)
        timing.decodeTimeStamp = .invalid
        var shifted: CMSampleBuffer?
        guard CMSampleBufferCreateCopyWithNewTiming(allocator:kCFAllocatorDefault, sampleBuffer:sample,
            sampleTimingEntryCount:1, sampleTimingArray:&timing, sampleBufferOut:&shifted) == noErr,
              let shifted, audio.append(shifted) else { throw writer?.error ?? CaptureError("Audio write failed") }
    }

    func finish(_ done: @escaping (Bool) -> Void) {
        guard let writer, writer.status == .writing, capture.origin != nil else {
            done(writer == nil && !capture.photos.isEmpty)
            return
        }
        video?.markAsFinished()
        audio?.markAsFinished()
        writer.finishWriting { done(writer.status == .completed) }
    }
}
