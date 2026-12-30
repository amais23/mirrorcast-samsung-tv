//
//  MirrorEngine.swift — glues capture, streaming and DLNA control together.
//
//  MirrorCast for macOS · Powered by Greenstein.Design
//

import Foundation
import IOKit.pwr_mgt

enum MirrorState {
    case idle
    case preparing(String)
    case mirroring(String)
    case failed(String)
}

final class MirrorEngine {

    static let streamPort: UInt16 = 8790

    private(set) var state: MirrorState = .idle {
        didSet { DispatchQueue.main.async { self.onState?(self.state) } }
    }
    var onState: ((MirrorState) -> Void)?
    var onLog: ((String) -> Void)?

    private var hub: StreamHub?
    private var server: HTTPStreamServer?
    private var wsServer: WSStreamServer?
    private var transport: AVTransport?
    private var watchdog: DispatchSourceTimer?
    private var streamURL: String = ""
    private var profile: MirrorProfile = .dlnaProfiles[0]
    private var stoppedByUser = false
    private var sleepAssertionID: IOPMAssertionID = 0
    private let sleepLock = NSLock()

    deinit {
        setPreventDisplaySleep(false)
    }

    func updatePreventSleep(_ enable: Bool) {
        if isRunning {
            setPreventDisplaySleep(enable)
        } else {
            setPreventDisplaySleep(false)
        }
    }

    private func setPreventDisplaySleep(_ enable: Bool) {
        sleepLock.lock()
        defer { sleepLock.unlock() }
        if enable {
            guard sleepAssertionID == 0 else { return }
            var id: IOPMAssertionID = 0
            let r = IOPMAssertionCreateWithName(
                kIOPMAssertionTypePreventUserIdleDisplaySleep as CFString,
                IOPMAssertionLevel(kIOPMAssertionLevelOn),
                "MirrorCast 正在投影畫面至電視" as CFString,
                &id
            )
            if r == kIOReturnSuccess {
                sleepAssertionID = id
                MCLog.write("Display sleep prevention enabled (id=\(id))")
            }
        } else if sleepAssertionID != 0 {
            IOPMAssertionRelease(sleepAssertionID)
            MCLog.write("Display sleep prevention released (id=\(sleepAssertionID))")
            sleepAssertionID = 0
        }
    }

    var isRunning: Bool {
        if case .idle = state { return false }
        if case .failed = state { return false }
        return true
    }

    // MARK: - Environment

    /// ffmpeg is not bundled (licensing); we locate a user-installed copy.
    static func findFFmpeg() -> URL? {
        let candidates = ["/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg",
                          "/opt/local/bin/ffmpeg", "/usr/bin/ffmpeg"]
        for path in candidates where FileManager.default.isExecutableFile(atPath: path) {
            return URL(fileURLWithPath: path)
        }
        return nil
    }

    /// Raw output of `ffmpeg -f avfoundation -list_devices true -i ""`.
    static func deviceListing() -> String {
        guard let ffmpeg = findFFmpeg() else { return "" }
        let proc = Process()
        proc.executableURL = ffmpeg
        proc.arguments = ["-f", "avfoundation", "-list_devices", "true", "-i", ""]
        let pipe = Pipe()
        proc.standardError = pipe
        proc.standardOutput = FileHandle.nullDevice
        do { try proc.run() } catch { return "" }
        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        proc.waitUntilExit()
        return String(decoding: data, as: UTF8.self)
    }

    static func screenIndex(from listing: String) -> String {
        rxFirst(listing, #"\[(\d+)\]\s+Capture screen 0"#) ?? "0"
    }

    /// Index of a loopback input (BlackHole) so system sound can be captured.
    static func audioIndex(from listing: String) -> String? {
        guard let audioPart = listing.components(separatedBy: "audio devices:").last else { return nil }
        return rxFirst(audioPart, #"\[(\d+)\]\s+[^\n]*BlackHole"#)
    }

    /// Native ScreenCaptureKit handles system audio on macOS 13+ without BlackHole.
    static var hasLoopbackAudio: Bool { true }

    private static func localAddress(towards host: String) -> String {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        defer { if fd >= 0 { close(fd) } }
        guard fd >= 0 else { return "127.0.0.1" }
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = UInt16(9).bigEndian
        addr.sin_addr.s_addr = inet_addr(host)
        let ok = withUnsafePointer(to: &addr) { p in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                connect(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard ok == 0 else { return "127.0.0.1" }
        var local = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        let got = withUnsafeMutablePointer(to: &local) { p in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                getsockname(fd, sa, &len)
            }
        }
        guard got == 0 else { return "127.0.0.1" }
        return String(cString: inet_ntoa(local.sin_addr))
    }

    static func localLanAddress() -> String {
        let probed = localAddress(towards: "192.168.0.50")
        if probed != "127.0.0.1" { return probed }
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return "127.0.0.1" }
        defer { freeifaddrs(ifaddr) }
        var ptr: UnsafeMutablePointer<ifaddrs>? = first
        while let cur = ptr?.pointee {
            if let sa = cur.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET) {
                let name = String(cString: cur.ifa_name)
                if name != "lo0" {
                    var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                    if getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                        let ip = String(cString: host)
                        if !ip.hasPrefix("169.254.") { return ip }
                    }
                }
            }
            ptr = cur.ifa_next
        }
        return "127.0.0.1"
    }

    // MARK: - Control

    func startMSE(profile: MirrorProfile, captureAudio: Bool, aspect: AspectMode = .fit, preventSleep: Bool = true) {
        guard !isRunning else { return }
        stoppedByUser = false
        self.profile = profile
        if preventSleep { setPreventDisplaySleep(true) }
        state = .preparing("正在啟動硬體編碼器（MSE）…")

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self else { return }
            guard let ffmpeg = Self.findFFmpeg() else {
                self.state = .failed("找不到 ffmpeg，請在選單中點選「安裝 ffmpeg…」查看說明。")
                return
            }

            let ip = Self.localLanAddress()
            let resLabel = profile.maxWidth >= 3000 ? "4K/3K" : (profile.maxWidth >= 1920 ? "1080p" : "720p")
            let mime = captureAudio
                ? #"video/mp4; codecs="avc1.4D4029, mp4a.40.2""#
                : #"video/mp4; codecs="avc1.4D4029""#
            let escapedMime = mime.replacingOccurrences(of: "\"", with: "\\\"")
            let hello = "{\"type\":\"hello\",\"name\":\"Mac 電腦\",\"res\":\"\(resLabel)\",\"mime\":\"\(escapedMime)\",\"hasAudio\":\(captureAudio ? "true" : "false")}"
            let ping = "{\"ok\":true,\"name\":\"Mac 電腦\",\"res\":\"\(resLabel)\"}"

            let ws = WSStreamServer(port: Self.streamPort, helloJSON: hello, pingJSON: ping)
            ws.onLog = { [weak self] msg in
                MCLog.write("WS: \(msg)")
                self?.onLog?(msg)
            }
            ws.onClientCountChange = { [weak self] count in
                guard let self, !self.stoppedByUser else { return }
                if count > 0 {
                    self.state = .mirroring("電視接收器（已連線 \(count) 台）")
                } else {
                    self.state = .mirroring("等待電視接收器連線（\(ip):\(Self.streamPort)）")
                }
            }
            do {
                try ws.start()
            } catch {
                self.state = .failed(error.localizedDescription)
                return
            }
            self.wsServer = ws

            let parser = MP4BoxParser { [weak ws] seg, isInit in
                ws?.pushSegment(seg, isInit: isInit)
            }

            let hub = StreamHub(ffmpeg: ffmpeg, profile: profile, captureAudio: captureAudio, burstBytes: 0, aspectMode: aspect)
            hub.onRawChunk = { data in
                parser.feed(data)
            }
            hub.onEncoderFailure = { [weak self] message in
                self?.state = .failed(message)
                self?.teardown()
            }
            do {
                try hub.start()
            } catch {
                self.state = .failed(error.localizedDescription)
                self.teardown()
                return
            }
            self.hub = hub
            MCLog.write("MSE stream ready at ws://\(ip):\(Self.streamPort)/ws-fmp4-av (\(profile.id), audio=\(captureAudio))")
            self.state = .mirroring("等待電視接收器連線（\(ip):\(Self.streamPort)）")
        }
    }

    func start(device: DLNADevice, profile: MirrorProfile, captureAudio: Bool, latency: LatencyMode = .ultraLow, aspect: AspectMode = .fit, preventSleep: Bool = true) {
        guard !isRunning else { return }
        stoppedByUser = false
        self.profile = profile
        if preventSleep { setPreventDisplaySleep(true) }
        state = .preparing("正在啟動編碼器…")

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self else { return }
            guard let ffmpeg = Self.findFFmpeg() else {
                self.state = .failed("找不到 ffmpeg，請在選單中點選「安裝 ffmpeg…」查看說明。")
                return
            }
            let described = device.controlURL == nil ? SSDP.describe(device) : device
            guard described.controlURL != nil else {
                self.state = .failed("\(described.name) 不支援播放控制（找不到 AVTransport 服務）。")
                return
            }
            let transport = AVTransport(device: described)
            self.transport = transport

            let hub = StreamHub(ffmpeg: ffmpeg, profile: profile, captureAudio: captureAudio, burstBytes: latency.bufferBytes, aspectMode: aspect)
            hub.onEncoderFailure = { [weak self] message in
                self?.state = .failed(message)
                self?.teardown()
            }
            do {
                try hub.start()
            } catch {
                self.state = .failed(error.localizedDescription)
                self.teardown()
                return
            }
            self.hub = hub

            let server = HTTPStreamServer(port: Self.streamPort, hub: hub)
            server.mime = profile.mime
            server.dlnaFlags = profile.dlnaFlags
            server.acceptRanges = profile.acceptRanges
            server.onLog = { [weak self] msg in
                MCLog.write("HTTP: \(msg)")
                self?.onLog?(msg)
            }
            do {
                try server.start()
            } catch {
                self.state = .failed(error.localizedDescription)
                self.teardown()
                return
            }
            self.server = server

            // Give the TV a configurable buffer cushion before it starts pulling.
            self.state = .preparing("正在緩衝中（\(latency.title)）…")
            let filled = hub.waitForBuffer(bytes: latency.bufferBytes, timeout: latency.waitTimeout)
            if self.stoppedByUser { return }
            MCLog.write("Buffer after wait: \(hub.total) bytes (target=\(latency.bufferBytes), filled=\(filled), latency=\(latency.rawValue))")
            guard hub.total >= 64 * 1024 else {
                let extra = hub.lastError.isEmpty ? "" : "\n\n\(hub.lastError)"
                self.state = .failed("編碼器未產生任何資料，請確認「螢幕與系統錄音」權限已生效。\(extra)")
                self.teardown()
                return
            }

            let ip = Self.localAddress(towards: described.ip)
            self.streamURL = "http://\(ip):\(Self.streamPort)/screen.\(profile.fileExtension)"
            MCLog.write("Stream-URL: \(self.streamURL) -> \(described.name) (\(described.ip))")
            self.onLog?("Stream-URL: \(self.streamURL)")

            do {
                try self.push()
            } catch {
                self.state = .failed(error.localizedDescription)
                self.teardown()
                return
            }
            self.state = .mirroring(described.name)
            self.startWatchdog()
        }
    }

    func stop() {
        stoppedByUser = true
        transport?.stop()
        teardown()
        state = .idle
    }

    /// Starts capture + HTTP server without pushing to a TV. Used to verify the
    /// local half of the pipeline:
    ///   MIRRORCAST_SELFTEST=1 open -a MirrorCast
    ///   curl -r 0-2000000 http://localhost:8790/screen.mpg -o probe.mpg
    func startSelfTest(profile: MirrorProfile, captureAudio: Bool) {
        guard !isRunning, let ffmpeg = Self.findFFmpeg() else {
            state = .failed("找不到 ffmpeg，無法執行自我測試。")
            return
        }
        self.profile = profile
        stoppedByUser = false
        let hub = StreamHub(ffmpeg: ffmpeg, profile: profile, captureAudio: captureAudio)
        hub.onEncoderFailure = { [weak self] in self?.state = .failed($0) }
        do { try hub.start() } catch {
            state = .failed(error.localizedDescription); return
        }
        self.hub = hub
        let server = HTTPStreamServer(port: Self.streamPort, hub: hub)
        server.mime = profile.mime
        server.dlnaFlags = profile.dlnaFlags
        server.acceptRanges = profile.acceptRanges
        self.server = server
        do { try server.start() } catch {
            state = .failed(error.localizedDescription); return
        }
        state = .preparing("自我測試：串流位於連接埠 \(Self.streamPort)")
    }

    private func push() throws {
        guard let transport else { return }
        server?.resetSession()
        try transport.play(url: streamURL,
                           title: "Mac 螢幕投影",
                           mime: profile.mime,
                           dlnaFlags: profile.dlnaFlags,
                           size: HTTPStreamServer.fakeSize,
                           duration: HTTPStreamServer.fakeDuration)
    }

    private func teardown() {
        setPreventDisplaySleep(false)
        watchdog?.cancel(); watchdog = nil
        wsServer?.stop(); wsServer = nil
        server?.stop(); server = nil
        hub?.stop(); hub = nil
    }

    /// Re-pushes if the TV drops the session (it does so after seeking, after
    /// the advertised duration, or when it briefly loses the stream).
    private func startWatchdog() {
        let timer = DispatchSource.makeTimerSource(queue: .global(qos: .utility))
        timer.schedule(deadline: .now() + 5, repeating: 5)
        var failures = 0
        timer.setEventHandler { [weak self] in
            guard let self, let transport = self.transport, !self.stoppedByUser else { return }
            let current = transport.transportState() ?? "?"
            MCLog.write("Watchdog TV state=\(current) hubTotal=\(self.hub?.total ?? -1)")
            switch current {
            case "PLAYING":
                failures = 0
            case "STOPPED", "NO_MEDIA_PRESENT":
                failures += 1
                if failures > 8 {
                    self.state = .failed("電視拒絕播放此串流，請改選其他畫質／格式。")
                    self.teardown()
                    return
                }
                MCLog.write("TV stopped — re-pushing stream (attempt \(failures))")
                self.onLog?("電視已停止播放 — 重新推送中…")
                try? self.push()
            default:
                break
            }
        }
        timer.resume()
        watchdog = timer
    }
}
