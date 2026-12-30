//
//  ScreenCapturer.swift — native macOS ScreenCaptureKit video + system audio
//  capturer that feeds raw NV12 frames and 48 kHz stereo Float32 PCM directly
//  to ffmpeg, bypassing the broken/deprecated AVFoundation AVCaptureScreenInput.
//
//  MirrorCast for macOS · Powered by Greenstein.Design
//

import AppKit
import CoreMedia
import CoreVideo
import Foundation
import ScreenCaptureKit

enum MCLog {
    private static let lock = NSLock()
    static let logURL: URL = {
        let dir = FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/Logs", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir.appendingPathComponent("MirrorCast.log")
    }()

    static func write(_ message: String) {
        let line = "[\(ISO8601DateFormatter().string(from: Date()))] \(message)\n"
        lock.lock()
        defer { lock.unlock() }
        if !FileManager.default.fileExists(atPath: logURL.path) {
            FileManager.default.createFile(atPath: logURL.path, contents: nil)
        }
        if let fh = try? FileHandle(forWritingTo: logURL) {
            _ = try? fh.seekToEnd()
            fh.write(Data(line.utf8))
            try? fh.close()
        }
    }
}

final class ScreenCapturer: NSObject, SCStreamOutput, SCStreamDelegate {

    let targetWidth: Int
    let targetHeight: Int
    let fps: Int
    let captureAudio: Bool
    let aspectMode: AspectMode

    var onVideoFrame: ((Data) -> Void)?
    var onAudioPCM: ((Data) -> Void)?
    var onError: ((String) -> Void)?

    private var stream: SCStream?
    private let videoQueue = DispatchQueue(label: "MirrorCast.SCK.Video", qos: .userInteractive)
    private let audioQueue = DispatchQueue(label: "MirrorCast.SCK.Audio", qos: .userInteractive)
    private var resolvedWidth: Int
    private var resolvedHeight: Int

    private(set) var actualWidth: Int
    private(set) var actualHeight: Int

    init(maxWidth: Int, maxHeight: Int, fps: Int = 25, captureAudio: Bool, aspectMode: AspectMode = .fit) {
        self.targetWidth = maxWidth
        self.targetHeight = maxHeight
        self.fps = fps
        self.captureAudio = captureAudio
        self.aspectMode = aspectMode
        self.resolvedWidth = maxWidth
        self.resolvedHeight = maxHeight
        self.actualWidth = maxWidth
        self.actualHeight = maxHeight
        super.init()
    }

    static func computeSourceRect(displayWidth: Int, displayHeight: Int, mode: AspectMode, topSafeInset: CGFloat) -> CGRect? {
        guard mode == .crop16x9Center || mode == .crop16x9Video else { return nil }
        let dw = Double(max(2, displayWidth))
        let dh = Double(max(2, displayHeight))
        let targetAspect = 16.0 / 9.0
        let currentAspect = dw / dh

        if currentAspect < targetAspect - 0.01 {
            // Taller than 16:9 (e.g. MacBook Air 1470x956): crop top/bottom.
            let cropW = Int(dw) & ~1
            let cropH = max(2, Int((dw / targetAspect).rounded()) & ~1)
            let maxY = max(0, displayHeight - cropH)
            let y: Int
            if mode == .crop16x9Video {
                // Fullscreen video players (YouTube, Netflix, etc.) center the 16:9 frame
                // inside the safe area BELOW the notch (e.g. y = 32..956 -> video at y = 81..907).
                let inset = min(max(0, Int(ceil(topSafeInset))), maxY)
                let usableH = max(cropH, displayHeight - inset)
                y = min(inset + (usableH - cropH) / 2, maxY)
            } else {
                y = maxY / 2
            }
            return CGRect(x: 0, y: y, width: cropW, height: cropH)
        } else if currentAspect > targetAspect + 0.01 {
            // Wider than 16:9: crop left/right evenly.
            let cropH = Int(dh) & ~1
            let cropW = max(2, Int((dh * targetAspect).rounded()) & ~1)
            let x = max(0, (displayWidth - cropW) / 2)
            return CGRect(x: x, y: 0, width: cropW, height: cropH)
        }
        return nil
    }

    static func computeDimensions(displayWidth: Int, displayHeight: Int, maxWidth: Int, maxHeight: Int) -> (Int, Int) {
        let dw = max(2, displayWidth)
        let dh = max(2, displayHeight)
        let scale = min(Double(maxWidth) / Double(dw), Double(maxHeight) / Double(dh), 2.0)
        var w = Int((Double(dw) * scale).rounded())
        var h = Int((Double(dh) * scale).rounded())
        w = max(2, min(maxWidth, w) & ~1)
        h = max(2, min(maxHeight, h) & ~1)
        return (w, h)
    }

    /// Queries the main display and returns the even pixel dimensions that will be captured.
    func start() throws -> (width: Int, height: Int) {
        var displayResult: SCDisplay?
        var queryError: Error?
        let sem = DispatchSemaphore(value: 0)

        SCShareableContent.getExcludingDesktopWindows(false, onScreenWindowsOnly: true) { content, err in
            if let err {
                queryError = err
            } else {
                displayResult = content?.displays.first
            }
            sem.signal()
        }
        if sem.wait(timeout: .now() + 10) == .timedOut {
            throw DLNAError.network("取得螢幕資訊逾時，請確認已開啟「螢幕與系統錄音」權限。")
        }
        if let queryError {
            MCLog.write("SCK getExcludingDesktopWindows error: \(queryError)")
            throw DLNAError.network("無法擷取螢幕：\(queryError.localizedDescription)")
        }
        guard let display = displayResult else {
            throw DLNAError.network("找不到可投影的螢幕顯示器。")
        }

        var topInset: CGFloat = 0
        DispatchQueue.main.sync {
            if let mainScreen = NSScreen.screens.first(where: { $0.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? CGDirectDisplayID == display.displayID }) ?? NSScreen.main {
                topInset = mainScreen.safeAreaInsets.top
            }
        }
        let sourceRect = Self.computeSourceRect(
            displayWidth: display.width,
            displayHeight: display.height,
            mode: aspectMode,
            topSafeInset: topInset
        )
        let srcW = sourceRect.map { Int($0.width) } ?? display.width
        let srcH = sourceRect.map { Int($0.height) } ?? display.height

        let dims = Self.computeDimensions(
            displayWidth: srcW,
            displayHeight: srcH,
            maxWidth: targetWidth,
            maxHeight: targetHeight
        )
        resolvedWidth = dims.0
        resolvedHeight = dims.1
        actualWidth = dims.0
        actualHeight = dims.1

        let filter = SCContentFilter(display: display, excludingWindows: [])
        let config = SCStreamConfiguration()
        if let sourceRect {
            config.sourceRect = sourceRect
        }
        config.width = dims.0
        config.height = dims.1
        config.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
        config.queueDepth = 4
        config.showsCursor = true
        config.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        config.colorSpaceName = CGColorSpace.sRGB
        config.colorMatrix = kCVImageBufferYCbCrMatrix_ITU_R_709_2
        config.capturesAudio = captureAudio
        if captureAudio {
            config.excludesCurrentProcessAudio = true
            config.sampleRate = 48000
            config.channelCount = 2
        }

        let stream = SCStream(filter: filter, configuration: config, delegate: self)
        try stream.addStreamOutput(self, type: .screen, sampleHandlerQueue: videoQueue)
        if captureAudio {
            try stream.addStreamOutput(self, type: .audio, sampleHandlerQueue: audioQueue)
        }

        var startError: Error?
        let startSem = DispatchSemaphore(value: 0)
        stream.startCapture { err in
            startError = err
            startSem.signal()
        }
        if startSem.wait(timeout: .now() + 10) == .timedOut {
            throw DLNAError.network("啟動 ScreenCaptureKit 逾時。")
        }
        if let startError {
            MCLog.write("SCK startCapture error: \(startError)")
            throw DLNAError.network("無法啟動螢幕擷取：\(startError.localizedDescription)")
        }
        self.stream = stream
        MCLog.write("SCK started: display=\(display.width)x\(display.height) aspect=\(aspectMode.rawValue) sourceRect=\(sourceRect.map { "\(Int($0.origin.x)),\(Int($0.origin.y)),\(Int($0.width))x\(Int($0.height))" } ?? "full") -> capture=\(dims.0)x\(dims.1) audio=\(captureAudio)")
        return dims
    }

    func stop() {
        guard let stream else { return }
        self.stream = nil
        let sem = DispatchSemaphore(value: 0)
        stream.stopCapture { _ in sem.signal() }
        _ = sem.wait(timeout: .now() + 2)
        MCLog.write("SCK stopped")
    }

    // MARK: - SCStreamOutput

    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        guard sampleBuffer.isValid, CMSampleBufferDataIsReady(sampleBuffer) else { return }
        switch type {
        case .screen:
            handleVideo(sampleBuffer)
        case .audio:
            handleAudio(sampleBuffer)
        default:
            break
        }
    }

    private func handleVideo(_ sampleBuffer: CMSampleBuffer) {
        guard let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }

        guard CVPixelBufferIsPlanar(pixelBuffer), CVPixelBufferGetPlaneCount(pixelBuffer) >= 2 else { return }
        let w = min(CVPixelBufferGetWidth(pixelBuffer), resolvedWidth)
        let h = min(CVPixelBufferGetHeight(pixelBuffer), resolvedHeight)
        guard w == resolvedWidth && h == resolvedHeight else { return }

        guard let yBase = CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, 0),
              let uvBase = CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, 1) else { return }
        let yStride = CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, 0)
        let uvStride = CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, 1)
        let uvHeight = h / 2

        let totalSize = w * h + w * uvHeight
        var out = Data(count: totalSize)
        out.withUnsafeMutableBytes { raw in
            guard let dst = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            let ySrc = yBase.assumingMemoryBound(to: UInt8.self)
            for row in 0..<h {
                memcpy(dst.advanced(by: row * w), ySrc.advanced(by: row * yStride), w)
            }
            let uvDst = dst.advanced(by: w * h)
            let uvSrc = uvBase.assumingMemoryBound(to: UInt8.self)
            for row in 0..<uvHeight {
                memcpy(uvDst.advanced(by: row * w), uvSrc.advanced(by: row * uvStride), w)
            }
        }
        onVideoFrame?(out)
    }

    private func handleAudio(_ sampleBuffer: CMSampleBuffer) {
        guard let formatDesc = CMSampleBufferGetFormatDescription(sampleBuffer),
              let asbdPtr = CMAudioFormatDescriptionGetStreamBasicDescription(formatDesc) else { return }
        let asbd = asbdPtr.pointee
        let numSamples = CMSampleBufferGetNumSamples(sampleBuffer)
        guard numSamples > 0 else { return }
        guard (asbd.mFormatFlags & kAudioFormatFlagIsFloat) != 0,
              asbd.mBitsPerChannel == 32 else { return }

        let isNonInterleaved = (asbd.mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0
        let ablSize = MemoryLayout<AudioBufferList>.size + MemoryLayout<AudioBuffer>.size
        let ablRaw = UnsafeMutableRawPointer.allocate(byteCount: ablSize, alignment: MemoryLayout<AudioBufferList>.alignment)
        defer { ablRaw.deallocate() }
        let ablPtr = ablRaw.assumingMemoryBound(to: AudioBufferList.self)

        var blockBuffer: CMBlockBuffer?
        let status = CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sampleBuffer,
            bufferListSizeNeededOut: nil,
            bufferListOut: ablPtr,
            bufferListSize: ablSize,
            blockBufferAllocator: nil,
            blockBufferMemoryAllocator: nil,
            flags: 0,
            blockBufferOut: &blockBuffer
        )
        guard status == noErr else { return }
        let buffers = UnsafeMutableAudioBufferListPointer(ablPtr)
        guard buffers.count >= 1 else { return }

        var pcm = Data(count: numSamples * 2 * MemoryLayout<Float>.size)
        pcm.withUnsafeMutableBytes { outRaw in
            guard let dst = outRaw.baseAddress?.assumingMemoryBound(to: Float.self) else { return }
            if isNonInterleaved && buffers.count >= 2,
               let leftPtr = buffers[0].mData?.assumingMemoryBound(to: Float.self),
               let rightPtr = buffers[1].mData?.assumingMemoryBound(to: Float.self) {
                let leftCount = Int(buffers[0].mDataByteSize) / MemoryLayout<Float>.size
                let rightCount = Int(buffers[1].mDataByteSize) / MemoryLayout<Float>.size
                let n = min(numSamples, leftCount, rightCount)
                for i in 0..<n {
                    dst[i * 2] = leftPtr[i]
                    dst[i * 2 + 1] = rightPtr[i]
                }
            } else if !isNonInterleaved,
                      let src = buffers[0].mData?.assumingMemoryBound(to: Float.self) {
                let ch = max(1, Int(asbd.mChannelsPerFrame))
                let availFrames = Int(buffers[0].mDataByteSize) / (MemoryLayout<Float>.size * ch)
                let n = min(numSamples, availFrames)
                if ch == 2 {
                    memcpy(dst, src, n * 2 * MemoryLayout<Float>.size)
                } else {
                    for i in 0..<n {
                        let s = src[i * ch]
                        dst[i * 2] = s
                        dst[i * 2 + 1] = s
                    }
                }
            }
        }
        onAudioPCM?(pcm)
    }

    // MARK: - SCStreamDelegate

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        MCLog.write("SCK didStopWithError: \(error)")
        onError?("螢幕擷取中斷：\(error.localizedDescription)")
    }
}
