#if targetEnvironment(simulator)
import AVFoundation
import UIKit

// Only linked into simulator builds. Exercise the production encoder and ZIP writer
// with explicitly synthetic video, audio and motion instead of requesting hardware.
enum SimulatorCheck {
    static func run() {
        Task.detached {
            do {
                for video in [false,true] {
                    let url = try await fixture(video)
                    let preview = try Preview(url)
                    guard try await preview.thumbnail() != nil else { throw CaptureError("Preview unavailable") }
                }
                try Data("OK".utf8).write(to:documents.appendingPathComponent("result.txt"))
            } catch {
                try? Data("ERROR \(error)".utf8).write(to:documents.appendingPathComponent("result.txt"))
            }
        }
    }

    static func tone(_ index: Int) throws -> CMSampleBuffer {
        let fmt = AVAudioFormat(standardFormatWithSampleRate:44100,channels:1)!
        let pcm = AVAudioPCMBuffer(pcmFormat:fmt,frameCapacity:1470)!
        pcm.frameLength = 1470
        for i in 0..<1470 {
            pcm.floatChannelData![0][i] = 0.1 * sin(Float(index*1470+i)*2 * .pi * 440 / 44100)
        }
        var buffer: CMSampleBuffer?
        var info = CMSampleTimingInfo(duration:CMTime(value:1,timescale:44100),
                                      presentationTimeStamp:CMTime(value:Int64(index),timescale:30),decodeTimeStamp:.invalid)
        guard CMSampleBufferCreate(allocator:kCFAllocatorDefault,dataBuffer:nil,dataReady:false,
                makeDataReadyCallback:nil,refcon:nil,formatDescription:fmt.formatDescription,sampleCount:1470,
                sampleTimingEntryCount:1,sampleTimingArray:&info,sampleSizeEntryCount:0,sampleSizeArray:nil,
                sampleBufferOut:&buffer) == noErr, let buffer,
            CMSampleBufferSetDataBufferFromAudioBufferList(buffer, blockBufferAllocator:kCFAllocatorDefault,
                blockBufferMemoryAllocator:kCFAllocatorDefault,flags:0,bufferList:pcm.audioBufferList) == noErr,
            CMSampleBufferSetDataReady(buffer) == noErr else { throw CaptureError("Synthetic audio failed") }
        return buffer
    }

    static func fixture(_ video: Bool) async throws -> URL {
        let capture = try Evidence(video:video,stamp:true,audio:video,lens:"synthetic",
            available:["accelerometer","gyroscope","pressure"],synthetic:true)
        let media = try Media(capture)
        var i = 0, a = 0
        let frames = video ? 60 : 1
        let packets = video ? 60 : 0
        let deadline = bootNS() + 30_000_000_000
        func time(_ index: Int) -> Int64 { capture.start + Int64(index)*1_000_000_000/30 }
        while i < frames || a < packets {
            guard bootNS() < deadline else { throw CaptureError("Encoder stalled at video \(i), audio \(a)") }
            if i > 0, a < packets, media.acceptsAudio {
                try media.sound(tone(a),at:time(a))
                a += 1
                if a == packets { media.finishTestAudio() }
            }
            guard i < frames, media.acceptsVideo, time(i) <= bootNS() else {
                try await Task.sleep(nanoseconds:2_000_000)
                continue
            }
            let t = time(i)
            try capture.sample("accelerometer",t,[0,0,9.80665])
            try capture.sample("gyroscope",t,[0.1,0.2,0.3])
            try capture.sample("pressure",t,[1008.2])
            if i == 1 || i == 48 { try capture.mark("Entry",revisit:i == 48) }
            var pixel: CVPixelBuffer?
            let attrs = [kCVPixelBufferIOSurfacePropertiesKey as String: [:] as JSON]
            guard CVPixelBufferCreate(nil,360,640,kCVPixelFormatType_32BGRA,attrs as CFDictionary,&pixel) == kCVReturnSuccess,
                  let pixel else { throw CaptureError("Cannot make sample frame") }
            let image = CIImage(color:CIColor(red:0.12,green:0.28+CGFloat(i)/180,blue:0.36))
            Media.context.render(image.cropped(to:CGRect(x:0,y:0,width:360,height:640)),to:pixel)
            try media.frame(pixel,at:t,snapshot:(!video || i == 12) ? t:nil)
            i += 1
            if video && i == frames { media.finishTestVideo() }
        }
        let success = await withCheckedContinuation { result in media.finish { result.resume(returning:$0) } }
        guard success else { throw CaptureError("Encoding failed") }
        try capture.close(interrupted:false)
        return try PackageWriter.publish(capture.dir)
    }
}
#endif
