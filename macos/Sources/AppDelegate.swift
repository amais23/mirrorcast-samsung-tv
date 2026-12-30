//
//  AppDelegate.swift — menu bar UI for MirrorCast.
//
//  MirrorCast for macOS · https://github.com/greensteindesign/mirrorcast-macos
//  Powered by Greenstein.Design (https://greenstein.design)
//  by Rene Grebenstein (https://renegrebenstein.de)
//

import AppKit
import CoreGraphics

let kAppName = "MirrorCast"
let kAppVersion = "2.1.2"
let kSiteAgency = "https://greenstein.design"
let kSiteAuthor = "https://renegrebenstein.de"
let kRepo = "https://github.com/greensteindesign/mirrorcast-macos"

final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate {

    private var statusItem: NSStatusItem!
    private let engine = MirrorEngine()

    private var devices: [DLNADevice] = []
    private var selectedDevice: DLNADevice?
    private var transportMode: TransportMode = TransportMode.by(id: UserDefaults.standard.string(forKey: "transportMode") ?? TransportMode.mseReceiver.rawValue)
    private var mseProfile: MirrorProfile = MirrorProfile.mseBy(id: UserDefaults.standard.string(forKey: "mseProfile") ?? MirrorProfile.mseProfiles[0].id)
    private var profile: MirrorProfile = MirrorProfile.by(id: UserDefaults.standard.string(forKey: "profile") ?? "m2ts-h264-1080p-ul")
    private var latency: LatencyMode = LatencyMode.by(id: UserDefaults.standard.string(forKey: "latencyMode") ?? LatencyMode.ultraLow.rawValue)
    private var aspectMode: AspectMode = AspectMode.by(id: UserDefaults.standard.string(forKey: "aspectMode") ?? AspectMode.fit.rawValue)
    private var captureAudio = UserDefaults.standard.object(forKey: "captureAudio") as? Bool ?? true
    private var autoStartMSE = UserDefaults.standard.object(forKey: "autoStartMSE") as? Bool ?? true
    private var preventSleep = UserDefaults.standard.object(forKey: "preventSleep") as? Bool ?? true
    private var statusText = "就緒"
    private var scanning = false
    private var lastScan = Date.distantPast

    private var activeProfile: MirrorProfile {
        transportMode == .mseReceiver ? mseProfile : profile
    }

    /// Keeps the device list current: every time the menu opens we re-scan the
    /// network in the background (throttled), so newly switched-on TVs appear
    /// without the user having to do anything.
    func menuWillOpen(_ menu: NSMenu) {
        if !scanning && Date().timeIntervalSince(lastScan) > 12 { rescan() }
    }

    // MARK: - Lifecycle

    func applicationDidFinishLaunching(_ notification: Notification) {
        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        statusItem.button?.image = Self.menuBarIcon(active: false)
        statusItem.button?.toolTip = "\(kAppName) \(kAppVersion)"

        engine.onState = { [weak self] state in self?.apply(state) }
        engine.onLog = { _ in }

        rebuildMenu()

        if ProcessInfo.processInfo.environment["MIRRORCAST_SELFTEST"] == "1" {
            CGRequestScreenCaptureAccess()
            engine.startSelfTest(profile: profile, captureAudio: captureAudio)
            return
        }
        if transportMode == .mseReceiver && autoStartMSE && MirrorEngine.findFFmpeg() != nil && CGPreflightScreenCaptureAccess() {
            engine.startMSE(profile: mseProfile, captureAudio: captureAudio, aspect: aspectMode, preventSleep: preventSleep)
        }
        rescan()

        if let saved = UserDefaults.standard.string(forKey: "deviceUUID"), !saved.isEmpty {
            statusText = "正在搜尋上次使用的電視…"
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        engine.stop()
    }

    // MARK: - State

    private func apply(_ state: MirrorState) {
        switch state {
        case .idle:
            statusText = "就緒"
            statusItem.button?.image = Self.menuBarIcon(active: false)
        case .preparing(let info):
            statusText = info
            statusItem.button?.image = Self.menuBarIcon(active: false)
        case .mirroring(let name):
            statusText = "正在投影至 \(name)"
            statusItem.button?.image = Self.menuBarIcon(active: true)
        case .failed(let message):
            statusText = "發生錯誤"
            statusItem.button?.image = Self.menuBarIcon(active: false)
            alert(title: "投影失敗", message: message, style: .warning)
        }
        rebuildMenu()
    }

    // MARK: - Menu

    private func rebuildMenu() {
        let menu = NSMenu()
        menu.autoenablesItems = false

        let status = NSMenuItem(title: statusText, action: nil, keyEquivalent: "")
        status.isEnabled = false
        menu.addItem(status)
        menu.addItem(.separator())

        let toggle = NSMenuItem(title: engine.isRunning ? "停止投影" : "開始投影",
                                action: #selector(toggleMirroring), keyEquivalent: "m")
        toggle.target = self
        toggle.isEnabled = engine.isRunning || transportMode == .mseReceiver || selectedDevice != nil
        menu.addItem(toggle)

        if transportMode == .mseReceiver {
            let addrItem = NSMenuItem(title: "接收器位址：\(MirrorEngine.localLanAddress()):\(MirrorEngine.streamPort)", action: nil, keyEquivalent: "")
            addrItem.isEnabled = false
            menu.addItem(addrItem)
        }
        menu.addItem(.separator())

        // Transport mode
        let modeItem = NSMenuItem(title: "傳輸模式", action: nil, keyEquivalent: "")
        let modeMenu = NSMenu()
        for mode in TransportMode.allCases {
            let item = NSMenuItem(title: mode.title, action: #selector(selectTransportMode(_:)), keyEquivalent: "")
            item.target = self
            item.representedObject = mode.rawValue
            item.state = (mode == transportMode) ? .on : .off
            modeMenu.addItem(item)
        }
        modeItem.submenu = modeMenu
        menu.addItem(modeItem)

        let autoStartItem = NSMenuItem(title: "開啟 App 時自動開始投影（超低延遲）", action: #selector(toggleAutoStart), keyEquivalent: "")
        autoStartItem.target = self
        autoStartItem.state = autoStartMSE ? .on : .off
        menu.addItem(autoStartItem)

        let preventSleepItem = NSMenuItem(title: "投影時阻止 Mac 螢幕休眠", action: #selector(togglePreventSleep), keyEquivalent: "")
        preventSleepItem.target = self
        preventSleepItem.state = preventSleep ? .on : .off
        menu.addItem(preventSleepItem)

        // Devices (DLNA mode)
        let deviceItem = NSMenuItem(title: "電視（DLNA）", action: nil, keyEquivalent: "")
        let deviceMenu = NSMenu()
        if scanning && devices.isEmpty {
            let searching = NSMenuItem(title: "搜尋中…", action: nil, keyEquivalent: "")
            searching.isEnabled = false
            deviceMenu.addItem(searching)
        } else if devices.isEmpty {
            let none = NSMenuItem(title: "找不到裝置", action: nil, keyEquivalent: "")
            none.isEnabled = false
            deviceMenu.addItem(none)
        }
        for device in devices {
            let item = NSMenuItem(title: "\(device.name) — \(device.ip)",
                                  action: #selector(selectDevice(_:)), keyEquivalent: "")
            item.target = self
            item.representedObject = device.uuid
            item.state = (device.uuid == selectedDevice?.uuid) ? .on : .off
            deviceMenu.addItem(item)
        }
        deviceMenu.addItem(.separator())
        let rescanItem = NSMenuItem(title: "重新搜尋", action: #selector(rescanAction), keyEquivalent: "r")
        rescanItem.target = self
        deviceMenu.addItem(rescanItem)
        deviceItem.submenu = deviceMenu
        menu.addItem(deviceItem)

        // Quality
        let qualityItem = NSMenuItem(title: "畫質 / 格式", action: nil, keyEquivalent: "")
        let qualityMenu = NSMenu()
        let list = (transportMode == .mseReceiver) ? MirrorProfile.mseProfiles : MirrorProfile.dlnaProfiles
        for p in list {
            let item = NSMenuItem(title: p.title, action: #selector(selectProfile(_:)), keyEquivalent: "")
            item.target = self
            item.representedObject = p.id
            item.state = (p.id == activeProfile.id) ? .on : .off
            item.toolTip = p.detail
            qualityMenu.addItem(item)
        }
        qualityItem.submenu = qualityMenu
        menu.addItem(qualityItem)

        // Latency (DLNA mode only)
        if transportMode == .dlna {
            let latencyItem = NSMenuItem(title: "延遲模式", action: nil, keyEquivalent: "")
            let latencyMenu = NSMenu()
            for mode in LatencyMode.allCases {
                let item = NSMenuItem(title: mode.title, action: #selector(selectLatency(_:)), keyEquivalent: "")
                item.target = self
                item.representedObject = mode.rawValue
                item.state = (mode == latency) ? .on : .off
                latencyMenu.addItem(item)
            }
            latencyItem.submenu = latencyMenu
            menu.addItem(latencyItem)
        }

        // Aspect ratio
        let aspectItem = NSMenuItem(title: "畫面比例", action: nil, keyEquivalent: "")
        let aspectMenu = NSMenu()
        for mode in AspectMode.allCases {
            let item = NSMenuItem(title: mode.title, action: #selector(selectAspect(_:)), keyEquivalent: "")
            item.target = self
            item.representedObject = mode.rawValue
            item.state = (mode == aspectMode) ? .on : .off
            aspectMenu.addItem(item)
        }
        aspectItem.submenu = aspectMenu
        menu.addItem(aspectItem)

        // Sound
        let soundItem = NSMenuItem(title: "聲音", action: nil, keyEquivalent: "")
        let soundMenu = NSMenu()
        let enable = NSMenuItem(title: "一併傳送聲音", action: #selector(toggleAudio), keyEquivalent: "")
        enable.target = self
        enable.state = captureAudio ? .on : .off
        soundMenu.addItem(enable)
        let statusLine = NSMenuItem(title: "原生系統音訊（ScreenCaptureKit，免 BlackHole）✓",
                                    action: nil, keyEquivalent: "")
        statusLine.isEnabled = false
        soundMenu.addItem(statusLine)
        soundMenu.addItem(.separator())
        let howto = NSMenuItem(title: "音訊設定教學…", action: #selector(showAudioHelp), keyEquivalent: "")
        howto.target = self
        soundMenu.addItem(howto)
        let soundPrefs = NSMenuItem(title: "開啟聲音設定", action: #selector(openSoundSettings), keyEquivalent: "")
        soundPrefs.target = self
        soundMenu.addItem(soundPrefs)
        soundItem.submenu = soundMenu
        menu.addItem(soundItem)

        menu.addItem(.separator())

        if MirrorEngine.findFFmpeg() == nil {
            let missing = NSMenuItem(title: "⚠︎ 安裝 ffmpeg…", action: #selector(showFFmpegHelp), keyEquivalent: "")
            missing.target = self
            menu.addItem(missing)
        }
        let help = NSMenuItem(title: "說明與排解", action: #selector(openRepo), keyEquivalent: "")
        help.target = self
        menu.addItem(help)
        let about = NSMenuItem(title: "關於 \(kAppName)", action: #selector(showAbout), keyEquivalent: "")
        about.target = self
        menu.addItem(about)

        menu.addItem(.separator())
        let quit = NSMenuItem(title: "結束 \(kAppName)", action: #selector(quit), keyEquivalent: "q")
        quit.target = self
        menu.addItem(quit)

        menu.delegate = self
        statusItem.menu = menu
    }

    // MARK: - Actions

    @objc private func toggleMirroring() {
        if engine.isRunning {
            engine.stop()
            return
        }
        guard MirrorEngine.findFFmpeg() != nil else { showFFmpegHelp(); return }
        if transportMode == .mseReceiver {
            CGRequestScreenCaptureAccess()
            engine.startMSE(profile: mseProfile, captureAudio: captureAudio, aspect: aspectMode, preventSleep: preventSleep)
            return
        }
        guard let device = selectedDevice else {
            alert(title: "尚未選擇電視",
                  message: "請先在「電視（DLNA）」選單中選擇裝置，並確認電視已開機且與 Mac 連上同一個 Wi-Fi。",
                  style: .informational)
            return
        }
        CGRequestScreenCaptureAccess()
        engine.start(device: device, profile: profile, captureAudio: captureAudio, latency: latency, aspect: aspectMode, preventSleep: preventSleep)
    }

    private func restartIfRunning() {
        guard engine.isRunning else { return }
        engine.stop()
        if transportMode == .mseReceiver {
            engine.startMSE(profile: mseProfile, captureAudio: captureAudio, aspect: aspectMode, preventSleep: preventSleep)
        } else if let device = selectedDevice {
            engine.start(device: device, profile: profile, captureAudio: captureAudio, latency: latency, aspect: aspectMode, preventSleep: preventSleep)
        }
    }

    @objc private func selectTransportMode(_ sender: NSMenuItem) {
        guard let id = sender.representedObject as? String else { return }
        transportMode = TransportMode.by(id: id)
        UserDefaults.standard.set(transportMode.rawValue, forKey: "transportMode")
        rebuildMenu()
        restartIfRunning()
    }

    @objc private func selectDevice(_ sender: NSMenuItem) {
        guard let uuid = sender.representedObject as? String,
              let device = devices.first(where: { $0.uuid == uuid }) else { return }
        selectedDevice = device
        UserDefaults.standard.set(uuid, forKey: "deviceUUID")
        rebuildMenu()
    }

    @objc private func selectProfile(_ sender: NSMenuItem) {
        guard let id = sender.representedObject as? String else { return }
        if transportMode == .mseReceiver {
            mseProfile = MirrorProfile.mseBy(id: id)
            UserDefaults.standard.set(mseProfile.id, forKey: "mseProfile")
        } else {
            profile = MirrorProfile.by(id: id)
            UserDefaults.standard.set(profile.id, forKey: "profile")
        }
        rebuildMenu()
        restartIfRunning()
    }

    @objc private func selectLatency(_ sender: NSMenuItem) {
        guard let id = sender.representedObject as? String else { return }
        latency = LatencyMode.by(id: id)
        UserDefaults.standard.set(latency.rawValue, forKey: "latencyMode")
        rebuildMenu()
        restartIfRunning()
    }

    @objc private func selectAspect(_ sender: NSMenuItem) {
        guard let id = sender.representedObject as? String else { return }
        aspectMode = AspectMode.by(id: id)
        UserDefaults.standard.set(aspectMode.rawValue, forKey: "aspectMode")
        rebuildMenu()
        restartIfRunning()
    }

    @objc private func toggleAutoStart() {
        autoStartMSE.toggle()
        UserDefaults.standard.set(autoStartMSE, forKey: "autoStartMSE")
        rebuildMenu()
    }

    @objc private func togglePreventSleep() {
        preventSleep.toggle()
        UserDefaults.standard.set(preventSleep, forKey: "preventSleep")
        engine.updatePreventSleep(preventSleep)
        rebuildMenu()
    }

    @objc private func toggleAudio() {
        captureAudio.toggle()
        UserDefaults.standard.set(captureAudio, forKey: "captureAudio")
        if captureAudio && !MirrorEngine.hasLoopbackAudio { showAudioHelp() }
        rebuildMenu()
    }

    @objc private func rescanAction() { rescan() }

    private func rescan() {
        scanning = true
        lastScan = Date()
        rebuildMenu()
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let found = SSDP.discover(timeout: 4).map { SSDP.describe($0) }
                .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
            DispatchQueue.main.async {
                guard let self else { return }
                self.scanning = false
                self.devices = found
                let saved = UserDefaults.standard.string(forKey: "deviceUUID")
                if let keep = found.first(where: { $0.uuid == saved }) {
                    self.selectedDevice = keep
                } else if self.selectedDevice == nil, found.count == 1 {
                    self.selectedDevice = found[0]
                    UserDefaults.standard.set(found[0].uuid, forKey: "deviceUUID")
                }
                if !self.engine.isRunning {
                    self.statusText = found.isEmpty ? "找不到電視" : "就緒"
                }
                self.rebuildMenu()
                // Optional autostart (used for testing and unattended setups):
                //   MIRRORCAST_AUTOSTART=1 open -a MirrorCast
                if ProcessInfo.processInfo.environment["MIRRORCAST_AUTOSTART"] == "1",
                   !self.engine.isRunning, self.selectedDevice != nil {
                    self.toggleMirroring()
                }
            }
        }
    }

    @objc private func showAudioHelp() {
        let a = NSAlert()
        a.messageText = "系統聲音投影說明"
        a.informativeText = """
        此版本已升級使用 macOS 原生的 ScreenCaptureKit 擷取系統聲音，不需要切換輸出裝置到 BlackHole，也不需要額外設定麥克風權限。

        只要在「系統設定 › 隱私權與安全性 › 螢幕與系統錄音」允許 MirrorCast，並勾選「一併傳送聲音」，即可把畫面與聲音同步傳送到電視。

        提示：投影時如果想讓 Mac 本機安靜，直接把 Mac 音量調到最小或靜音即可（不影響電視端音量）。
        """
        a.addButton(withTitle: "關閉")
        a.runModal()
    }

    @objc private func showFFmpegHelp() {
        let a = NSAlert()
        a.messageText = "需要安裝 ffmpeg"
        a.informativeText = """
        MirrorCast 使用 ffmpeg 進行螢幕編碼（因授權因素未內建）。

        在終端機執行：
            brew install ffmpeg

        安裝完成後請重新啟動 MirrorCast。
        """
        a.addButton(withTitle: "開啟 ffmpeg.org")
        a.addButton(withTitle: "關閉")
        if a.runModal() == .alertFirstButtonReturn {
            NSWorkspace.shared.open(URL(string: "https://ffmpeg.org/download.html")!)
        }
    }

    @objc private func openSoundSettings() {
        NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.sound")!)
    }

    @objc private func openRepo() { NSWorkspace.shared.open(URL(string: kRepo)!) }

    @objc private func showAbout() {
        let a = NSAlert()
        a.messageText = "\(kAppName) \(kAppVersion)"
        a.informativeText = """
        免費的 macOS 對 DLNA 電視無線投影工具 — 無需 AirPlay、Chromecast 或額外硬體。

        Powered by Greenstein.Design
        by Rene Grebenstein

        授權：PolyForm Noncommercial 1.0.0
        搭配外部 ffmpeg 與選用的 BlackHole 使用。
        """
        a.addButton(withTitle: "greenstein.design")
        a.addButton(withTitle: "renegrebenstein.de")
        a.addButton(withTitle: "GitHub")
        a.addButton(withTitle: "關閉")
        switch a.runModal() {
        case .alertFirstButtonReturn: NSWorkspace.shared.open(URL(string: kSiteAgency)!)
        case .alertSecondButtonReturn: NSWorkspace.shared.open(URL(string: kSiteAuthor)!)
        case .alertThirdButtonReturn: NSWorkspace.shared.open(URL(string: kRepo)!)
        default: break
        }
    }

    @objc private func quit() { NSApp.terminate(nil) }

    private func alert(title: String, message: String, style: NSAlert.Style) {
        let a = NSAlert()
        a.messageText = title
        a.informativeText = message
        a.alertStyle = style
        a.addButton(withTitle: "好")
        a.runModal()
    }

    // MARK: - Menu bar icon (drawn in code, template style)

    private static func menuBarIcon(active: Bool) -> NSImage {
        let size = NSSize(width: 18, height: 16)
        let image = NSImage(size: size, flipped: false) { _ in
            let body = NSBezierPath(roundedRect: NSRect(x: 0.5, y: 3.5, width: 17, height: 11),
                                    xRadius: 2, yRadius: 2)
            body.lineWidth = 1.4
            NSColor.black.setStroke()
            body.stroke()
            // stand
            let stand = NSBezierPath()
            stand.move(to: NSPoint(x: 6, y: 2)); stand.line(to: NSPoint(x: 12, y: 2))
            stand.lineWidth = 1.4
            stand.stroke()
            if active {
                NSBezierPath(roundedRect: NSRect(x: 3, y: 6, width: 12, height: 6),
                             xRadius: 1, yRadius: 1).fill()
            } else {
                let play = NSBezierPath()
                play.move(to: NSPoint(x: 7.5, y: 6)); play.line(to: NSPoint(x: 12, y: 9))
                play.line(to: NSPoint(x: 7.5, y: 12)); play.close()
                play.lineWidth = 1.3
                play.stroke()
            }
            return true
        }
        image.isTemplate = true
        return image
    }
}
