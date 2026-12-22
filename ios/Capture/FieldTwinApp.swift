import SwiftUI
import AVFoundation

@main
struct FieldTwinApp: App {
    var body: some Scene {
        WindowGroup {
            Viewfinder().preferredColorScheme(.dark).statusBarHidden()
        }
    }
}

private final class CameraSurface: UIView {
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
    var preview: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
}

private struct CameraView: UIViewRepresentable {
    let session: AVCaptureSession
    func makeUIView(context:Context) -> CameraSurface {
        let view = CameraSurface()
        view.preview.session = session
        view.preview.videoGravity = .resizeAspectFill
        return view
    }
    func updateUIView(_ uiView: CameraSurface, context: Context) {}
}

private struct Selection: Identifiable {
    let id = UUID()
    let items: [URL]
}

struct Viewfinder: View {
    @StateObject private var camera = Camera()
    @Environment(\.scenePhase) private var phase
    @AppStorage("stamp") private var stamp = true
    @AppStorage("microphone") private var mic = true
    @State private var video = true
    @State private var afterHistory: (() -> Void)?
    @State private var marker = false
    @State private var label = ""
    @State private var history = false
    @State private var selected = Set<URL>()
    @State private var share: Selection?
    @State private var preview: Preview?
    @State private var thumbnail: UIImage?
    private let mint = Color(red:0.60,green:0.91,blue:0.78)
    private let red = Color(red:1,green:0.34,blue:0.31)
    private let chip = Color.black.opacity(0.65)
    private var testing: Bool {
        #if targetEnvironment(simulator)
        return CommandLine.arguments.contains("--verify-capture")
        #else
        return false
        #endif
    }

    var body: some View {
        VStack(spacing:0) {
            ZStack {
                CameraView(session:camera.session)
                if camera.denied {
                    Button("Allow camera in Settings") {
                        UIApplication.shared.open(URL(string:UIApplication.openSettingsURLString)!)
                    }.buttonStyle(.bordered)
                }
                VStack {
                    toolbar
                    Spacer()
                    if !camera.notice.isEmpty {
                        Text(camera.notice).font(.footnote).padding(10).background(chip,in:RoundedRectangle(cornerRadius:10))
                            .task(id:camera.notice) {
                                try? await Task.sleep(nanoseconds:4_000_000_000)
                                if !Task.isCancelled { camera.notice = "" }
                            }
                    }
                    HStack(alignment:.bottom) {
                        if stamp { stampView }
                        Spacer()
                        if !camera.recording, let latest = camera.captures.first {
                            Button { share = Selection(items:[latest]) } label: { icon("square.and.arrow.up") }
                                .accessibilityLabel("Share latest ZIP").disabled(camera.saving > 0 || camera.working)
                        }
                    }
                }.padding(14)
            }.clipped()
            controls
        }
        .background(Color.black.ignoresSafeArea()).foregroundStyle(.white).tint(mint)
        .onAppear {
            #if targetEnvironment(simulator)
            if testing { SimulatorCheck.run(); return }
            #endif
            camera.activate()
        }
        .onChange(of:phase) { state in
            guard !testing else { return }
            if state == .background { camera.deactivate() }
            if state == .active && !camera.ready { camera.activate() }
        }
        .onChange(of:camera.recording) { UIApplication.shared.isIdleTimerDisabled = $0 }
        .task(id:camera.captures.first) {
            thumbnail = nil
            if let url = camera.captures.first {
                thumbnail = try? await Task.detached(priority:.utility) { try await Preview(url).thumbnail() }.value
            }
        }
        .sheet(item:$share) { ShareSheet(items:$0.items) }
        .sheet(isPresented:$history, onDismiss:{
            afterHistory?()
            afterHistory = nil
        }) { captures }
        .fullScreenCover(item:$preview) { Playback(preview:$0) }
        .alert("Mark a place",isPresented:$marker) {
            TextField("Label",text:$label)
            Button("Mark") { camera.marker(label,revisit:false) }.disabled(label.isEmpty)
            Button("Revisit") { camera.marker(label,revisit:true) }.disabled(label.isEmpty)
            Button("Cancel",role:.cancel) {}
        }
    }

    private func icon(_ name: String) -> some View {
        Image(systemName:name).font(.system(size:19,weight:.medium)).frame(width:46,height:46).background(chip,in:Circle())
    }
    private var toolbar: some View {
        ZStack {
            if camera.recording {
                HStack(spacing:7) {
                    Circle().fill(red).frame(width:9,height:9)
                    Text(String(format:"%02d:%02d",camera.elapsed / 60,camera.elapsed % 60)).monospacedDigit().bold()
                }.padding(.horizontal,14).padding(.vertical,8).background(chip,in:Capsule())
            }
            HStack {
                if video {
                    Button { mic.toggle() } label: { icon((camera.recording ? camera.liveMic : mic) ? "mic.fill":"mic.slash.fill") }
                        .accessibilityLabel("Microphone").disabled(camera.recording || camera.working)
                }
                Spacer()
                if camera.recording {
                    Button { marker = true } label: { icon("flag.fill") }.accessibilityLabel("Mark a place")
                } else {
                    Menu {
                        Button("Share captures…") { selected = []; history = true }.disabled(camera.captures.isEmpty)
                        Toggle("Stamp photos & videos",isOn:$stamp)
                    } label: { icon("ellipsis") }.disabled(camera.working).accessibilityLabel("Camera options")
                }
            }
        }
    }
    private var stampView: some View {
        VStack(alignment:.leading,spacing:3) {
            TimelineView(.periodic(from:.now, by:1)) { context in
                Text(context.date,format:.dateTime.year().month(.twoDigits).day(.twoDigits).hour().minute().second())
                    .font(.system(size:14,weight:.semibold)).monospacedDigit()
            }
            if !camera.readings.isEmpty { Text(camera.readings).font(.system(size:11)).foregroundColor(mint) }
        }.padding(.horizontal,10).padding(.vertical,7).background(chip,in:RoundedRectangle(cornerRadius:8))
    }

    private func open(_ url: URL) {
        Task {
            do { preview = try await Task.detached(priority:.userInitiated) { try Preview(url) }.value }
            catch { camera.message(error.localizedDescription) }
        }
    }
    private var controls: some View {
        VStack(spacing:0) {
            HStack(spacing:22) {
                ForEach([false,true],id:\.self) { movie in
                    if !camera.recording || movie {
                        Button(movie ? "VIDEO":"PHOTO") { video = movie }
                            .foregroundColor(movie == video ? mint:.secondary)
                            .font(.system(size:13,weight:.semibold)).tracking(1)
                    }
                }
            }.frame(height:52).disabled(camera.recording || camera.working)
            ZStack {
                HStack {
                    Button { if let url = camera.captures.first { open(url) } } label: {
                        ZStack {
                            Color.white.opacity(0.13)
                            if camera.saving > 0 { ProgressView() }
                            else if let thumbnail { Image(uiImage:thumbnail).resizable().scaledToFill() }
                            else { Image(systemName:"photo").font(.title2) }
                        }.frame(width:52,height:52).clipShape(RoundedRectangle(cornerRadius:14))
                    }.disabled(camera.captures.isEmpty || camera.saving > 0 || camera.recording)
                        .opacity(camera.recording ? 0:1).accessibilityLabel("View latest capture")
                    Spacer()
                    if camera.recording {
                        Button { camera.snapshot() } label: { Circle().fill(.white).frame(width:42,height:42) }
                            .accessibilityLabel("Take photo during video")
                    } else if camera.hasFront || testing {
                        Button { camera.flip() } label: { icon("arrow.triangle.2.circlepath.camera.fill").background(.white.opacity(0.14),in:Circle()) }
                            .disabled(!camera.ready || camera.working).accessibilityLabel("Switch camera")
                    }
                }.padding(.horizontal,36)
                Button {
                    if camera.recording { camera.finish() }
                    else { camera.start(video:video,mic:mic,stamp:stamp) }
                } label: {
                    ZStack {
                        Circle().stroke(.white,lineWidth:3).frame(width:78,height:78)
                        if camera.working { ProgressView() }
                        else if camera.recording { RoundedRectangle(cornerRadius:7).fill(red).frame(width:32,height:32) }
                        else { Circle().fill(video ? red:Color.white).frame(width:66,height:66) }
                    }
                }.accessibilityLabel(camera.recording ? "Stop and save":(video ? "Start recording":"Take photo"))
                    .disabled(!camera.ready || camera.working)
            }.padding(.bottom,18)
        }
    }
    private var captures: some View {
        NavigationStack {
            List {
                ForEach(camera.captures,id:\.self) { url in
                    HStack {
                        Button {
                            if !selected.insert(url).inserted { selected.remove(url) }
                        } label: {
                            HStack {
                                Image(systemName:selected.contains(url) ? "checkmark.circle.fill":"circle")
                                Text(url.lastPathComponent).font(.caption).lineLimit(2)
                            }
                        }
                        Spacer()
                        Button("View") { afterHistory = { open(url) }; history = false }
                    }.buttonStyle(.borderless)
                }
            }.navigationTitle("Share captures").navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement:.cancellationAction) { Button("Cancel") { history = false } }
                    ToolbarItem(placement:.confirmationAction) {
                        Button("Share (\(selected.count))") {
                            let items = camera.captures.filter { selected.contains($0) }
                            afterHistory = { share = Selection(items:items) }
                            history = false
                        }
                            .disabled(selected.isEmpty)
                    }
                }
        }
    }
}
