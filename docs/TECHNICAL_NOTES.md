# 技術實測筆記（2015 Samsung UA48JU6000 / Tizen 2.3）

本文件整理開發與除錯過程中透過真實硬體與封包量測驗證的所有關鍵結論。

---

## 1. 為什麼無法靠內建 DLNA 或 `webapis.avplay` 壓到 1 秒內？

- 電視內建 DLNA DMR 與官方 `webapis.avplay` 底層共用同一套 GStreamer `souphttpsrc (libsoup/2.38.1)`，存在**寫死的 ~7 MB H.264 ES 預緩衝**。
- 即使呼叫 `setBufferingParam("PLAYER_BUFFER_FOR_PLAY", "PLAYER_BUFFER_SIZE_IN_BYTE", 262144)` 回傳 `OK`，實測在 6 Mbps 仍緩衝 ~9 秒（總延遲 10.94s），在 35 Mbps 仍達 6.06s（比內建 DLNA CBR 2.1–2.9s 還慢）。
- **其他替代方案實測**：
  - `<img>` MJPEG（`multipart/x-mixed-replace`）：Tizen 2.3 WebKit 不支援（黑畫面且洩漏 TCP 連線）。
  - `WebSocket JPEG → <canvas>`：可行（1.61s），但電視單核 CPU 軟解上限僅 13–17 fps，不適合看影片。
  - **HTML5 `<video>` MSE + WebSocket fMP4**：**唯一可行突破口**，走硬體 H.264 + AAC 解碼，純時鐘測試最低可達 **`0.49s`**，實際螢幕擷取含雙軌聲音穩定約 **`0.85–0.90s`**。

---

## 2. Tizen 2.3 WebKit 538.1 MSE 實測怪癖與解法

1. **只看得懂嚴格 ES5**：不得使用 `const`、`let`、`class`、`async`、`await`、箭頭函式 `=>` 或模板字串（連註解都避免）。
2. **需要關鍵幀對齊的 `moof+mdat`（`frag_keyframe`）**：未對齊會報 `InvalidStateError (DOM Exception 11)`；無關鍵幀的純音訊片段會維持黑畫面。
3. **單一混流 `SourceBuffer`（H.264 + AAC）會靜音**：Tizen 2.3 WebKit 會悄悄丟掉混流內的 AAC 音軌；必須在前端以純 ES5 的 `splitInitSegment()` 與 `splitMediaSegment()` 拆成**兩個獨立的 `SourceBuffer`（`video/mp4` 與 `audio/mp4`）**，才能恢復正常電視聲音。
4. **必須將 `tfdt`（`baseMediaDecodeTime`）歸零**：中途連上正在跑的串流若 `tfdt > 0`，`<video>` 會卡在 `t=0.00s` 不動。
5. **禁止主動修改 `video.currentTime`**：賦值 `currentTime = end - 0.2` 會讓播放器倒退回 `t ≈ 0.4–0.8s`（延遲暴增到 6–8 秒）或永久凍結。
6. **禁止主動呼叫 `sb.remove()`**：WebKit 會過度清除超過 `currentTime` 的範圍導致停播；Tizen 2.3 會原生回收已播完的影格，僅在 `QuotaExceededError` 時重新連線即可。
7. **不支援小數 `playbackRate`（`1.06x` / `1.12x`）**：接收器內建 3.5 秒自我探測，確認為固定倍速後顯示 `1.00x(固定)` 並記住狀態，改由 **`0.75s` 門檻的 80ms 快速重連**（含 30 秒冷卻保護與 `> 2.2s` 立即同步）維持低延遲。
8. **緩衝耗盡 1fps 卡頓自動恢復**：若封包持續進來但連續約 3.2 秒播放前進過慢（`< 0.14s / 0.4s`）或緩衝 `< 0.08s`，自動執行 80ms 快速重連拉回順暢 30fps。

---

## 3. 電視 MSE 硬體解碼上限實測

| 解析度 / 幀率 | H.264 Level | 實測結果 |
|---|---|---|
| `1920×1080 @ 30fps` | Level 4.1 | ✅ **最佳甜蜜點**（穩定、清晰、含聲音、~0.9s） |
| `1920×1080 @ 60fps`（23 Mbps） | Level 4.2 | ⚠️ 可識別有畫面，但吞不動即時碼率，吃光緩衝掉回 1 fps |
| `2560×1440 @ 30fps`（2K） | Level 5.0 | ❌ 連上 1 秒內遭拒斷線重連 |
| `2940×1652 @ 30fps`（4K/3K） | Level 5.1 | ❌ 報 `MEDIA_ERR_DECODE (code=3)`（原生 DLNA 模式可播） |

---

## 4. macOS 編碼畫質、文字抖動、爆碼率與色偏修正

### VideoToolbox 量化實測（1080p 30fps）

| 設定 | 森林桌布碼率 | 高動態碼率 | 文字 PSNR | 相鄰影格跳動（抖動指標） | 備註 |
|---|---|---|---|---|---|
| 舊版 `8M` + `-g 2` | — | — | `42.32 dB` | `2.87 dB` | 明顯 I/P 呼吸閃動 |
| `25M` 限速 / `-q:v` 加 `-maxrate` | — | — | `49.20 dB` | `2.72 dB` | 仍觸發 VBV 抖動 |
| `-q:v 82 -g 2`（純固定品質） | **`70.4 Mbps`** | `45.1 Mbps` | `56.08 dB` | `0.52 dB` | 高細節畫面塞爆電視 Wi-Fi，掉到 ~1.02s/幀 |
| **`-q:v 72 -g 6`（最終預設）** | **`16.1 Mbps`** | `28.5 Mbps` | **`51.50 dB`** | **`1.26 dB`** | 碼率降 4.4×、JS 負荷降 3×、清晰無抖動 |

> **關鍵原則**：在 `h264_videotoolbox` 上使用純固定品質 `-q:v` 時，**絕不可同時加 `-b:v` / `-maxrate` / `-bufsize`**，否則會退回 VBV 產生文字閃動。

### 色彩準確度修正（Display P3 + BT.601 → sRGB + BT.709）
- 從即時串流取樣 macOS 視窗紅／綠燈：原本未設定 `colorSpaceName` / `colorMatrix` 時，紅色從 `(255,95,87)` 偏成 `(221,112,115)`、綠色從 `(40,200,64)` 偏成 `(100,169,69)`，且夕陽橘紅偏粉。
- 在 `ScreenCapturer.swift` 指定 `config.colorSpaceName = CGColorSpace.sRGB`、`config.colorMatrix = kCVImageBufferYCbCrMatrix_ITU_R_709_2`，並同步在 `ffmpeg` 輸入/輸出加上 `-color_range tv -colorspace bt709`。
- 另確認黑字旁不自然的白邊來自 Samsung 電視預設 **「清晰度（Sharpness）= 50」** 的過度邊緣銳化，調為 `0` 後即完全消除。

---

## 5. Android（Galaxy S24）串流問題與修正

1. **巨型 I 幀峰值（318 KB/幀）**：原本 `KEY_I_FRAME_INTERVAL = 1`（整數 1 秒）搭配每 6 幀強制 `REQUEST_SYNC_FRAME`，使高通硬體編碼器誤判關鍵幀頻率；MSE 改用浮點數 **`KEY_I_FRAME_INTERVAL = gopFrames / 30.0f`（`0.2f`）** 後，I 幀明顯縮小。
2. **VBR 動態暴衝（41.8 Mbps）造成緩衝震盪（`0.0x s ↔ 1.9x s`）**：實測 `16M VBR` 在動態時連續 200ms 封包暴衝至 `890 KB → 1,045 KB（41.8 Mbps）→ 716 KB`；改用 **`16M CBR`** 搭配 `0.2s` 關鍵幀後將尖峰平滑壓回 16 Mbps 附近。
3. **`localWifiIp()` 抓到行動網路 IP**：原本讀到 `10.17.150.244`（`rmnet`）；已修正為優先取用 `wlan*`（排除 `p2p`、`rmnet`、`ccmni`、`tun` 等介面）。
4. **常亮與 Wi-Fi 省電鎖**：投影時取得 `SCREEN_DIM_WAKE_LOCK` 與 `WIFI_MODE_FULL_LOW_LATENCY`，防止切到其他 App 後息屏鎖屏或 Wi-Fi 降速。

---

## 6. 全自動免填 IP 探索協定（`/mc-ping`）

- Mac 與 S24 在 `:8790` 同時提供 HTTP JSON 端點 `GET /mc-ping`（附帶 `Access-Control-Allow-Origin: *`），回傳：
  ```json
  {"ok": true, "name": "Mac 電腦", "res": "1080p"}
  ```
- 電視接收器啟動時先平行探測已記住的 IP（650ms），未命中則以每批 20 個並行掃描 `/24` 子網段（期間每 4 批穿插重測已知 IP），任一端點回應即自動記憶並連入 `/ws-fmp4-av`；斷線重試 1 次失敗即自動回到搜尋畫面，實現跨裝置自動切換。
