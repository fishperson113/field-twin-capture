import SwiftUI
import AVKit
import ZIPFoundation
import UniformTypeIdentifiers

// Our writer places the primary stored media first. Seek directly within that entry,
// without unpacking a second movie into Photos, Documents or a cache.
final class Preview: NSObject, Identifiable, AVAssetResourceLoaderDelegate {
    let id: URL
    let photo: UIImage?
    private let offset: UInt64
    private let length: Int64
    private let input: FileHandle
    private let queue = DispatchQueue(label:"preview.ranges")
    private(set) var player: AVPlayer?

    init(_ zip: URL) throws {
        id = zip
        let archive = try Archive(url:zip, accessMode:.read)
        guard let first = archive.makeIterator().next(), !first.isCompressed,
              first.path == "video.mp4" || first.path.hasSuffix(".jpg") else {
            throw CaptureError("No media preview available")
        }
        let handle = try FileHandle(forReadingFrom:zip)
        input = handle
        let data = try handle.read(upToCount:30) ?? Data()
        func word(_ i: Int) -> UInt64 { UInt64(data[i]) + 256*UInt64(data[i+1]) }
        guard data.count == 30, data.prefix(4) == Data([80,75,3,4]), word(8) == 0,
              word(26) == first.path.utf8.count, try handle.read(upToCount:Int(word(26))) == Data(first.path.utf8) else {
            throw CaptureError("Unexpected ZIP header")
        }
        let base = 30 + word(26) + word(28)
        let size = try handle.seekToEnd()
        guard size >= base, first.uncompressedSize <= size-base, first.uncompressedSize <= UInt64(Int64.max)
            else { throw CaptureError("Incomplete archive") }
        offset = base
        length = Int64(first.uncompressedSize)
        if first.path.hasSuffix(".jpg") {
            try handle.seek(toOffset:base)
            guard first.uncompressedSize <= 64*1024*1024,
                  let bytes = try handle.read(upToCount:Int(first.uncompressedSize)),
                  let image = UIImage(data:bytes) else { throw CaptureError("Cannot open photo") }
            photo = image
        } else { photo = nil }
        super.init()
        if photo == nil {
            let asset = AVURLAsset(url:URL(string:"fieldtwin://preview/video.mp4")!)
            asset.resourceLoader.setDelegate(self,queue:queue)
            player = AVPlayer(playerItem:AVPlayerItem(asset:asset))
        }
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader,
                        shouldWaitForLoadingOfRequestedResource request: AVAssetResourceLoadingRequest) -> Bool {
        if let info = request.contentInformationRequest {
            info.contentType = UTType.mpeg4Movie.identifier
            info.contentLength = length
            info.isByteRangeAccessSupported = true
        }
        do {
            if let data = request.dataRequest {
                var position = data.currentOffset
                guard position >= 0, position <= length, data.requestedOffset >= 0, data.requestedOffset <= length else {
                    throw CaptureError("Invalid media range")
                }
                let end = data.requestsAllDataToEndOfResource ? length :
                    data.requestedOffset + min(length-data.requestedOffset,Int64(data.requestedLength))
                try input.seek(toOffset:offset+UInt64(position))
                while position < end && !request.isCancelled {
                    guard let block = try input.read(upToCount:Int(min(end-position,256*1024))), !block.isEmpty
                        else { throw CaptureError("Video truncated") }
                    data.respond(with:block); position += Int64(block.count)
                }
            }
            if !request.isCancelled { request.finishLoading() }
        } catch { request.finishLoading(with:error) }
        return true
    }
    func thumbnail() async throws -> UIImage? {
        if let photo { return await photo.byPreparingThumbnail(ofSize:CGSize(width:150,height:150)) }
        guard let asset = await player?.currentItem?.asset else { return nil }
        let generator = AVAssetImageGenerator(asset:asset)
        generator.maximumSize = CGSize(width:150,height:150)
        let result = try await generator.image(at:.zero)
        return UIImage(cgImage:result.image)
    }
}

struct Playback: View {
    let preview: Preview
    @Environment(\.dismiss) var dismiss
    var body: some View {
        ZStack(alignment:.topTrailing) {
            Color.black.ignoresSafeArea()
            if let player = preview.player {
                VideoPlayer(player:player).onAppear { player.play() }.onDisappear { player.pause() }
            } else if let image = preview.photo {
                Image(uiImage:image).resizable().scaledToFit().frame(maxWidth:.infinity,maxHeight:.infinity)
            }
            Button { dismiss() } label: { Image(systemName:"xmark.circle.fill").font(.title).padding() }
                .foregroundStyle(.white)
        }
    }
}

struct ShareSheet: UIViewControllerRepresentable {
    let items: [URL]
    func makeUIViewController(context:Context) -> UIActivityViewController {
        UIActivityViewController(activityItems:items, applicationActivities:nil)
    }
    func updateUIViewController(_ vc:UIActivityViewController,context:Context) {}
}
