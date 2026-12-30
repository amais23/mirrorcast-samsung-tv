//
//  StreamHub.swift — drives native ScreenCaptureKit capture into ffmpeg
//  and fans the encoded stream out through a byte-addressed ring buffer.
//
//  MirrorCast for macOS · Powered by Greenstein.Design
//

import Foundation

final class StreamHub {

    static let chunkSize = 64 * 1024
    static let ringChunks = 768                       // ≈ 48 MiB history
    static let burstBytes = 320 * chunkSize           // fallback default

    private let condition = NSCondition()
    private var ring: [(offset: Int, data: Data)] = []
    private var producedTotal = 0
    private var stopping = false
    private var process: Process?
    private var capturer: ScreenCapturer?
    private var pacer: DispatchSourceTimer?
    private var videoPipe: Pipe?
    private var audioFIFOPath: String?
    private var audioFD: Int32 = -1

    private let stateLock = NSLock()
    private var latestFrame: Data?
    private var audioBuffer = Data()
    private var videoWriteInFlight = false
    private var audioWriteInFlight = false
    private var lastStderrLines: [String] = []
    private let videoWriteQueue = DispatchQueue(label: "MirrorCast.Pipe.Video", qos: .userInteractive)
    private let audioWriteQueue = DispatchQueue(label: "MirrorCast.Pipe.Audio", qos: .userInteractive)

    private let ffmpeg: URL
    private let profile: MirrorProfile
    private let captureAudio: Bool
    private let aspectMode: AspectMode
    private let burstBytes: Int
    private let audioBytesPerTick: Int

    var onEncoderFailure: ((String) -> Void)?
    var onRawChunk: ((Data) -> Void)?

    var total: Int {
        condition.lock(); defer { condition.unlock() }
        return producedTotal
    }

    var lastError: String {
        stateLock.lock(); defer { stateLock.unlock() }
        return lastStderrLines.suffix(3).joined(separator: " / ")
    }

    init(ffmpeg: URL, profile: MirrorProfile, captureAudio: Bool, burstBytes: Int? = nil, aspectMode: AspectMode = .fit) {
        self.ffmpeg = ffmpeg
        self.profile = profile
        self.captureAudio = captureAudio
        self.aspectMode = aspectMode
        self.burstBytes = burstBytes ?? profile.bufferBytes
        self.audioBytesPerTick = (48000 / max(1, profile.fps)) * 2 * 4
    }

    // MARK: Lifecycle

    func start() throws {
        signal(SIGPIPE, SIG_IGN)
        let cap = ScreenCapturer(
            maxWidth: profile.maxWidth,
            maxHeight: profile.maxHeight,
            fps: profile.fps,
            captureAudio: captureAudio,
            aspectMode: aspectMode
        )
        cap.onVideoFrame = { [weak self] frame in
            guard let self else { return }
            self.stateLock.lock()
            self.latestFrame = frame
            self.stateLock.unlock()
        }
        cap.onAudioPCM = { [weak self] pcm in
            guard let self else { return }
            self.stateLock.lock()
            self.audioBuffer.append(pcm)
            // Keep audio backlog bounded at ~0.25 s to keep lip-sync tight.
            let maxBacklog = 12000 * 2 * 4
            if self.audioBuffer.count > maxBacklog {
                self.audioBuffer.removeFirst(self.audioBuffer.count - maxBacklog)
            }
            self.stateLock.unlock()
        }
        cap.onError = { [weak self] msg in
            guard let self else { return }
            self.condition.lock(); let done = self.stopping; self.condition.unlock()
            if !done { self.onEncoderFailure?(msg) }
        }

        let dims = try cap.start()
        self.capturer = cap

        var fifoPath: String?
        if captureAudio {
            let p = "/tmp/mirrorcast-audio-\(UUID().uuidString).pcm"
            guard mkfifo(p, 0o600) == 0 else {
                cap.stop()
                throw DLNAError.network("無法建立音訊串流管道（errno \(errno)）。")
            }
            fifoPath = p
            self.audioFIFOPath = p
        }

        let args = profile.ffmpegRawArguments(
            width: dims.width,
            height: dims.height,
            audioFIFO: fifoPath,
            stretch16x9: aspectMode == .stretch16x9
        )
        MCLog.write("ffmpeg \(args.joined(separator: " "))")

        let proc = Process()
        proc.executableURL = ffmpeg
        proc.arguments = args
        let stdinPipe = Pipe()
        let stdoutPipe = Pipe()
        let stderrPipe = Pipe()
        proc.standardInput = stdinPipe
        proc.standardOutput = stdoutPipe
        proc.standardError = stderrPipe
        self.videoPipe = stdinPipe

        do {
            try proc.run()
        } catch {
            cap.stop()
            cleanupFIFO()
            throw DLNAError.network("無法啟動 ffmpeg：\(error.localizedDescription)")
        }
        self.process = proc

        // Drain stderr into log + lastError.
        let errHandle = stderrPipe.fileHandleForReading
        errHandle.readabilityHandler = { [weak self] handle in
            let data = handle.availableData
            if data.isEmpty { handle.readabilityHandler = nil; return }
            let text = String(decoding: data, as: UTF8.self)
            for line in text.split(separator: "\n") {
                let s = String(line).trimmingCharacters(in: .whitespacesAndNewlines)
                if s.isEmpty { continue }
                MCLog.write("ffmpeg: \(s)")
                self?.stateLock.lock()
                self?.lastStderrLines.append(s)
                if (self?.lastStderrLines.count ?? 0) > 20 {
                    self?.lastStderrLines.removeFirst()
                }
                self?.stateLock.unlock()
            }
        }

        // Open audio FIFO non-blockingly with retry so stop() or early ffmpeg exit never deadlocks.
        if let fifoPath {
            let openQueue = DispatchQueue(label: "MirrorCast.Pipe.AudioOpen", qos: .userInteractive)
            openQueue.async { [weak self] in
                guard let self else { return }
                var fd: Int32 = -1
                for _ in 0..<250 { // up to 5 s
                    self.condition.lock(); let done = self.stopping; self.condition.unlock()
                    if done { return }
                    fd = open(fifoPath, O_WRONLY | O_NONBLOCK)
                    if fd >= 0 { break }
                    if errno != ENXIO { break }
                    Thread.sleep(forTimeInterval: 0.02)
                }
                guard fd >= 0 else {
                    MCLog.write("audio FIFO open failed errno=\(errno)")
                    return
                }
                let flags = fcntl(fd, F_GETFL)
                if flags >= 0 { _ = fcntl(fd, F_SETFL, flags & ~O_NONBLOCK) }
                self.stateLock.lock()
                if self.stopping {
                    self.stateLock.unlock()
                    close(fd)
                    return
                }
                self.audioFD = fd
                self.stateLock.unlock()
                MCLog.write("audio FIFO opened fd=\(fd)")
            }
        }

        // Start CFR pacer matching profile.fps (exact stereo Float32 samples per video frame).
        let intervalNs = 1_000_000_000 / max(1, profile.fps)
        let timer = DispatchSource.makeTimerSource(queue: DispatchQueue(label: "MirrorCast.Pacer", qos: .userInteractive))
        timer.schedule(deadline: .now() + .nanoseconds(intervalNs), repeating: .nanoseconds(intervalNs), leeway: .milliseconds(2))
        timer.setEventHandler { [weak self] in self?.tick() }
        self.pacer = timer
        timer.resume()

        // Read encoded bytes into the ring buffer.
        let outHandle = stdoutPipe.fileHandleForReading
        let readThread = Thread { [weak self] in
            self?.pump(outHandle, proc: proc)
        }
        readThread.name = "MirrorCast.Encoder"
        readThread.stackSize = 512 * 1024
        readThread.start()
    }

    private func tick() {
        condition.lock(); let done = stopping; condition.unlock()
        if done { return }

        stateLock.lock()
        let frame = latestFrame
        let afd = audioFD
        let vBusy = videoWriteInFlight
        let aBusy = audioWriteInFlight
        guard frame != nil else {
            stateLock.unlock()
            return
        }
        var audioChunk: Data?
        if captureAudio && afd >= 0 && !aBusy {
            let need = audioBytesPerTick
            if audioBuffer.count >= need {
                audioChunk = audioBuffer.prefix(need)
                audioBuffer.removeFirst(need)
            } else {
                var chunk = audioBuffer
                audioBuffer.removeAll(keepingCapacity: true)
                chunk.append(Data(count: need - chunk.count))
                audioChunk = chunk
            }
            audioWriteInFlight = true
        }
        if !vBusy {
            videoWriteInFlight = true
        }
        stateLock.unlock()

        if let audioChunk, afd >= 0 {
            audioWriteQueue.async { [weak self] in
                self?.writeAll(fd: afd, data: audioChunk)
                self?.stateLock.lock()
                self?.audioWriteInFlight = false
                self?.stateLock.unlock()
            }
        }
        if !vBusy, let frame, let vfd = videoPipe?.fileHandleForWriting.fileDescriptor {
            videoWriteQueue.async { [weak self] in
                self?.writeAll(fd: vfd, data: frame)
                self?.stateLock.lock()
                self?.videoWriteInFlight = false
                self?.stateLock.unlock()
            }
        }
    }

    private func writeAll(fd: Int32, data: Data) {
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            var sent = 0
            while sent < data.count {
                condition.lock(); let done = stopping; condition.unlock()
                if done { return }
                let n = write(fd, base.advanced(by: sent), data.count - sent)
                if n <= 0 { return }
                sent += n
            }
        }
    }

    func stop() {
        condition.lock()
        if stopping { condition.unlock(); return }
        stopping = true
        condition.broadcast()
        condition.unlock()

        pacer?.cancel(); pacer = nil
        capturer?.stop(); capturer = nil

        stateLock.lock()
        let afd = audioFD
        audioFD = -1
        stateLock.unlock()
        if afd >= 0 { close(afd) }
        try? videoPipe?.fileHandleForWriting.close()
        videoPipe = nil

        if let proc = process {
            process = nil
            let pid = proc.processIdentifier
            proc.terminate()
            let deadline = Date().addingTimeInterval(0.6)
            while proc.isRunning && Date() < deadline {
                Thread.sleep(forTimeInterval: 0.05)
            }
            if proc.isRunning {
                kill(pid, SIGKILL)
            }
        }
        cleanupFIFO()
        MCLog.write("StreamHub stopped (produced=\(producedTotal))")
    }

    private func cleanupFIFO() {
        if let p = audioFIFOPath {
            unlink(p)
            audioFIFOPath = nil
        }
    }

    @discardableResult
    func waitForBuffer(bytes: Int, timeout: TimeInterval) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            condition.lock(); let done = stopping; let tot = producedTotal; condition.unlock()
            if done { return false }
            if tot >= bytes { return true }
            Thread.sleep(forTimeInterval: 0.25)
        }
        return total >= bytes
    }

    // MARK: Producer

    private func pump(_ handle: FileHandle, proc: Process) {
        while true {
            let data = handle.availableData
            if data.isEmpty { break }
            if let hook = onRawChunk {
                condition.lock()
                if stopping { condition.unlock(); break }
                producedTotal += data.count
                condition.unlock()
                hook(data)
                continue
            }
            condition.lock()
            if stopping { condition.unlock(); break }
            ring.append((offset: producedTotal, data: data))
            producedTotal += data.count
            while ring.count > Self.ringChunks { ring.removeFirst() }
            condition.broadcast()
            condition.unlock()
        }

        condition.lock(); let stoppingNow = stopping; condition.unlock()
        if stoppingNow { return }
        let detail = lastError.isEmpty ? "" : "\n(\(lastError))"
        MCLog.write("ffmpeg exited unexpectedly (produced=\(producedTotal)): \(lastError)")
        onEncoderFailure?("編碼器意外中止，請確認螢幕錄製權限與 ffmpeg 狀態。\(detail)")
    }

    // MARK: Consumer

    func stream(from wantByte: Int?,
                onBase: ((Int) -> Void)?,
                write: (Data) throws -> Void) rethrows {
        var position: Int
        condition.lock()
        let oldest = ring.first?.offset ?? producedTotal
        if let want = wantByte, want >= oldest {
            position = want
        } else if wantByte != nil {
            position = oldest
        } else {
            position = max(oldest, producedTotal - self.burstBytes)
            onBase?(position)
        }
        condition.unlock()

        while true {
            var pending: [Data] = []
            condition.lock()
            while producedTotal <= position && !stopping {
                condition.wait(until: Date().addingTimeInterval(5))
            }
            if stopping { condition.unlock(); return }
            let first = ring.first?.offset ?? producedTotal
            if position < first { position = first }
            for entry in ring where entry.offset + entry.data.count > position {
                if entry.offset >= position {
                    pending.append(entry.data)
                } else {
                    pending.append(entry.data.subdata(in: (position - entry.offset)..<entry.data.count))
                }
            }
            position = producedTotal
            condition.unlock()

            for block in pending { try write(block) }
        }
    }

    func tail(_ count: Int) -> Data {
        condition.lock(); defer { condition.unlock() }
        var collected = Data()
        for entry in ring.reversed() {
            collected = entry.data + collected
            if collected.count >= count { break }
        }
        if collected.count >= count {
            return collected.suffix(count)
        }
        var padded = Data([0x00, 0x00, 0x01, 0xBE])
        let padLength = max(0, count - collected.count - 6)
        padded.append(UInt8((padLength >> 8) & 0xFF))
        padded.append(UInt8(padLength & 0xFF))
        padded.append(Data(repeating: 0xFF, count: padLength))
        padded.append(collected)
        return padded.prefix(count)
    }
}
