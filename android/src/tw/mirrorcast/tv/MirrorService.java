package tw.mirrorcast.tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Surface;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MirrorService extends Service {
    public static final String ACTION_START = "tw.mirrorcast.tv.START";
    public static final String ACTION_STOP = "tw.mirrorcast.tv.STOP";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String EXTRA_TV_IP = "tvIp";
    public static final String EXTRA_WIDTH = "width";
    public static final String EXTRA_HEIGHT = "height";
    public static final String EXTRA_BITRATE = "bitrate";
    public static final String EXTRA_GOP_FRAMES = "gopFrames";
    public static final String EXTRA_AUDIO = "audio";
    public static final String EXTRA_KEEP_AWAKE = "keepAwake";
    public static final String EXTRA_ASPECT = "aspect";

    public static final int MODE_MSE = 0;
    public static final int MODE_DLNA = 1;

    public static final int STREAM_PORT = 8790;
    private static final String CHANNEL_ID = "mirrorcast_channel";
    private static final int NOTIF_ID = 1001;

    public interface StatusListener {
        void onStatus(String status, boolean running);
        void onLog(String line);
    }

    private static volatile StatusListener listener;
    private static volatile boolean isRunning = false;
    private static volatile String lastStatus = "就緒";

    public static void setListener(StatusListener l) {
        listener = l;
        if (l != null) l.onStatus(lastStatus, isRunning);
    }

    public static boolean isRunning() {
        return isRunning;
    }

    private static void emitStatus(String s, boolean running) {
        lastStatus = s;
        isRunning = running;
        StatusListener l = listener;
        if (l != null) l.onStatus(s, running);
    }

    private static void emitLog(String s) {
        StatusListener l = listener;
        if (l != null) l.onLog(s);
    }

    private static boolean isExcludedInterface(String name) {
        if (name == null) return true;
        String n = name.toLowerCase();
        return n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp")
                || n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("dummy")
                || n.startsWith("v4-") || n.startsWith("clat");
    }

    public static String localWifiIp() {
        try {
            // Pass 1: explicit Wi-Fi interface (wlan*, excluding p2p*)
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            String pass2Ip = null;
            String pass4Ip = null;
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() != null ? nif.getName().toLowerCase() : "";
                boolean excluded = isExcludedInterface(name);
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.startsWith("169.254.") || ip.equals("127.0.0.1") || ip.equals("0.0.0.0")) continue;
                    if (name.startsWith("wlan") && !name.contains("p2p")) {
                        return ip;
                    }
                    if (!excluded && (ip.startsWith("192.168.") || ip.startsWith("172.")) && pass2Ip == null) {
                        pass2Ip = ip;
                    }
                    if (!excluded && pass4Ip == null) {
                        pass4Ip = ip;
                    }
                }
            }
            if (pass2Ip != null) return pass2Ip;
            // Pass 3: routed LAN address towards TV
            String routed = DlnaClient.localIpTowards("192.168.0.50");
            if (routed != null && !routed.isEmpty() && !routed.equals("127.0.0.1") && !routed.equals("0.0.0.0")) {
                return routed;
            }
            if (pass4Ip != null) return pass4Ip;
        } catch (Exception ignored) { }
        return "未知 IP";
    }

    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaCodec videoCodec;
    private MediaCodec audioCodec;
    private AudioRecord audioRecord;
    private Surface inputSurface;
    private GlCropRenderer glRenderer;
    private StreamServer server;
    private M2tsMuxer m2tsMuxer;
    private Fmp4Muxer fmp4Muxer;
    private DlnaClient.Device tvDevice;
    private Thread workerThread;
    private Thread glThread;
    private Thread videoDrainThread;
    private Thread audioPumpThread;
    private Thread audioDrainThread;
    private Thread watchdogThread;
    private PowerManager.WakeLock screenWakeLock;
    private WifiManager.WifiLock wifiLock;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopMirroring();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(intent.getAction())) {
            if (isRunning) stopMirroring();
            startForegroundNotif("準備投影中…");
            final int mode = intent.getIntExtra(EXTRA_MODE, MODE_MSE);
            final int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            final Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            final String tvIp = intent.getStringExtra(EXTRA_TV_IP);
            final int width = intent.getIntExtra(EXTRA_WIDTH, 1920);
            final int height = intent.getIntExtra(EXTRA_HEIGHT, 1080);
            final int bitrate = intent.getIntExtra(EXTRA_BITRATE, mode == MODE_MSE ? 16_000_000 : 25_000_000);
            final int gopFrames = Math.max(2, intent.getIntExtra(EXTRA_GOP_FRAMES, 6));
            final boolean audio = intent.getBooleanExtra(EXTRA_AUDIO, true);
            final boolean keepAwake = intent.getBooleanExtra(EXTRA_KEEP_AWAKE, true);
            final int aspect = intent.getIntExtra(EXTRA_ASPECT, GlCropRenderer.ASPECT_CROP_LANDSCAPE_16_9);

            stopping.set(false);
            emitStatus(mode == MODE_MSE ? "啟動超低延遲伺服器…" : "正在連線電視…", true);
            workerThread = new Thread(
                    () -> runPipeline(mode, resultCode, resultData, tvIp, width, height, bitrate, gopFrames, audio, keepAwake, aspect),
                    "MirrorCast-Main"
            );
            workerThread.start();
        }
        return START_NOT_STICKY;
    }

    private void runPipeline(int mode, int resultCode, Intent resultData, String tvIp,
                             int width, int height, int bitrate, int gopFrames, boolean captureAudio, boolean keepAwake, int aspectMode) {
        try {
            final boolean isMse = (mode == MODE_MSE);

            if (!isMse) {
                emitLog("正在查詢電視 " + tvIp + " …");
                tvDevice = DlnaClient.describeFromIp(tvIp);
                emitLog("已找到電視：" + tvDevice.name);
            }

            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(resultCode, resultData);
            if (projection == null) {
                throw new Exception("無法取得螢幕擷取授權");
            }
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    if (!stopping.get()) {
                        emitLog("螢幕擷取已被系統停止");
                        stopMirroring();
                        stopSelf();
                    }
                }
            }, new Handler(Looper.getMainLooper()));

            server = new StreamServer(STREAM_PORT, MirrorService::emitLog);
            server.start();
            acquireLocks(keepAwake);

            // Optional internal audio capture (Android 10+).
            boolean audioStarted = false;
            if (captureAudio) {
                try {
                    startAudioCapture(projection);
                    audioStarted = true;
                    emitLog("已啟用手機內部聲音擷取（AAC 48kHz）");
                } catch (Exception e) {
                    emitLog("音訊擷取失敗，改為純畫面投影：" + e.getMessage());
                }
            }

            final boolean[] nextIsKey = new boolean[]{false};
            final ByteArrayOutputStream frameOut = new ByteArrayOutputStream(262144);
            OutputStream muxOut = new OutputStream() {
                @Override public void write(int b) { frameOut.write(b); }
                @Override public void write(byte[] b, int off, int len) { frameOut.write(b, off, len); }
                @Override public void flush() {
                    if (frameOut.size() > 0) {
                        server.push(frameOut.toByteArray(), nextIsKey[0]);
                        frameOut.reset();
                        nextIsKey[0] = false;
                    }
                }
            };

            if (isMse) {
                String resLabel = width >= 1920 ? "1080p" : "720p";
                String mime = audioStarted
                        ? "video/mp4; codecs=\\\"avc1.4D4029, mp4a.40.2\\\""
                        : "video/mp4; codecs=\\\"avc1.4D4029\\\"";
                server.setWsHello("{\"type\":\"hello\",\"name\":\"Galaxy S24\",\"res\":\"" + resLabel
                        + "\",\"mime\":\"" + mime + "\",\"hasAudio\":" + audioStarted + "}");
                server.setWsPing("{\"ok\":true,\"name\":\"Galaxy S24\",\"res\":\"" + resLabel + "\"}");
                String phoneIp = localWifiIp();
                server.setWsClientListener(count -> {
                    if (stopping.get()) return;
                    if (count > 0) {
                        emitStatus("超低延遲投影中（已連線 " + count + " 台電視）", true);
                        updateNotif("超低延遲投影中（" + count + " 台）");
                    } else {
                        emitStatus("待命中 — 電視請連 " + phoneIp + ":" + STREAM_PORT, true);
                        updateNotif("等待電視接收器連線：" + phoneIp + ":" + STREAM_PORT);
                    }
                });
                fmp4Muxer = new Fmp4Muxer(
                        (bytes, isInit) -> server.pushWsSegment(bytes, isInit),
                        width, height, audioStarted
                );
            } else {
                m2tsMuxer = new M2tsMuxer(muxOut, audioStarted, bitrate);
            }

            // Configure hardware H.264 encoder.
            MediaFormat vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            vf.setInteger(MediaFormat.KEY_BIT_RATE, Math.min(bitrate, 30_000_000));
            vf.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            vf.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            if (isMse) {
                vf.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, gopFrames / 30.0f);
            } else {
                vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            }
            vf.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            vf.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            vf.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            if (Build.VERSION.SDK_INT >= 30) {
                vf.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            if (isMse) {
                vf.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain);
                vf.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41);
            } else {
                vf.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                vf.setInteger(MediaFormat.KEY_LEVEL, width > 1920
                        ? MediaCodecInfo.CodecProfileLevel.AVCLevel51
                        : MediaCodecInfo.CodecProfileLevel.AVCLevel41);
            }

            videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            try {
                videoCodec.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Exception e) {
                emitLog("改用預設 H.264 Profile 配置：" + e.getMessage());
                videoCodec.reset();
                vf.removeKey(MediaFormat.KEY_PROFILE);
                vf.removeKey(MediaFormat.KEY_LEVEL);
                videoCodec.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            inputSurface = videoCodec.createInputSurface();
            videoCodec.start();

            final int[] curScreen = currentScreenSize();
            final int dpi = getResources().getDisplayMetrics().densityDpi;
            final java.util.concurrent.CountDownLatch glReady = new java.util.concurrent.CountDownLatch(1);
            final Exception[] glError = new Exception[1];

            glThread = new Thread(() -> {
                try {
                    glRenderer = new GlCropRenderer(inputSurface, width, height, curScreen[0], curScreen[1], aspectMode);
                    glReady.countDown();
                    int lastW = curScreen[0];
                    int lastH = curScreen[1];
                    long startNs = System.nanoTime();
                    long frameIndex = 0;
                    Bundle syncBundle = new Bundle();
                    syncBundle.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    while (!stopping.get()) {
                        int[] now = currentScreenSize();
                        if (now[0] != lastW || now[1] != lastH) {
                            lastW = now[0];
                            lastH = now[1];
                            glRenderer.updateSourceSize(lastW, lastH);
                            VirtualDisplay vd = virtualDisplay;
                            if (vd != null) {
                                vd.resize(lastW, lastH, dpi);
                            }
                            emitLog("偵測螢幕旋轉：" + lastW + "×" + lastH);
                        }
                        if (isMse && frameIndex % gopFrames == 0) {
                            MediaCodec vc = videoCodec;
                            if (vc != null) {
                                try { vc.setParameters(syncBundle); } catch (Exception ignored) { }
                            }
                        }
                        long ptsNs = startNs + frameIndex * 33_333_333L;
                        glRenderer.renderFrame(ptsNs);
                        frameIndex++;
                        long nextNs = startNs + frameIndex * 33_333_333L;
                        long sleepMs = (nextNs - System.nanoTime()) / 1_000_000L;
                        if (sleepMs > 0) Thread.sleep(sleepMs);
                    }
                } catch (Exception e) {
                    glError[0] = e;
                    glReady.countDown();
                    if (!stopping.get()) emitLog("GL render err: " + e.getMessage());
                } finally {
                    if (glRenderer != null) {
                        glRenderer.release();
                        glRenderer = null;
                    }
                }
            }, "MirrorCast-GL");
            glThread.start();
            glReady.await();
            if (glError[0] != null) throw glError[0];

            virtualDisplay = projection.createVirtualDisplay(
                    "MirrorCast",
                    curScreen[0], curScreen[1], dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    glRenderer.getVirtualDisplaySurface(), null, null
            );
            emitLog("來源螢幕：" + curScreen[0] + "×" + curScreen[1] + " → 輸出：" + width + "×" + height);

            final boolean[] keyFlagRef = nextIsKey;
            videoDrainThread = new Thread(() -> drainVideo(isMse, keyFlagRef), "MirrorCast-Video");
            videoDrainThread.start();
            if (audioStarted) {
                audioPumpThread = new Thread(this::pumpAudio, "MirrorCast-AudioIn");
                audioDrainThread = new Thread(() -> drainAudio(isMse), "MirrorCast-AudioOut");
                audioPumpThread.start();
                audioDrainThread.start();
            }

            if (isMse) {
                String phoneIp = localWifiIp();
                emitLog("超低延遲串流已就緒：ws://" + phoneIp + ":" + STREAM_PORT + "/ws-fmp4-av");
                emitStatus("待命中 — 電視請連 " + phoneIp + ":" + STREAM_PORT, true);
                updateNotif("等待電視接收器連線：" + phoneIp + ":" + STREAM_PORT);
                return;
            }

            // DLNA mode: wait briefly for initial keyframe + ~256 KB.
            long t0 = System.currentTimeMillis();
            while (!stopping.get() && server.totalBytes() < 256 * 1024 && System.currentTimeMillis() - t0 < 5000) {
                Thread.sleep(100);
            }
            if (stopping.get()) return;

            String myIp = DlnaClient.localIpTowards(tvDevice.ip);
            String streamUrl = "http://" + myIp + ":" + STREAM_PORT + "/screen.m2ts";
            emitLog("串流位置：" + streamUrl + "（" + width + "×" + height + " @ " + (bitrate / 1_000_000) + "M CBR）");

            DlnaClient.play(tvDevice, streamUrl, "Galaxy S24 投影",
                    StreamServer.FAKE_SIZE, StreamServer.FAKE_DURATION, StreamServer.DLNA_FLAGS);

            emitStatus("正在投影至 " + tvDevice.name, true);
            updateNotif("正在投影至 " + tvDevice.name);
            startWatchdog(streamUrl);
        } catch (Exception e) {
            emitLog("錯誤：" + e.getMessage());
            emitStatus("投影失敗：" + e.getMessage(), false);
            stopMirroring();
            stopSelf();
        }
    }

    private int[] currentScreenSize() {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (Build.VERSION.SDK_INT >= 30 && wm != null) {
            Rect b = wm.getMaximumWindowMetrics().getBounds();
            if (b.width() > 0 && b.height() > 0) {
                return new int[]{b.width() & ~1, b.height() & ~1};
            }
        }
        int w = getResources().getDisplayMetrics().widthPixels & ~1;
        int h = getResources().getDisplayMetrics().heightPixels & ~1;
        return new int[]{Math.max(2, w), Math.max(2, h)};
    }

    private void startAudioCapture(MediaProjection proj) throws Exception {
        AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int minBuf = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        audioRecord = new AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(Math.max(minBuf * 2, 16384))
                .setAudioPlaybackCaptureConfig(cfg)
                .build();
        audioRecord.startRecording();

        MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2);
        af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        af.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
        af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        audioCodec.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        audioCodec.start();
    }

    private void drainVideo(boolean isMse, boolean[] nextIsKey) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!stopping.get()) {
            try {
                int idx = videoCodec.dequeueOutputBuffer(info, 20_000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = videoCodec.getOutputFormat();
                    ByteBuffer sps = outFmt.getByteBuffer("csd-0");
                    ByteBuffer pps = outFmt.getByteBuffer("csd-1");
                    byte[] spsArr = null;
                    byte[] ppsArr = null;
                    ByteArrayOutputStream cfg = new ByteArrayOutputStream();
                    if (sps != null) {
                        spsArr = new byte[sps.remaining()];
                        sps.get(spsArr);
                        cfg.write(spsArr);
                    }
                    if (pps != null) {
                        ppsArr = new byte[pps.remaining()];
                        pps.get(ppsArr);
                        cfg.write(ppsArr);
                    }
                    if (isMse && fmp4Muxer != null) {
                        if (spsArr != null && ppsArr != null) {
                            fmp4Muxer.setVideoConfig(spsArr, ppsArr);
                        } else if (cfg.size() > 0) {
                            fmp4Muxer.setVideoConfigFromAnnexB(cfg.toByteArray());
                        }
                    } else if (m2tsMuxer != null && cfg.size() > 0) {
                        m2tsMuxer.setCodecConfig(cfg.toByteArray());
                    }
                } else if (idx >= 0) {
                    ByteBuffer buf = videoCodec.getOutputBuffer(idx);
                    if (buf != null && info.size > 0) {
                        byte[] data = new byte[info.size];
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        buf.get(data);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            if (isMse && fmp4Muxer != null) fmp4Muxer.setVideoConfigFromAnnexB(data);
                            else if (m2tsMuxer != null) m2tsMuxer.setCodecConfig(data);
                        } else {
                            boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                            if (isMse && fmp4Muxer != null) {
                                fmp4Muxer.writeVideoFrame(data, info.presentationTimeUs, isKey);
                            } else if (m2tsMuxer != null) {
                                nextIsKey[0] = isKey;
                                m2tsMuxer.writeVideoFrame(data, info.presentationTimeUs, isKey);
                            }
                        }
                    }
                    videoCodec.releaseOutputBuffer(idx, false);
                }
            } catch (Exception e) {
                if (!stopping.get()) emitLog("Video drain err: " + e.getMessage());
                break;
            }
        }
    }

    private void pumpAudio() {
        byte[] pcm = new byte[4096];
        long startUs = System.nanoTime() / 1000L;
        long totalSamples = 0;
        while (!stopping.get()) {
            try {
                int n = audioRecord.read(pcm, 0, pcm.length);
                if (n <= 0) {
                    java.util.Arrays.fill(pcm, (byte) 0);
                    n = 4096;
                    Thread.sleep(20);
                }
                int inIdx = audioCodec.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = audioCodec.getInputBuffer(inIdx);
                    if (inBuf != null) {
                        inBuf.clear();
                        int copy = Math.min(n, inBuf.remaining());
                        inBuf.put(pcm, 0, copy);
                        long ptsUs = (totalSamples * 1_000_000L) / 48000L;
                        audioCodec.queueInputBuffer(inIdx, 0, copy, ptsUs, 0);
                        totalSamples += copy / 4;
                    }
                }
                long wallSamples = ((System.nanoTime() / 1000L) - startUs) * 48L / 1000L;
                if (totalSamples < wallSamples - 24000) totalSamples = wallSamples;
            } catch (Exception e) {
                if (!stopping.get()) emitLog("Audio pump err: " + e.getMessage());
                break;
            }
        }
    }

    private void drainAudio(boolean isMse) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!stopping.get()) {
            try {
                int idx = audioCodec.dequeueOutputBuffer(info, 20_000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (isMse && fmp4Muxer != null) {
                        ByteBuffer asc = audioCodec.getOutputFormat().getByteBuffer("csd-0");
                        if (asc != null && asc.remaining() > 0) {
                            byte[] ascArr = new byte[asc.remaining()];
                            asc.get(ascArr);
                            fmp4Muxer.setAudioConfig(ascArr);
                        }
                    }
                } else if (idx >= 0) {
                    ByteBuffer buf = audioCodec.getOutputBuffer(idx);
                    if (buf != null && info.size > 0) {
                        byte[] data = new byte[info.size];
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        buf.get(data);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            if (isMse && fmp4Muxer != null) fmp4Muxer.setAudioConfig(data);
                        } else {
                            if (isMse && fmp4Muxer != null) {
                                fmp4Muxer.writeAudioFrame(data, info.presentationTimeUs);
                            } else if (m2tsMuxer != null) {
                                m2tsMuxer.writeAudioFrame(data, info.presentationTimeUs);
                            }
                        }
                    }
                    audioCodec.releaseOutputBuffer(idx, false);
                }
            } catch (Exception e) {
                if (!stopping.get()) emitLog("Audio drain err: " + e.getMessage());
                break;
            }
        }
    }

    private void startWatchdog(String streamUrl) {
        watchdogThread = new Thread(() -> {
            int fails = 0;
            while (!stopping.get()) {
                try {
                    Thread.sleep(5000);
                    if (stopping.get()) break;
                    String st = DlnaClient.transportState(tvDevice);
                    if ("PLAYING".equals(st)) {
                        fails = 0;
                    } else if ("STOPPED".equals(st) || "NO_MEDIA_PRESENT".equals(st)) {
                        fails++;
                        if (fails > 6) {
                            emitStatus("電視中斷了播放，請重試", false);
                            stopMirroring();
                            stopSelf();
                            return;
                        }
                        emitLog("電視停止播放，重新推送中（" + fails + "）…");
                        DlnaClient.play(tvDevice, streamUrl, "Galaxy S24 投影",
                                StreamServer.FAKE_SIZE, StreamServer.FAKE_DURATION, StreamServer.DLNA_FLAGS);
                    }
                } catch (Exception ignored) { }
            }
        }, "MirrorCast-Watchdog");
        watchdogThread.start();
    }

    @SuppressWarnings("deprecation")
    private void acquireLocks(boolean keepAwake) {
        if (keepAwake) {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && screenWakeLock == null) {
                    screenWakeLock = pm.newWakeLock(
                            PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE,
                            "MirrorCast::KeepScreenAwake"
                    );
                    screenWakeLock.setReferenceCounted(false);
                    screenWakeLock.acquire();
                }
            } catch (Exception e) {
                emitLog("螢幕常亮鎖啟用失敗：" + e.getMessage());
            }
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null && wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "MirrorCast::WifiLowLatency");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception e) {
            emitLog("Wi-Fi 低延遲鎖啟用失敗：" + e.getMessage());
        }
    }

    private void releaseLocks() {
        try {
            if (screenWakeLock != null && screenWakeLock.isHeld()) screenWakeLock.release();
        } catch (Exception ignored) { }
        screenWakeLock = null;
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) { }
        wifiLock = null;
    }

    private synchronized void stopMirroring() {
        if (stopping.getAndSet(true)) return;
        releaseLocks();
        DlnaClient.Device d = tvDevice;
        tvDevice = null;
        if (d != null) new Thread(() -> DlnaClient.stop(d)).start();
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) { }
        virtualDisplay = null;
        try { if (glThread != null) glThread.join(1000); } catch (Exception ignored) { }
        glThread = null;
        try { if (inputSurface != null) inputSurface.release(); } catch (Exception ignored) { }
        inputSurface = null;
        try { if (videoCodec != null) { videoCodec.stop(); videoCodec.release(); } } catch (Exception ignored) { }
        videoCodec = null;
        try { if (audioRecord != null) { audioRecord.stop(); audioRecord.release(); } } catch (Exception ignored) { }
        audioRecord = null;
        try { if (audioCodec != null) { audioCodec.stop(); audioCodec.release(); } } catch (Exception ignored) { }
        audioCodec = null;
        try { if (projection != null) projection.stop(); } catch (Exception ignored) { }
        projection = null;
        if (server != null) server.stop();
        server = null;
        fmp4Muxer = null;
        m2tsMuxer = null;
        emitStatus("已停止投影", false);
    }

    @Override
    public void onDestroy() {
        stopMirroring();
        super.onDestroy();
    }

    private void startForegroundNotif(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "電視投影", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
        Notification n = buildNotif(text);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotif(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildNotif(text));
    }

    private Notification buildNotif(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);
        Intent stopIntent = new Intent(this, MirrorService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("MirrorCast 電視投影")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, "停止投影", stopPi).build())
                .setOngoing(true)
                .build();
    }
}
