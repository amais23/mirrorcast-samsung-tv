# MirrorCast for Samsung Tizen 2.3 TV

[English](README.md) | **繁體中文**

針對 **2015 Samsung 4K 智慧電視（UA48JU6000 / Tizen 2.3）** 打造的低延遲無線螢幕投影完整方案，支援從 **macOS（Apple Silicon / Intel）** 與 **Android（Galaxy S24）** 雙平台一鍵投影，並具備 **全自動搜尋連線（免填 IP、免選來源）** 與 **免開電視 App 的 DLNA 備援模式**。

> [!NOTE]
> 如果你的 Samsung 電視內建的 **Smart View / Miracast / AirPlay** 可以正常穩定連線，直接用原廠功能通常是更好、更簡單的方案（延遲更低、也不用側載 App）。本專案主要是為了解決如 2015 `UA48JU6000` 這類老電視 Smart View / Wi-Fi Direct 搜尋失敗或不穩定，以及 macOS 無法使用 AirPlay 的情境。

---

## 架構總覽

```text
┌──────────────────────────────┐        ┌─────────────────────────────────────────┐
│ Mac (MirrorCast.app v2.1.2)  │        │  2015 Samsung UA48JU6000 (Tizen 2.3)    │
│ ScreenCaptureKit (sRGB/709)  │        │                                         │
│ VideoToolbox H.264 + AAC     ├─ WS ──▶│  MirrorCast 接收器 v2.1.3 (.wgt)         │
│ /mc-ping + :8790/ws-fmp4-av  │ ~0.9s  │  純 ES5 ISO BMFF 雙軌拆流 + 雙 SB MSE    │
└──────────────────────────────┘        │  自動搜尋 / 0.75s 同步 / 卡頓自動恢復     │
                                        └─────────────────────────────────────────┘
┌──────────────────────────────┐                        ▲
│ Galaxy S24 (APK v2.1.3)      │                        │
│ MediaProjection + GL 16:9    ├─ WS ───────────────────┘
│ MediaCodec 16M CBR + AAC     │ ~0.9s  (亦可切換 DLNA HTTP M2TS 25M/35M CBR)
│ /mc-ping + :8790/ws-fmp4-av  │        (免開電視 App，約 2.5–3s，支援 4K/3K)
└──────────────────────────────┘
```

---

## 版本與特色

| 模組 | 版本 | 目錄 | 核心特色 |
|---|---|---|---|
| **macOS 發射端** | `v2.1.2` | [`macos/`](macos/) | `ScreenCaptureKit` 原生系統畫面與聲音、`sRGB + BT.709` 色彩校正、`h264_videotoolbox -q:v 72 -g 6` 固定品質無文字抖動、開啟自動開始投影、阻止螢幕休眠、保留 DLNA 4K/3K 模式 |
| **Android 發射端（Galaxy S24）** | `v2.1.3` | [`android/`](android/) | `MediaProjection` + OpenGL 16:9 裁切、內部聲音 AAC 48kHz、`16M CBR` + `KEY_I_FRAME_INTERVAL=0.2f` 穩流防暴衝、`BT.709 / Limited Range / SDR`、Wi-Fi IP 精準偵測、`SCREEN_DIM_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY` |
| **Tizen 2.3 電視接收端** | `v2.1.3` | [`tizen/`](tizen/) | 嚴格 ES5 ISO BMFF 雙軌拆流（獨立 H.264 / AAC `SourceBuffer`，解決 Tizen 2.3 混流靜音）、`tfdt` 歸零、開機自動搜尋區網免填 IP、自動偵測變速追趕、`0.75s` 門檻 80ms 快速同步、緩衝耗盡 1fps 自動恢復 |

---

## 日常使用方式（全自動免填 IP）

1. **電視**：打開 **MirrorCast 接收器**（自動進入搜尋待命畫面；按 **OK** 可切手動選單，投影中按 **右鍵** 可隨時手動同步即時，按 **OK / 0** 顯示或隱藏左上角 HUD）。
2. **Mac**：打開 **MirrorCast**（首次需點選單列「開始投影」並允許螢幕錄製權限；之後重開 App 會**零點擊自動開始**，電視 1 秒內自動接上）。
3. **Galaxy S24**：打開 **MirrorCast**，自動彈出授權後按 **「立即開始」**，電視 1–2 秒內自動接上。
4. **切換裝置**：停止目前發射端、啟動另一台，電視會在 1–2 秒內自動切換過去。

### 實測最佳化建議
- **消除黑字白色描邊**：在 Samsung 電視開啟 **MENU → 影像 → 清晰度（Sharpness）調成 `0`**，並關閉「數位雜訊濾波 / MPEG 雜訊濾波」。
- **省電投影**：Mac 投影時可直接把筆電螢幕亮度按到 **0（熄滅背光）**；S24 會自動微暗螢幕並防止休眠鎖屏；電視畫面仍維持 100% 滿亮度。
- **需要 2K / 4K 原生解析度時**：請改用 **📺 電視內建 DLNA 模式（~2.5–3s）**（2015 Tizen 2.3 網頁 MSE 硬體上限為 `1080p 30fps`，DLNA 原生播放器可解到 4K/3K）。

---

## 編譯方式

預先打包好的安裝檔可至本 Repo 的 **GitHub Releases (`v2.1.3`)** 直接下載：
- `MirrorCast-2.1.2.dmg`（macOS Universal Binary：`arm64` + `x86_64`，需安裝 Homebrew `ffmpeg`）
- `MirrorCast-S24.apk`（Android 10+ / API 29+）
- `MirrorCastReceiver.wgt`（使用 Apps2Samsung 安裝至開啟 Developer Mode 的 Samsung Tizen 2.3 電視）

自行編譯：

```bash
# macOS (Swift + Universal Binary)
cd macos && ./build.sh

# Android (需 Android SDK 34 + OpenJDK 17，免 Gradle / Android Studio)
cd android && ./build.sh

# Tizen 2.3 電視接收器 (需 node 檢查嚴格 ES5)
cd tizen && chmod +x build.sh && ./build.sh
```

---

## 技術紀錄

完整的實測踩坑紀錄、Tizen 2.3 WebKit MSE 限制、色彩與碼率量化數據請見：
👉 [`docs/TECHNICAL_NOTES.md`](docs/TECHNICAL_NOTES.md)

---

## 授權與致謝

- `android/`、`tizen/`、`docs/` 與根目錄檔案採用 **MIT License**（詳見 [`LICENSE.md`](LICENSE.md)）。
- `macos/` 基於開源專案 [`greensteindesign/mirrorcast-macos`](https://github.com/greensteindesign/mirrorcast-macos) 修改，維持原授權 **PolyForm Noncommercial License 1.0.0**（詳見 [`macos/LICENSE.md`](macos/LICENSE.md)）。
- **免責聲明**：本專案為獨立非官方開源作品，與 Samsung Electronics、Apple 或 Google 無任何關聯、背書或贊助關係。*Samsung*、*Tizen*、*Smart View* 與 *Galaxy* 為三星電子商標；*macOS* 與 *AirPlay* 為 Apple Inc. 商標；*Android* 為 Google LLC 商標。
