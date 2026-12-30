package tw.mirrorcast.tv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java ISO BMFF live fragmented MP4 (fMP4) muxer for H.264 + optional AAC-LC.
 * Emits one complete [ftyp+moov] init segment, then keyframe-aligned [moof+mdat]
 * segments compatible with strict MSE parsers such as 2015 Samsung Tizen 2.3.
 */
public final class Fmp4Muxer {
    private static final int VIDEO_TIMESCALE = 90000;
    private static final int AUDIO_TIMESCALE = 48000;
    private static final int VIDEO_TRACK_ID = 1;
    private static final int AUDIO_TRACK_ID = 2;
    private static final int DEFAULT_VIDEO_DUR = 3000;  // 33.3 ms @ 90 kHz (30 fps)
    private static final int DEFAULT_AUDIO_DUR = 1024;  // 21.3 ms @ 48 kHz

    public interface SegmentListener {
        void onSegment(byte[] bytes, boolean isInit);
    }

    private static final class Sample {
        final byte[] data;
        final long duration;
        final boolean isKey;

        Sample(byte[] data, long duration, boolean isKey) {
            this.data = data;
            this.duration = duration;
            this.isKey = isKey;
        }
    }

    private final SegmentListener listener;
    private final int width;
    private final int height;
    private final boolean hasAudio;

    private byte[] sps;
    private byte[] pps;
    private byte[] audioAsc = new byte[]{0x11, (byte) 0x90}; // 48 kHz stereo AAC-LC
    private boolean initEmitted = false;

    private int seqNum = 1;
    private boolean hasFirstVideoPts = false;
    private long firstVideoPtsUs = 0;
    private long nextVideoDts = 0;
    private long lastVideoPtsTick = 0;

    private boolean hasFirstAudioPts = false;
    private long firstAudioPtsUs = 0;
    private long nextAudioDts = 0;

    private final List<Sample> pendingVideo = new ArrayList<>();
    private final List<Sample> pendingAudio = new ArrayList<>();
    private final Object lock = new Object();

    public Fmp4Muxer(SegmentListener listener, int width, int height, boolean hasAudio) {
        this.listener = listener;
        this.width = width;
        this.height = height;
        this.hasAudio = hasAudio;
    }

    public void setVideoConfig(byte[] spsBytes, byte[] ppsBytes) {
        synchronized (lock) {
            byte[] cleanSps = stripStartCode(spsBytes);
            byte[] cleanPps = stripStartCode(ppsBytes);
            if (cleanSps != null && cleanSps.length > 0) this.sps = cleanSps;
            if (cleanPps != null && cleanPps.length > 0) this.pps = cleanPps;
            tryEmitInit();
        }
    }

    public void setVideoConfigFromAnnexB(byte[] annexB) {
        if (annexB == null || annexB.length == 0) return;
        synchronized (lock) {
            for (byte[] nal : splitAnnexB(annexB)) {
                if (nal.length == 0) continue;
                int type = nal[0] & 0x1F;
                if (type == 7) this.sps = nal;
                else if (type == 8) this.pps = nal;
            }
            tryEmitInit();
        }
    }

    public void setAudioConfig(byte[] asc) {
        if (asc == null || asc.length == 0) return;
        synchronized (lock) {
            this.audioAsc = asc.clone();
            tryEmitInit();
        }
    }

    private void tryEmitInit() {
        if (initEmitted || sps == null || pps == null) return;
        try {
            byte[] init = buildInitSegment();
            initEmitted = true;
            listener.onSegment(init, true);
        } catch (IOException ignored) { }
    }

    public void writeVideoFrame(byte[] annexB, long ptsUs, boolean isKey) {
        if (annexB == null || annexB.length == 0) return;
        synchronized (lock) {
            List<byte[]> nals = splitAnnexB(annexB);
            ByteArrayOutputStream avcc = new ByteArrayOutputStream(annexB.length + 16);
            boolean sawIdr = isKey;
            for (byte[] nal : nals) {
                if (nal.length == 0) continue;
                int type = nal[0] & 0x1F;
                if (type == 7) {
                    if (sps == null) sps = nal;
                    continue;
                }
                if (type == 8) {
                    if (pps == null) pps = nal;
                    continue;
                }
                if (type == 9 || type == 12) continue; // skip AUD / filler
                if (type == 5) sawIdr = true;
                writeU32(avcc, nal.length);
                avcc.write(nal, 0, nal.length);
            }
            if (!initEmitted) tryEmitInit();
            if (!initEmitted || avcc.size() == 0) return;

            if (!hasFirstVideoPts) {
                if (!sawIdr) return; // start strictly on a keyframe
                hasFirstVideoPts = true;
                firstVideoPtsUs = ptsUs;
                lastVideoPtsTick = 0;
            }

            long ptsTick = Math.max(0L, ((ptsUs - firstVideoPtsUs) * VIDEO_TIMESCALE) / 1_000_000L);
            long dur = DEFAULT_VIDEO_DUR;
            if (!pendingVideo.isEmpty()) {
                long delta = ptsTick - lastVideoPtsTick;
                if (delta >= 300 && delta <= 18000) {
                    dur = delta;
                }
                Sample prev = pendingVideo.get(pendingVideo.size() - 1);
                pendingVideo.set(pendingVideo.size() - 1, new Sample(prev.data, dur, prev.isKey));
            }
            lastVideoPtsTick = ptsTick;

            // Flush accumulated fragment right before buffering a new keyframe.
            if (sawIdr && !pendingVideo.isEmpty()) {
                flushLocked();
            }

            pendingVideo.add(new Sample(avcc.toByteArray(), DEFAULT_VIDEO_DUR, sawIdr));

            // Safety cap if an encoder ever stops sending frequent IDR frames.
            if (pendingVideo.size() >= 30) {
                flushLocked();
            }
        }
    }

    public void writeAudioFrame(byte[] rawAac, long ptsUs) {
        if (!hasAudio || rawAac == null || rawAac.length == 0) return;
        synchronized (lock) {
            if (!initEmitted || !hasFirstVideoPts) return;
            if (!hasFirstAudioPts) {
                hasFirstAudioPts = true;
                firstAudioPtsUs = ptsUs;
            }
            pendingAudio.add(new Sample(rawAac.clone(), DEFAULT_AUDIO_DUR, true));
        }
    }

    public void flush() {
        synchronized (lock) {
            flushLocked();
        }
    }

    private void flushLocked() {
        if (!initEmitted || pendingVideo.isEmpty()) return;
        try {
            byte[] frag = buildMediaFragment(pendingVideo, hasAudio ? pendingAudio : new ArrayList<>());
            pendingVideo.clear();
            pendingAudio.clear();
            listener.onSegment(frag, false);
        } catch (IOException ignored) { }
    }

    // ==================== Init segment (ftyp + moov) ====================

    private byte[] buildInitSegment() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1536);

        // ftyp
        ByteArrayOutputStream ftyp = new ByteArrayOutputStream(24);
        writeFourCC(ftyp, "isom");
        writeU32(ftyp, 0x00000200);
        writeFourCC(ftyp, "isom");
        writeFourCC(ftyp, "iso5");
        writeFourCC(ftyp, "iso6");
        writeFourCC(ftyp, "mp41");
        writeBox(out, "ftyp", ftyp.toByteArray());

        // moov
        ByteArrayOutputStream moov = new ByteArrayOutputStream(1280);
        writeBox(moov, "mvhd", buildMvhd(hasAudio ? 3 : 2));
        writeBox(moov, "trak", buildVideoTrak());
        if (hasAudio) {
            writeBox(moov, "trak", buildAudioTrak());
        }
        writeBox(moov, "mvex", buildMvex());
        writeBox(out, "moov", moov.toByteArray());
        return out.toByteArray();
    }

    private byte[] buildMvhd(int nextTrackId) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(100);
        writeU32(b, 0); // version 0, flags 0
        writeU32(b, 0); // creation_time
        writeU32(b, 0); // modification_time
        writeU32(b, 1000); // timescale
        writeU32(b, 0); // duration (live)
        writeU32(b, 0x00010000); // rate 1.0
        writeU16(b, 0x0100); // volume 1.0
        b.write(new byte[10]); // reserved
        writeMatrix(b);
        b.write(new byte[24]); // pre_defined
        writeU32(b, nextTrackId);
        return b.toByteArray();
    }

    private byte[] buildVideoTrak() throws IOException {
        ByteArrayOutputStream trak = new ByteArrayOutputStream(512);
        writeBox(trak, "tkhd", buildTkhd(VIDEO_TRACK_ID, width, height, 0));

        ByteArrayOutputStream mdia = new ByteArrayOutputStream(384);
        writeBox(mdia, "mdhd", buildMdhd(VIDEO_TIMESCALE));
        writeBox(mdia, "hdlr", buildHdlr("vide", "VideoHandler"));

        ByteArrayOutputStream minf = new ByteArrayOutputStream(256);
        writeBox(minf, "vmhd", buildVmhd());
        writeBox(minf, "dinf", buildDinf());

        ByteArrayOutputStream stbl = new ByteArrayOutputStream(192);
        writeBox(stbl, "stsd", buildVideoStsd());
        writeBox(stbl, "stts", emptyFullBox());
        writeBox(stbl, "stsc", emptyFullBox());
        writeBox(stbl, "stsz", emptyStsz());
        writeBox(stbl, "stco", emptyFullBox());
        writeBox(minf, "stbl", stbl.toByteArray());

        writeBox(mdia, "minf", minf.toByteArray());
        writeBox(trak, "mdia", mdia.toByteArray());
        return trak.toByteArray();
    }

    private byte[] buildAudioTrak() throws IOException {
        ByteArrayOutputStream trak = new ByteArrayOutputStream(512);
        writeBox(trak, "tkhd", buildTkhd(AUDIO_TRACK_ID, 0, 0, 0x0100));

        ByteArrayOutputStream mdia = new ByteArrayOutputStream(384);
        writeBox(mdia, "mdhd", buildMdhd(AUDIO_TIMESCALE));
        writeBox(mdia, "hdlr", buildHdlr("soun", "SoundHandler"));

        ByteArrayOutputStream minf = new ByteArrayOutputStream(256);
        writeBox(minf, "smhd", new byte[8]);
        writeBox(minf, "dinf", buildDinf());

        ByteArrayOutputStream stbl = new ByteArrayOutputStream(192);
        writeBox(stbl, "stsd", buildAudioStsd());
        writeBox(stbl, "stts", emptyFullBox());
        writeBox(stbl, "stsc", emptyFullBox());
        writeBox(stbl, "stsz", emptyStsz());
        writeBox(stbl, "stco", emptyFullBox());
        writeBox(minf, "stbl", stbl.toByteArray());

        writeBox(mdia, "minf", minf.toByteArray());
        writeBox(trak, "mdia", mdia.toByteArray());
        return trak.toByteArray();
    }

    private byte[] buildTkhd(int trackId, int w, int h, int volume) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(84);
        writeU32(b, 0x00000003); // version 0, flags=enabled|in_movie
        writeU32(b, 0); // creation_time
        writeU32(b, 0); // modification_time
        writeU32(b, trackId);
        writeU32(b, 0); // reserved
        writeU32(b, 0); // duration
        b.write(new byte[8]); // reserved
        writeU16(b, 0); // layer
        writeU16(b, 0); // alternate_group
        writeU16(b, volume);
        writeU16(b, 0); // reserved
        writeMatrix(b);
        writeU32(b, w << 16);
        writeU32(b, h << 16);
        return b.toByteArray();
    }

    private byte[] buildMdhd(int timescale) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(24);
        writeU32(b, 0); // version 0, flags 0
        writeU32(b, 0);
        writeU32(b, 0);
        writeU32(b, timescale);
        writeU32(b, 0);
        writeU16(b, 0x55C4); // "und"
        writeU16(b, 0);
        return b.toByteArray();
    }

    private byte[] buildHdlr(String handlerType, String name) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(40);
        writeU32(b, 0);
        writeU32(b, 0);
        writeFourCC(b, handlerType);
        b.write(new byte[12]);
        b.write(name.getBytes("US-ASCII"));
        b.write(0);
        return b.toByteArray();
    }

    private byte[] buildVmhd() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(12);
        writeU32(b, 0x00000001);
        b.write(new byte[8]);
        return b.toByteArray();
    }

    private byte[] buildDinf() throws IOException {
        ByteArrayOutputStream dref = new ByteArrayOutputStream(24);
        writeU32(dref, 0);
        writeU32(dref, 1);
        writeBox(dref, "url ", new byte[]{0, 0, 0, 1});
        ByteArrayOutputStream dinf = new ByteArrayOutputStream(32);
        writeBox(dinf, "dref", dref.toByteArray());
        return dinf.toByteArray();
    }

    private byte[] buildVideoStsd() throws IOException {
        ByteArrayOutputStream avcC = new ByteArrayOutputStream(64);
        avcC.write(1); // configurationVersion
        avcC.write(sps.length > 1 ? sps[1] : 0x4D); // AVCProfileIndication
        avcC.write(sps.length > 2 ? sps[2] : 0x00); // profile_compatibility
        avcC.write(sps.length > 3 ? sps[3] : 0x29); // AVCLevelIndication
        avcC.write(0xFF); // lengthSizeMinusOne = 3 (4-byte NAL length)
        avcC.write(0xE1); // numOfSequenceParameterSets = 1
        writeU16(avcC, sps.length);
        avcC.write(sps);
        avcC.write(1); // numOfPictureParameterSets = 1
        writeU16(avcC, pps.length);
        avcC.write(pps);

        ByteArrayOutputStream avc1 = new ByteArrayOutputStream(128);
        avc1.write(new byte[6]); // reserved
        writeU16(avc1, 1); // data_reference_index
        avc1.write(new byte[16]); // pre_defined + reserved
        writeU16(avc1, width);
        writeU16(avc1, height);
        writeU32(avc1, 0x00480000); // horizresolution 72 dpi
        writeU32(avc1, 0x00480000); // vertresolution 72 dpi
        writeU32(avc1, 0); // reserved
        writeU16(avc1, 1); // frame_count
        avc1.write(new byte[32]); // compressorname
        writeU16(avc1, 0x0018); // depth
        writeU16(avc1, 0xFFFF); // pre_defined = -1
        writeBox(avc1, "avcC", avcC.toByteArray());

        ByteArrayOutputStream stsd = new ByteArrayOutputStream(160);
        writeU32(stsd, 0);
        writeU32(stsd, 1);
        writeBox(stsd, "avc1", avc1.toByteArray());
        return stsd.toByteArray();
    }

    private byte[] buildAudioStsd() throws IOException {
        ByteArrayOutputStream mp4a = new ByteArrayOutputStream(96);
        mp4a.write(new byte[6]); // reserved
        writeU16(mp4a, 1); // data_reference_index
        mp4a.write(new byte[8]); // reserved
        writeU16(mp4a, 2); // channelcount
        writeU16(mp4a, 16); // samplesize
        writeU16(mp4a, 0); // pre_defined
        writeU16(mp4a, 0); // reserved
        writeU32(mp4a, AUDIO_TIMESCALE << 16);
        writeBox(mp4a, "esds", buildEsds(audioAsc));

        ByteArrayOutputStream stsd = new ByteArrayOutputStream(128);
        writeU32(stsd, 0);
        writeU32(stsd, 1);
        writeBox(stsd, "mp4a", mp4a.toByteArray());
        return stsd.toByteArray();
    }

    private byte[] buildEsds(byte[] asc) throws IOException {
        ByteArrayOutputStream decSpec = new ByteArrayOutputStream();
        decSpec.write(0x05);
        decSpec.write(asc.length);
        decSpec.write(asc);
        byte[] ds = decSpec.toByteArray();

        ByteArrayOutputStream decCfg = new ByteArrayOutputStream();
        decCfg.write(0x04);
        decCfg.write(13 + ds.length);
        decCfg.write(0x40); // Audio ISO/IEC 14496-3
        decCfg.write(0x15); // streamType=audio
        decCfg.write(new byte[]{0, 0, 0}); // bufferSizeDB
        writeU32(decCfg, 128000); // maxBitrate
        writeU32(decCfg, 128000); // avgBitrate
        decCfg.write(ds);
        byte[] dc = decCfg.toByteArray();

        ByteArrayOutputStream slCfg = new ByteArrayOutputStream();
        slCfg.write(0x06);
        slCfg.write(0x01);
        slCfg.write(0x02);
        byte[] sl = slCfg.toByteArray();

        ByteArrayOutputStream es = new ByteArrayOutputStream();
        es.write(0x03);
        es.write(3 + dc.length + sl.length);
        writeU16(es, AUDIO_TRACK_ID);
        es.write(0x00);
        es.write(dc);
        es.write(sl);

        ByteArrayOutputStream esds = new ByteArrayOutputStream();
        writeU32(esds, 0);
        esds.write(es.toByteArray());
        return esds.toByteArray();
    }

    private byte[] buildMvex() throws IOException {
        ByteArrayOutputStream mvex = new ByteArrayOutputStream(64);
        writeBox(mvex, "trex", buildTrex(VIDEO_TRACK_ID));
        if (hasAudio) {
            writeBox(mvex, "trex", buildTrex(AUDIO_TRACK_ID));
        }
        return mvex.toByteArray();
    }

    private byte[] buildTrex(int trackId) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(24);
        writeU32(b, 0);
        writeU32(b, trackId);
        writeU32(b, 1); // default_sample_description_index
        writeU32(b, 0);
        writeU32(b, 0);
        writeU32(b, 0);
        return b.toByteArray();
    }

    // ==================== Media fragment (moof + mdat) ====================

    private byte[] buildMediaFragment(List<Sample> videoSamples, List<Sample> audioSamples) throws IOException {
        boolean includeAudio = !audioSamples.isEmpty();

        ByteArrayOutputStream moofBody = new ByteArrayOutputStream(256);

        // mfhd
        ByteArrayOutputStream mfhd = new ByteArrayOutputStream(8);
        writeU32(mfhd, 0);
        writeU32(mfhd, seqNum++);
        writeBox(moofBody, "mfhd", mfhd.toByteArray());

        // Video traf
        long vBaseDts = nextVideoDts;
        ByteArrayOutputStream vTraf = new ByteArrayOutputStream(128);
        ByteArrayOutputStream vTfhd = new ByteArrayOutputStream(8);
        writeU32(vTfhd, 0x00020000); // default-base-is-moof
        writeU32(vTfhd, VIDEO_TRACK_ID);
        writeBox(vTraf, "tfhd", vTfhd.toByteArray());

        ByteArrayOutputStream vTfdt = new ByteArrayOutputStream(12);
        writeU32(vTfdt, 0x01000000); // version 1 (64-bit baseMediaDecodeTime)
        writeU64(vTfdt, vBaseDts);
        writeBox(vTraf, "tfdt", vTfdt.toByteArray());

        ByteArrayOutputStream vTrun = new ByteArrayOutputStream(16 + videoSamples.size() * 12);
        writeU32(vTrun, 0x00000701); // data-offset + duration + size + flags
        writeU32(vTrun, videoSamples.size());
        int vDataOffsetRelTrun = vTrun.size();
        writeU32(vTrun, 0); // placeholder for data_offset
        int videoPayloadBytes = 0;
        for (Sample s : videoSamples) {
            writeU32(vTrun, (int) s.duration);
            writeU32(vTrun, s.data.length);
            writeU32(vTrun, s.isKey ? 0x02000000 : 0x01010000);
            nextVideoDts += s.duration;
            videoPayloadBytes += s.data.length;
        }
        int vTrunBodyOffsetInMoofBody = moofBody.size() + 8 + vTraf.size() + 8;
        int vDataOffsetPatchPos = 8 + vTrunBodyOffsetInMoofBody + vDataOffsetRelTrun;
        writeBox(vTraf, "trun", vTrun.toByteArray());
        writeBox(moofBody, "traf", vTraf.toByteArray());

        // Optional Audio traf
        int aDataOffsetPatchPos = -1;
        int audioPayloadBytes = 0;
        if (includeAudio) {
            long aBaseDts = nextAudioDts;
            ByteArrayOutputStream aTraf = new ByteArrayOutputStream(128);
            ByteArrayOutputStream aTfhd = new ByteArrayOutputStream(8);
            writeU32(aTfhd, 0x00020000);
            writeU32(aTfhd, AUDIO_TRACK_ID);
            writeBox(aTraf, "tfhd", aTfhd.toByteArray());

            ByteArrayOutputStream aTfdt = new ByteArrayOutputStream(12);
            writeU32(aTfdt, 0x01000000);
            writeU64(aTfdt, aBaseDts);
            writeBox(aTraf, "tfdt", aTfdt.toByteArray());

            ByteArrayOutputStream aTrun = new ByteArrayOutputStream(16 + audioSamples.size() * 8);
            writeU32(aTrun, 0x00000301); // data-offset + duration + size
            writeU32(aTrun, audioSamples.size());
            int aDataOffsetRelTrun = aTrun.size();
            writeU32(aTrun, 0); // placeholder
            for (Sample s : audioSamples) {
                writeU32(aTrun, (int) s.duration);
                writeU32(aTrun, s.data.length);
                nextAudioDts += s.duration;
                audioPayloadBytes += s.data.length;
            }
            int aTrunBodyOffsetInMoofBody = moofBody.size() + 8 + aTraf.size() + 8;
            aDataOffsetPatchPos = 8 + aTrunBodyOffsetInMoofBody + aDataOffsetRelTrun;
            writeBox(aTraf, "trun", aTrun.toByteArray());
            writeBox(moofBody, "traf", aTraf.toByteArray());
        }

        // Assemble full moof and patch exact data offsets relative to start of moof.
        ByteArrayOutputStream moofOut = new ByteArrayOutputStream(8 + moofBody.size());
        writeBox(moofOut, "moof", moofBody.toByteArray());
        byte[] moof = moofOut.toByteArray();

        int videoDataOffset = moof.length + 8;
        patchU32(moof, vDataOffsetPatchPos, videoDataOffset);
        if (includeAudio && aDataOffsetPatchPos >= 0) {
            patchU32(moof, aDataOffsetPatchPos, videoDataOffset + videoPayloadBytes);
        }

        // Assemble moof + mdat into one self-contained segment.
        int mdatSize = 8 + videoPayloadBytes + audioPayloadBytes;
        ByteArrayOutputStream seg = new ByteArrayOutputStream(moof.length + mdatSize);
        seg.write(moof);
        writeU32(seg, mdatSize);
        writeFourCC(seg, "mdat");
        for (Sample s : videoSamples) seg.write(s.data);
        if (includeAudio) {
            for (Sample s : audioSamples) seg.write(s.data);
        }
        return seg.toByteArray();
    }

    // ==================== Byte / Annex-B helpers ====================

    private static byte[] stripStartCode(byte[] buf) {
        if (buf == null) return null;
        if (buf.length >= 4 && buf[0] == 0 && buf[1] == 0 && buf[2] == 0 && buf[3] == 1) {
            return Arrays.copyOfRange(buf, 4, buf.length);
        }
        if (buf.length >= 3 && buf[0] == 0 && buf[1] == 0 && buf[2] == 1) {
            return Arrays.copyOfRange(buf, 3, buf.length);
        }
        return buf.clone();
    }

    private static List<byte[]> splitAnnexB(byte[] data) {
        List<byte[]> out = new ArrayList<>();
        int i = 0;
        int n = data.length;
        int start = -1;
        while (i < n) {
            int scLen = 0;
            if (i + 3 < n && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
                scLen = 4;
            } else if (i + 2 < n && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                scLen = 3;
            }
            if (scLen > 0) {
                if (start >= 0 && i > start) {
                    out.add(Arrays.copyOfRange(data, start, i));
                }
                i += scLen;
                start = i;
            } else {
                i++;
            }
        }
        if (start >= 0 && start < n) {
            out.add(Arrays.copyOfRange(data, start, n));
        } else if (start < 0 && n > 0) {
            out.add(data.clone());
        }
        return out;
    }

    private static byte[] emptyFullBox() {
        return new byte[8];
    }

    private static byte[] emptyStsz() {
        return new byte[12];
    }

    private static void writeMatrix(ByteArrayOutputStream out) {
        writeU32(out, 0x00010000);
        writeU32(out, 0);
        writeU32(out, 0);
        writeU32(out, 0);
        writeU32(out, 0x00010000);
        writeU32(out, 0);
        writeU32(out, 0);
        writeU32(out, 0);
        writeU32(out, 0x40000000);
    }

    private static void writeBox(ByteArrayOutputStream out, String type, byte[] body) throws IOException {
        writeU32(out, 8 + body.length);
        writeFourCC(out, type);
        out.write(body);
    }

    private static void writeFourCC(ByteArrayOutputStream out, String cc) {
        for (int i = 0; i < 4; i++) {
            out.write(i < cc.length() ? cc.charAt(i) : ' ');
        }
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU64(ByteArrayOutputStream out, long v) {
        writeU32(out, (int) (v >>> 32));
        writeU32(out, (int) (v & 0xFFFFFFFFL));
    }

    private static void patchU32(byte[] buf, int offset, int v) {
        buf[offset] = (byte) ((v >> 24) & 0xFF);
        buf[offset + 1] = (byte) ((v >> 16) & 0xFF);
        buf[offset + 2] = (byte) ((v >> 8) & 0xFF);
        buf[offset + 3] = (byte) (v & 0xFF);
    }
}
