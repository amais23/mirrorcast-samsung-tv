//
//  Profiles.swift — encoder/container profiles for different TV generations.
//
//  Older DLNA TVs are extremely picky about what they accept from a *live*
//  source. The defaults here were reverse-engineered on a Philips 43PFS5301
//  (2016, non-Android) and cross-checked against the renderer profiles of
//  Universal Media Server and Serviio.
//
//  MirrorCast for macOS · Powered by Greenstein.Design
//

import Foundation

enum TransportMode: String, CaseIterable {
    case mseReceiver = "mse-receiver"
    case dlna = "dlna"

    var title: String {
        switch self {
        case .mseReceiver: return "⚡ 電視接收器超低延遲（~0.5 秒，需開電視 App）"
        case .dlna: return "📺 電視內建 DLNA（~2.5 秒，免開電視 App）"
        }
    }

    static func by(id: String) -> TransportMode {
        TransportMode(rawValue: id) ?? .mseReceiver
    }
}

enum LatencyMode: String, CaseIterable {
    case ultraLow = "ultra-low"
    case low = "low"
    case balanced = "balanced"
    case stable = "stable"

    var title: String {
        switch self {
        case .ultraLow: return "極低延遲（256 KB，推薦）"
        case .low: return "低延遲（1 MB）"
        case .balanced: return "平衡（3 MB，約 4–6 秒）"
        case .stable: return "穩定（8 MB，約 12 秒）"
        }
    }

    var bufferBytes: Int {
        switch self {
        case .ultraLow: return 256 * 1024
        case .low: return 1024 * 1024
        case .balanced: return 3 * 1024 * 1024
        case .stable: return 8 * 1024 * 1024
        }
    }

    var waitTimeout: TimeInterval {
        switch self {
        case .ultraLow: return 8
        case .low: return 12
        case .balanced: return 18
        case .stable: return 25
        }
    }

    static func by(id: String) -> LatencyMode {
        LatencyMode(rawValue: id) ?? .ultraLow
    }
}

enum AspectMode: String, CaseIterable {
    case fit = "fit"
    case crop16x9Video = "crop-16x9-video"
    case crop16x9Center = "crop-16x9-center"
    case stretch16x9 = "stretch-16x9"

    var title: String {
        switch self {
        case .fit: return "維持原比例（不裁切，預設）"
        case .crop16x9Video: return "16:9 全螢幕影片（瀏海下方置中，YouTube 推薦）"
        case .crop16x9Center: return "16:9 滿版裁切（整螢幕置中）"
        case .stretch16x9: return "16:9 拉伸填滿（不裁切，微幅變寬）"
        }
    }

    static func by(id: String) -> AspectMode {
        if id == "crop-16x9-no-notch" { return .crop16x9Video }
        return AspectMode(rawValue: id) ?? .fit
    }
}

struct MirrorProfile: Equatable {
    let id: String
    let title: String
    let detail: String
    let mime: String
    let dlnaPN: String
    let opFlag: String
    let acceptRanges: Bool
    let bufferBytes: Int
    let maxWidth: Int
    let maxHeight: Int
    let fps: Int
    let isMSE: Bool
    let fileExtension: String
    let videoArgs: [String]
    let audioArgs: [String]
    let muxArgs: [String]

    init(id: String, title: String, detail: String, mime: String, dlnaPN: String,
         opFlag: String, acceptRanges: Bool, bufferBytes: Int,
         maxWidth: Int, maxHeight: Int, fps: Int = 25, isMSE: Bool = false,
         fileExtension: String, videoArgs: [String], audioArgs: [String], muxArgs: [String]) {
        self.id = id
        self.title = title
        self.detail = detail
        self.mime = mime
        self.dlnaPN = dlnaPN
        self.opFlag = opFlag
        self.acceptRanges = acceptRanges
        self.bufferBytes = bufferBytes
        self.maxWidth = maxWidth
        self.maxHeight = maxHeight
        self.fps = fps
        self.isMSE = isMSE
        self.fileExtension = fileExtension
        self.videoArgs = videoArgs
        self.audioArgs = audioArgs
        self.muxArgs = muxArgs
    }

    var dlnaFlags: String {
        dlnaPN + "DLNA.ORG_OP=\(opFlag);DLNA.ORG_CI=0;" +
        "DLNA.ORG_FLAGS=01500000000000000000000000000000"
    }

    static let mseProfiles: [MirrorProfile] = [
        MirrorProfile(
            id: "mse-h264-1080p-vt",
            title: "H.264 / MSE 1080p 30fps（高畫質穩定流暢，推薦）",
            detail: "約 0.9 秒延遲，固定品質 -q:v 72 + 200ms 切片（複雜畫面僅 ~16 Mbps，不爆頻寬）",
            mime: "video/mp4",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 0,
            maxWidth: 1920,
            maxHeight: 1080,
            fps: 30,
            isMSE: true,
            fileExtension: "mp4",
            videoArgs: ["-vf", "format=nv12", "-r", "30",
                        "-c:v", "h264_videotoolbox", "-profile:v", "main", "-level", "4.1",
                        "-realtime", "true", "-allow_sw", "0", "-bf", "0",
                        "-q:v", "72", "-g", "6",
                        "-color_range", "tv", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709"],
            audioArgs: ["-c:a", "aac", "-b:a", "128k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "20000", "-muxdelay", "0", "-muxpreload", "0",
                      "-movflags", "frag_keyframe+empty_moov+default_base_moof+omit_tfhd_offset",
                      "-flush_packets", "1", "-f", "mp4"]),

        MirrorProfile(
            id: "mse-h264-1080p-ll",
            title: "H.264 / MSE 1080p 30fps（極速最低延遲 0.8s，適合簡報/網頁）",
            detail: "約 0.8 秒延遲，100ms 切片 -q:v 68 -g 3（約 11–27 Mbps）",
            mime: "video/mp4",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 0,
            maxWidth: 1920,
            maxHeight: 1080,
            fps: 30,
            isMSE: true,
            fileExtension: "mp4",
            videoArgs: ["-vf", "format=nv12", "-r", "30",
                        "-c:v", "h264_videotoolbox", "-profile:v", "main", "-level", "4.1",
                        "-realtime", "true", "-allow_sw", "0", "-bf", "0",
                        "-q:v", "68", "-g", "3",
                        "-color_range", "tv", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709"],
            audioArgs: ["-c:a", "aac", "-b:a", "128k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "20000", "-muxdelay", "0", "-muxpreload", "0",
                      "-movflags", "frag_keyframe+empty_moov+default_base_moof+omit_tfhd_offset",
                      "-flush_packets", "1", "-f", "mp4"]),

        MirrorProfile(
            id: "mse-h264-720p-vt",
            title: "H.264 / MSE 720p 30fps（省頻寬最流暢）",
            detail: "約 0.8 秒延遲，低頻寬不卡頓",
            mime: "video/mp4",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 0,
            maxWidth: 1280,
            maxHeight: 720,
            fps: 30,
            isMSE: true,
            fileExtension: "mp4",
            videoArgs: ["-vf", "format=nv12", "-r", "30",
                        "-c:v", "h264_videotoolbox", "-profile:v", "main", "-level", "4.1",
                        "-realtime", "true", "-allow_sw", "0", "-bf", "0",
                        "-q:v", "70", "-g", "6",
                        "-color_range", "tv", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709"],
            audioArgs: ["-c:a", "aac", "-b:a", "128k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "20000", "-muxdelay", "0", "-muxpreload", "0",
                      "-movflags", "frag_keyframe+empty_moov+default_base_moof+omit_tfhd_offset",
                      "-flush_packets", "1", "-f", "mp4"]),
    ]

    static var dlnaProfiles: [MirrorProfile] {
        all.filter { !$0.isMSE }
    }

    static let all: [MirrorProfile] = mseProfiles + [
        MirrorProfile(
            id: "m2ts-h264-4k-35m",
            title: "H.264 / M2TS (4K/3K 超低延遲 35M CBR)",
            detail: "約 2.5 秒延遲，Retina 原生銳度（MacBook Air 維持原比例為 2940×1912）",
            mime: "video/vnd.dlna.mpeg-tts",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 256 * 1024,
            maxWidth: 3840,
            maxHeight: 2160,
            fileExtension: "m2ts",
            videoArgs: ["-vf", "format=yuv420p", "-r", "25",
                        "-c:v", "libx264", "-profile:v", "high", "-level", "5.1",
                        "-preset", "ultrafast", "-tune", "zerolatency",
                        "-b:v", "35000k", "-minrate", "35000k", "-maxrate", "35000k",
                        "-bufsize", "7000k", "-g", "15",
                        "-x264-params", "nal-hrd=cbr:force-cfr=1"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "100000", "-flush_packets", "1",
                      "-muxdelay", "0", "-muxpreload", "0",
                      "-mpegts_m2ts_mode", "1", "-f", "mpegts"]),

        MirrorProfile(
            id: "m2ts-h264-4k-25m",
            title: "H.264 / M2TS (4K/3K 低延遲 25M CBR)",
            detail: "約 2.6 秒延遲，較省 Wi-Fi 頻寬",
            mime: "video/vnd.dlna.mpeg-tts",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 256 * 1024,
            maxWidth: 3840,
            maxHeight: 2160,
            fileExtension: "m2ts",
            videoArgs: ["-vf", "format=yuv420p", "-r", "25",
                        "-c:v", "libx264", "-profile:v", "high", "-level", "5.1",
                        "-preset", "ultrafast", "-tune", "zerolatency",
                        "-b:v", "25000k", "-minrate", "25000k", "-maxrate", "25000k",
                        "-bufsize", "5000k", "-g", "15",
                        "-x264-params", "nal-hrd=cbr:force-cfr=1"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "100000", "-flush_packets", "1",
                      "-muxdelay", "0", "-muxpreload", "0",
                      "-mpegts_m2ts_mode", "1", "-f", "mpegts"]),

        MirrorProfile(
            id: "m2ts-hevc-4k-vt",
            title: "HEVC / M2TS (4K/3K 硬體編碼 省電)",
            detail: "Apple Silicon 硬體編碼（看影片超省電，靜止畫面延遲較高）",
            mime: "video/vnd.dlna.mpeg-tts",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 256 * 1024,
            maxWidth: 3840,
            maxHeight: 2160,
            fileExtension: "m2ts",
            videoArgs: ["-vf", "format=nv12", "-r", "25",
                        "-c:v", "hevc_videotoolbox", "-profile:v", "main",
                        "-realtime", "true", "-allow_sw", "0",
                        "-b:v", "35000k", "-maxrate", "35000k", "-bufsize", "7000k", "-g", "15"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "100000", "-flush_packets", "1",
                      "-muxdelay", "0", "-muxpreload", "0",
                      "-mpegts_m2ts_mode", "1", "-f", "mpegts"]),

        MirrorProfile(
            id: "m2ts-h264-1080p-ul",
            title: "H.264 / M2TS (1080p 超低延遲 25M CBR，推薦)",
            detail: "約 2 秒延遲（以 H.264 ES filler 快速填滿電視 7 MB 硬體緩衝，靜止桌面也不掉速）",
            mime: "video/vnd.dlna.mpeg-tts",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 256 * 1024,
            maxWidth: 1920,
            maxHeight: 1080,
            fileExtension: "m2ts",
            videoArgs: ["-vf", "format=yuv420p", "-r", "25",
                        "-c:v", "libx264", "-profile:v", "high", "-level", "4.1",
                        "-preset", "ultrafast", "-tune", "zerolatency",
                        "-b:v", "25000k", "-minrate", "25000k", "-maxrate", "25000k",
                        "-bufsize", "5000k", "-g", "15",
                        "-x264-params", "nal-hrd=cbr:force-cfr=1"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "100000", "-flush_packets", "1",
                      "-muxdelay", "0", "-muxpreload", "0",
                      "-mpegts_m2ts_mode", "1", "-f", "mpegts"]),

        MirrorProfile(
            id: "m2ts-h264-1080p-turbo",
            title: "H.264 / M2TS (1080p 極速 35M CBR)",
            detail: "約 2.0 秒極限延遲（需強 Wi-Fi 或有線網路）",
            mime: "video/vnd.dlna.mpeg-tts",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 256 * 1024,
            maxWidth: 1920,
            maxHeight: 1080,
            fileExtension: "m2ts",
            videoArgs: ["-vf", "format=yuv420p", "-r", "25",
                        "-c:v", "libx264", "-profile:v", "high", "-level", "4.1",
                        "-preset", "ultrafast", "-tune", "zerolatency",
                        "-b:v", "35000k", "-minrate", "35000k", "-maxrate", "35000k",
                        "-bufsize", "7000k", "-g", "15",
                        "-x264-params", "nal-hrd=cbr:force-cfr=1"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "100000", "-flush_packets", "1",
                      "-muxdelay", "0", "-muxpreload", "0",
                      "-mpegts_m2ts_mode", "1", "-f", "mpegts"]),

        MirrorProfile(
            id: "m2ts-h264-1080p",
            title: "H.264 / M2TS (1080p 省頻寬 6M)",
            detail: "約 9–11 秒延遲（適合弱 Wi-Fi 環境）",
            mime: "video/vnd.dlna.mpeg-tts",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 8 * 1024 * 1024,
            maxWidth: 1920,
            maxHeight: 1080,
            fileExtension: "m2ts",
            videoArgs: ["-vf", "format=yuv420p", "-r", "25",
                        "-c:v", "libx264", "-profile:v", "high", "-level", "4.1",
                        "-preset", "ultrafast", "-tune", "zerolatency",
                        "-b:v", "6000k", "-maxrate", "6500k", "-bufsize", "2M", "-g", "15"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "100000", "-flush_packets", "1",
                      "-muxdelay", "0", "-muxpreload", "0",
                      "-mpegts_m2ts_mode", "1", "-f", "mpegts"]),

        MirrorProfile(
            id: "m2ts-h264",
            title: "H.264 / M2TS (720p 直播)",
            detail: "720p H.264 + AC3 傳輸串流（OP=00，較省頻寬）",
            mime: "video/vnd.dlna.mpeg-tts",
            dlnaPN: "",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 6 * 1024 * 1024,
            maxWidth: 1280,
            maxHeight: 720,
            fileExtension: "m2ts",
            videoArgs: ["-vf", "format=yuv420p", "-r", "25",
                        "-c:v", "libx264", "-profile:v", "high", "-level", "4.0",
                        "-preset", "ultrafast", "-tune", "zerolatency",
                        "-b:v", "3500k", "-maxrate", "4M", "-bufsize", "1500k", "-g", "15"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "100000", "-flush_packets", "1",
                      "-muxdelay", "0", "-muxpreload", "0",
                      "-mpegts_m2ts_mode", "1", "-f", "mpegts"]),

        MirrorProfile(
            id: "ps-1080p",
            title: "MPEG-2 / AC3 (1080p 備援)",
            detail: "MPEG-PS 1080p CBR — 若電視不接受 H.264 傳輸串流時的 HD 備援",
            mime: "video/mpeg",
            dlnaPN: "",
            opFlag: "01",
            acceptRanges: true,
            bufferBytes: 12 * 1024 * 1024,
            maxWidth: 1920,
            maxHeight: 1080,
            fileExtension: "mpg",
            videoArgs: ["-vf", "format=yuv420p", "-r", "25",
                        "-c:v", "mpeg2video", "-b:v", "8000k", "-minrate", "8000k",
                        "-maxrate", "8000k", "-bufsize", "3000k", "-g", "15"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "500000", "-flush_packets", "1",
                      "-muxrate", "10000000", "-f", "vob"]),

        MirrorProfile(
            id: "ps",
            title: "MPEG-2 / AC3 (SD 576p)",
            detail: "MPEG-PS 720×576 — 相容 2012 年起多數電視",
            mime: "video/mpeg",
            dlnaPN: "DLNA.ORG_PN=MPEG_PS_PAL;",
            opFlag: "01",
            acceptRanges: true,
            bufferBytes: 12 * 1024 * 1024,
            maxWidth: 720,
            maxHeight: 576,
            fileExtension: "mpg",
            videoArgs: ["-vf", "scale=720:576,setdar=16/9,format=yuv420p", "-r", "25",
                        "-c:v", "mpeg2video", "-b:v", "4500k", "-minrate", "4500k",
                        "-maxrate", "4500k", "-bufsize", "1600k", "-g", "15"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "500000", "-flush_packets", "1",
                      "-muxrate", "8000000", "-f", "vob"]),

        MirrorProfile(
            id: "ps-mp2",
            title: "MPEG-2 / MP2 (SD 576p)",
            detail: "同上，改用 MP2 音訊（適合不支援 AC3 的電視）",
            mime: "video/mpeg",
            dlnaPN: "DLNA.ORG_PN=MPEG_PS_PAL;",
            opFlag: "01",
            acceptRanges: true,
            bufferBytes: 12 * 1024 * 1024,
            maxWidth: 720,
            maxHeight: 576,
            fileExtension: "mpg",
            videoArgs: ["-vf", "scale=720:576,setdar=16/9,format=yuv420p", "-r", "25",
                        "-c:v", "mpeg2video", "-b:v", "4500k", "-minrate", "4500k",
                        "-maxrate", "4500k", "-bufsize", "1600k", "-g", "15"],
            audioArgs: ["-c:a", "mp2", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "500000", "-flush_packets", "1",
                      "-muxrate", "8000000", "-f", "vob"]),

        MirrorProfile(
            id: "m2ts",
            title: "M2TS / MPEG-2 (SD 576p)",
            detail: "192-byte 傳輸串流，MIME video/vnd.dlna.mpeg-tts",
            mime: "video/vnd.dlna.mpeg-tts",
            dlnaPN: "DLNA.ORG_PN=MPEG_TS_SD_EU_T;",
            opFlag: "00",
            acceptRanges: false,
            bufferBytes: 8 * 1024 * 1024,
            maxWidth: 720,
            maxHeight: 576,
            fileExtension: "m2ts",
            videoArgs: ["-vf", "scale=720:576,setdar=16/9,format=yuv420p", "-r", "25",
                        "-c:v", "mpeg2video", "-b:v", "4500k", "-maxrate", "5M",
                        "-bufsize", "1800k", "-g", "15"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "500000", "-flush_packets", "1",
                      "-mpegts_m2ts_mode", "1", "-f", "mpegts"]),

        MirrorProfile(
            id: "mkv-h264",
            title: "H.264 / MKV (HD 720p)",
            detail: "720p — 僅適合支援串流 MKV 的較新電視",
            mime: "video/x-matroska",
            dlnaPN: "",
            opFlag: "01",
            acceptRanges: true,
            bufferBytes: 8 * 1024 * 1024,
            maxWidth: 1280,
            maxHeight: 720,
            fileExtension: "mkv",
            videoArgs: ["-vf", "format=yuv420p", "-r", "25",
                        "-c:v", "libx264", "-profile:v", "high", "-level", "4.0",
                        "-preset", "ultrafast", "-tune", "zerolatency",
                        "-b:v", "3500k", "-maxrate", "4M", "-bufsize", "6M", "-g", "50"],
            audioArgs: ["-c:a", "ac3", "-b:a", "192k", "-ar", "48000", "-ac", "2"],
            muxArgs: ["-max_interleave_delta", "500000", "-flush_packets", "1",
                      "-f", "matroska"]),
    ]

    static func by(id: String) -> MirrorProfile {
        all.first { $0.id == id } ?? dlnaProfiles[0]
    }

    static func mseBy(id: String) -> MirrorProfile {
        mseProfiles.first { $0.id == id } ?? mseProfiles[0]
    }

    func ffmpegRawArguments(width: Int, height: Int, audioFIFO: String?, stretch16x9: Bool = false) -> [String] {
        var args = ["-y", "-hide_banner", "-loglevel", "warning"]
        if isMSE {
            args += ["-fflags", "nobuffer"]
        }
        if let audioFIFO {
            args += ["-thread_queue_size", "1024", "-f", "f32le", "-ar", "48000", "-ac", "2", "-i", audioFIFO]
            args += ["-thread_queue_size", "64", "-f", "rawvideo", "-pix_fmt", "nv12",
                     "-color_range", "tv", "-colorspace", "bt709",
                     "-s", "\(width)x\(height)", "-r", "\(fps)", "-i", "pipe:0"]
            args += ["-map", "1:v", "-map", "0:a"]
        } else {
            args += ["-thread_queue_size", "64", "-f", "rawvideo", "-pix_fmt", "nv12",
                     "-color_range", "tv", "-colorspace", "bt709",
                     "-s", "\(width)x\(height)", "-r", "\(fps)", "-i", "pipe:0"]
            args += ["-map", "0:v"]
        }
        var vArgs = videoArgs
        if stretch16x9, let idx = vArgs.firstIndex(of: "-vf"), idx + 1 < vArgs.count {
            let current = vArgs[idx + 1]
            if !current.contains("setdar=") {
                vArgs[idx + 1] = current + ",setdar=16/9"
            }
        }
        args += vArgs
        args += (audioFIFO != nil ? audioArgs : ["-an"])
        args += muxArgs
        args.append("pipe:1")
        return args
    }
}
