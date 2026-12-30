package tw.mirrorcast.tv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal, spec-compliant 192-byte M2TS (4-byte timestamp + 188-byte TS) muxer
 * for H.264 Annex-B video (PID 0x0100) + optional AAC-LC ADTS audio (PID 0x0101).
 *
 * Includes H.264 Filler Data NAL (type 0x0C) injection inside each access unit so
 * legacy DLNA TVs with fixed elementary-stream pre-buffers (e.g. Samsung JU6000 ~7 MB)
 * start playing in ~2-3 seconds even on completely static screens.
 */
public final class M2tsMuxer {
    public static final int PID_PAT = 0x0000;
    public static final int PID_PMT = 0x1000;
    public static final int PID_VIDEO = 0x0100;
    public static final int PID_AUDIO = 0x0101;

    private final boolean hasAudio;
    private final long targetVideoBps;
    private final OutputStream out;

    private int ccPat = 0;
    private int ccPmt = 0;
    private int ccVideo = 0;
    private int ccAudio = 0;

    private long videoBytesTotal = 0;
    private long firstVideoPtsUs = -1;
    private long firstAudioPtsUs = -1;
    private byte[] codecConfig; // SPS + PPS Annex-B

    private final byte[] m2tsBuf = new byte[192];
    private final byte[] patSection;
    private final byte[] pmtSection;
    private final ByteArrayOutputStream auBuf = new ByteArrayOutputStream(262144);

    public M2tsMuxer(OutputStream out, boolean hasAudio, long targetVideoBps) {
        this.out = out;
        this.hasAudio = hasAudio;
        this.targetVideoBps = targetVideoBps;
        this.patSection = buildPat();
        this.pmtSection = buildPmt(hasAudio);
    }

    public synchronized void setCodecConfig(byte[] spsPpsAnnexB) {
        if (spsPpsAnnexB != null && spsPpsAnnexB.length > 0) {
            this.codecConfig = spsPpsAnnexB.clone();
        }
    }

    public synchronized void writeVideoFrame(byte[] annexB, long ptsUs, boolean isKeyFrame) throws IOException {
        if (firstVideoPtsUs < 0) firstVideoPtsUs = ptsUs;
        long relUs = Math.max(0, ptsUs - firstVideoPtsUs);
        long pts90k = (relUs * 90L) / 1000L;
        long pcr27m = relUs * 27L;

        if (isKeyFrame) {
            writePsi(PID_PAT, patSection, true, pcr27m);
            writePsi(PID_PMT, pmtSection, false, pcr27m);
        }

        auBuf.reset();
        // AUD delimits access units cleanly for hardware TV decoders.
        auBuf.write(0x00);
        auBuf.write(0x00);
        auBuf.write(0x00);
        auBuf.write(0x01);
        auBuf.write(0x09);
        auBuf.write(0xF0);

        if (isKeyFrame && codecConfig != null && !containsSps(annexB)) {
            auBuf.write(codecConfig);
        }
        auBuf.write(annexB);

        // Compute how many H.264 Filler Data bytes are needed to keep ES CBR on pace.
        long expectedBytes = (targetVideoBps > 0 && relUs > 0)
                ? (relUs * targetVideoBps) / 8_000_000L
                : 0;
        long currentProjected = videoBytesTotal + auBuf.size();
        long deficit = expectedBytes - currentProjected;
        if (deficit > 16) {
            // Cap single-frame filler burst to 200 KiB to avoid huge Wi-Fi spikes.
            int fillPayload = (int) Math.min(deficit - 6, 200 * 1024);
            appendFillerNal(auBuf, fillPayload);
        }

        byte[] esData = auBuf.toByteArray();
        videoBytesTotal += esData.length;

        byte[] pes = wrapPes(0xE0, esData, pts90k);
        writePesPackets(PID_VIDEO, pes, true, pcr27m);
        out.flush();
    }

    public synchronized void writeAudioFrame(byte[] rawAac, long ptsUs) throws IOException {
        if (!hasAudio || rawAac == null || rawAac.length == 0) return;
        if (firstAudioPtsUs < 0) firstAudioPtsUs = ptsUs;
        long relUs = Math.max(0, ptsUs - firstAudioPtsUs);
        long pts90k = (relUs * 90L) / 1000L;
        long pcr27m = relUs * 27L;

        byte[] adts = wrapAdts(rawAac, 3 /* 48000 Hz */, 2 /* stereo */);
        byte[] pes = wrapPes(0xC0, adts, pts90k);
        writePesPackets(PID_AUDIO, pes, false, pcr27m);
    }

    private static boolean containsSps(byte[] data) {
        for (int i = 0; i + 4 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0) {
                if (data[i + 2] == 1 && (data[i + 3] & 0x1F) == 7) return true;
                if (data[i + 2] == 0 && data[i + 3] == 1 && i + 4 < data.length && (data[i + 4] & 0x1F) == 7) return true;
            }
        }
        return false;
    }

    private static void appendFillerNal(ByteArrayOutputStream dst, int ffCount) {
        if (ffCount <= 0) return;
        dst.write(0x00);
        dst.write(0x00);
        dst.write(0x00);
        dst.write(0x01);
        dst.write(0x0C); // filler_data_rbsp
        byte[] chunk = new byte[Math.min(ffCount, 8192)];
        java.util.Arrays.fill(chunk, (byte) 0xFF);
        int left = ffCount;
        while (left > 0) {
            int n = Math.min(left, chunk.length);
            dst.write(chunk, 0, n);
            left -= n;
        }
        dst.write(0x80); // rbsp_trailing_bits
    }

    private static byte[] wrapAdts(byte[] aac, int freqIndex, int channels) {
        int fullLen = aac.length + 7;
        byte[] out = new byte[fullLen];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xF1; // MPEG-4, Layer 0, no CRC
        out[2] = (byte) (((1) << 6) | (freqIndex << 2) | (channels >> 2)); // AAC-LC profile=1
        out[3] = (byte) (((channels & 3) << 6) | (fullLen >> 11));
        out[4] = (byte) ((fullLen >> 3) & 0xFF);
        out[5] = (byte) (((fullLen & 7) << 5) | 0x1F);
        out[6] = (byte) 0xFC;
        System.arraycopy(aac, 0, out, 7, aac.length);
        return out;
    }

    private static byte[] wrapPes(int streamId, byte[] payload, long pts90k) {
        int pesHeaderLen = 14; // 9 base + 5 PTS
        // For video stream_id 0xE0, length 0 is valid & required when > 65535 bytes.
        int pesPacketLen = (streamId == 0xE0) ? 0 : (payload.length + 8);
        byte[] out = new byte[pesHeaderLen + payload.length];
        out[0] = 0x00;
        out[1] = 0x00;
        out[2] = 0x01;
        out[3] = (byte) streamId;
        out[4] = (byte) ((pesPacketLen >> 8) & 0xFF);
        out[5] = (byte) (pesPacketLen & 0xFF);
        out[6] = (byte) 0x80; // marker 10
        out[7] = (byte) 0x80; // PTS only
        out[8] = 0x05;        // PES header data length

        long pts = pts90k & 0x1FFFFFFFFL;
        out[9]  = (byte) (0x21 | ((pts >> 29) & 0x0E));
        out[10] = (byte) ((pts >> 22) & 0xFF);
        out[11] = (byte) (0x01 | ((pts >> 14) & 0xFE));
        out[12] = (byte) ((pts >> 7) & 0xFF);
        out[13] = (byte) (0x01 | ((pts << 1) & 0xFE));
        System.arraycopy(payload, 0, out, pesHeaderLen, payload.length);
        return out;
    }

    private void writePsi(int pid, byte[] section, boolean isPat, long pcr27m) throws IOException {
        int off = 0;
        m2tsBuf[0] = (byte) ((pcr27m >> 24) & 0x3F);
        m2tsBuf[1] = (byte) ((pcr27m >> 16) & 0xFF);
        m2tsBuf[2] = (byte) ((pcr27m >> 8) & 0xFF);
        m2tsBuf[3] = (byte) (pcr27m & 0xFF);

        m2tsBuf[4] = 0x47;
        m2tsBuf[5] = (byte) (0x40 | ((pid >> 8) & 0x1F)); // PUSI=1
        m2tsBuf[6] = (byte) (pid & 0xFF);
        int cc = isPat ? (ccPat++ & 0x0F) : (ccPmt++ & 0x0F);
        m2tsBuf[7] = (byte) (0x10 | cc);
        m2tsBuf[8] = 0x00; // pointer_field
        off = 9;
        int copy = Math.min(section.length, 192 - off);
        System.arraycopy(section, 0, m2tsBuf, off, copy);
        off += copy;
        while (off < 192) m2tsBuf[off++] = (byte) 0xFF;
        out.write(m2tsBuf, 0, 192);
    }

    private void writePesPackets(int pid, byte[] pes, boolean isVideo, long pcr27m) throws IOException {
        int pos = 0;
        boolean first = true;
        while (pos < pes.length) {
            int rem = pes.length - pos;
            m2tsBuf[0] = (byte) ((pcr27m >> 24) & 0x3F);
            m2tsBuf[1] = (byte) ((pcr27m >> 16) & 0xFF);
            m2tsBuf[2] = (byte) ((pcr27m >> 8) & 0xFF);
            m2tsBuf[3] = (byte) (pcr27m & 0xFF);

            m2tsBuf[4] = 0x47;
            m2tsBuf[5] = (byte) ((first ? 0x40 : 0x00) | ((pid >> 8) & 0x1F));
            m2tsBuf[6] = (byte) (pid & 0xFF);
            int cc = isVideo ? (ccVideo++ & 0x0F) : (ccAudio++ & 0x0F);

            boolean writePcr = isVideo && first;
            int headerOverhead = writePcr ? 8 : 0; // adaptation_field_length(1) + flags(1) + PCR(6)
            int maxPayload = 184 - headerOverhead;

            if (rem < maxPayload) {
                int afLen = 184 - 1 - rem;
                m2tsBuf[7] = (byte) (0x30 | cc); // adaptation + payload
                m2tsBuf[8] = (byte) afLen;
                int afPos = 9;
                if (afLen > 0) {
                    m2tsBuf[afPos++] = (byte) (writePcr ? 0x10 : 0x00);
                    if (writePcr && afLen >= 7) {
                        encodePcr(m2tsBuf, afPos, pcr27m);
                        afPos += 6;
                    }
                    while (afPos < 9 + afLen) {
                        m2tsBuf[afPos++] = (byte) 0xFF;
                    }
                }
                System.arraycopy(pes, pos, m2tsBuf, 8 + 1 + afLen, rem);
                pos += rem;
            } else if (writePcr) {
                m2tsBuf[7] = (byte) (0x30 | cc);
                m2tsBuf[8] = 0x07; // 1 flags + 6 PCR
                m2tsBuf[9] = 0x10; // PCR_flag
                encodePcr(m2tsBuf, 10, pcr27m);
                System.arraycopy(pes, pos, m2tsBuf, 16, 176);
                pos += 176;
            } else {
                m2tsBuf[7] = (byte) (0x10 | cc);
                System.arraycopy(pes, pos, m2tsBuf, 8, 184);
                pos += 184;
            }
            out.write(m2tsBuf, 0, 192);
            first = false;
        }
    }

    private static void encodePcr(byte[] buf, int off, long pcr27m) {
        long base = pcr27m / 300L;
        long ext = pcr27m % 300L;
        buf[off]     = (byte) ((base >> 25) & 0xFF);
        buf[off + 1] = (byte) ((base >> 17) & 0xFF);
        buf[off + 2] = (byte) ((base >> 9) & 0xFF);
        buf[off + 3] = (byte) ((base >> 1) & 0xFF);
        buf[off + 4] = (byte) (((base & 1) << 7) | 0x7E | ((ext >> 8) & 1));
        buf[off + 5] = (byte) (ext & 0xFF);
    }

    private static byte[] buildPat() {
        byte[] s = new byte[16]; // 12 bytes + 4 CRC
        s[0] = 0x00; // table_id PAT
        s[1] = (byte) 0xB0;
        s[2] = 0x0D; // section_length = 13
        s[3] = 0x00; s[4] = 0x01; // transport_stream_id
        s[5] = (byte) 0xC1; // version 0, current_next=1
        s[6] = 0x00; // section_number
        s[7] = 0x00; // last_section_number
        s[8] = 0x00; s[9] = 0x01; // program_number = 1
        s[10] = (byte) (0xE0 | ((PID_PMT >> 8) & 0x1F));
        s[11] = (byte) (PID_PMT & 0xFF);
        int crc = crc32Mpeg2(s, 0, 12);
        s[12] = (byte) ((crc >> 24) & 0xFF);
        s[13] = (byte) ((crc >> 16) & 0xFF);
        s[14] = (byte) ((crc >> 8) & 0xFF);
        s[15] = (byte) (crc & 0xFF);
        return s;
    }

    private static byte[] buildPmt(boolean hasAudio) {
        List<Byte> body = new ArrayList<>();
        body.add((byte) 0x02); // table_id PMT
        int secLen = 9 + 5 + (hasAudio ? 5 : 0) + 4;
        body.add((byte) (0xB0 | ((secLen >> 8) & 0x0F)));
        body.add((byte) (secLen & 0xFF));
        body.add((byte) 0x00); body.add((byte) 0x01); // program_number = 1
        body.add((byte) 0xC1); // version 0, current_next=1
        body.add((byte) 0x00); body.add((byte) 0x00); // section_number, last
        body.add((byte) (0xE0 | ((PID_VIDEO >> 8) & 0x1F)));
        body.add((byte) (PID_VIDEO & 0xFF));
        body.add((byte) 0xF0); body.add((byte) 0x00); // program_info_length = 0

        // Video: H.264
        body.add((byte) 0x1B);
        body.add((byte) (0xE0 | ((PID_VIDEO >> 8) & 0x1F)));
        body.add((byte) (PID_VIDEO & 0xFF));
        body.add((byte) 0xF0); body.add((byte) 0x00);

        if (hasAudio) {
            // Audio: AAC ADTS
            body.add((byte) 0x0F);
            body.add((byte) (0xE0 | ((PID_AUDIO >> 8) & 0x1F)));
            body.add((byte) (PID_AUDIO & 0xFF));
            body.add((byte) 0xF0); body.add((byte) 0x00);
        }

        byte[] s = new byte[body.size() + 4];
        for (int i = 0; i < body.size(); i++) s[i] = body.get(i);
        int crc = crc32Mpeg2(s, 0, body.size());
        s[body.size()]     = (byte) ((crc >> 24) & 0xFF);
        s[body.size() + 1] = (byte) ((crc >> 16) & 0xFF);
        s[body.size() + 2] = (byte) ((crc >> 8) & 0xFF);
        s[body.size() + 3] = (byte) (crc & 0xFF);
        return s;
    }

    private static int crc32Mpeg2(byte[] data, int off, int len) {
        int crc = 0xFFFFFFFF;
        for (int i = off; i < off + len; i++) {
            crc ^= (data[i] & 0xFF) << 24;
            for (int b = 0; b < 8; b++) {
                if ((crc & 0x80000000) != 0) {
                    crc = (crc << 1) ^ 0x04C11DB7;
                } else {
                    crc <<= 1;
                }
            }
        }
        return crc;
    }
}
