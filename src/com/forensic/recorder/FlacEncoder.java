package com.forensic.recorder;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;

/**
 * Pure-Java RFC 9639 lossless FLAC encoder (stereo 16-bit and 24-bit PCM).
 * Uses fixed LPC orders 0..4, optimal stereo decorrelation (L/R, M/S, L/S, R/S),
 * partitioned Golomb-Rice coding, CRC-8/CRC-16, and unencoded PCM MD5.
 */
public class FlacEncoder {
    private static final int BLOCK_SIZE = 4096;

    private static final int[] CRC8_TABLE = new int[256];
    private static final int[] CRC16_TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c8 = i;
            for (int b = 0; b < 8; b++) c8 = ((c8 & 0x80) != 0) ? ((c8 << 1) ^ 0x07) : (c8 << 1);
            CRC8_TABLE[i] = c8 & 0xFF;

            int c16 = i << 8;
            for (int b = 0; b < 8; b++) c16 = ((c16 & 0x8000) != 0) ? ((c16 << 1) ^ 0x8005) : (c16 << 1);
            CRC16_TABLE[i] = c16 & 0xFFFF;
        }
    }

    /**
     * Reads a standard PCM16 or PCM24 stereo WAV file and writes a 100% lossless FLAC stream.
     * Returns false if the WAV is not PCM16/PCM24 stereo (e.g. IEEE_FLOAT_32).
     */
    public static boolean encodeWavToFlac(File wavFile, OutputStream out) throws IOException {
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(wavFile), 65536)) {
            byte[] riff = new byte[12];
            if (readFully(in, riff, 12) < 12) return false;
            if (riff[0] != 'R' || riff[1] != 'I' || riff[2] != 'F' || riff[3] != 'F'
                    || riff[8] != 'W' || riff[9] != 'A' || riff[10] != 'V' || riff[11] != 'E') {
                return false;
            }
            int audioFmt = -1, channels = 0, sampleRate = 0, bitsPerSample = 0;
            long dataBytes = 0, dataOffset = 12;
            byte[] chHdr = new byte[8];
            while (readFully(in, chHdr, 8) == 8) {
                String cid = new String(chHdr, 0, 4);
                long csize = ByteBuffer.wrap(chHdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
                dataOffset += 8;
                if ("fmt ".equals(cid)) {
                    byte[] fb = new byte[(int) csize];
                    if (readFully(in, fb, fb.length) < 16) return false;
                    ByteBuffer bb = ByteBuffer.wrap(fb).order(ByteOrder.LITTLE_ENDIAN);
                    audioFmt = bb.getShort(0) & 0xFFFF;
                    channels = bb.getShort(2) & 0xFFFF;
                    sampleRate = bb.getInt(4);
                    bitsPerSample = bb.getShort(14) & 0xFFFF;
                    if (audioFmt == 0xFFFE && fb.length >= 26) {
                        audioFmt = bb.getShort(24) & 0xFFFF; // SubFormat PCM = 1
                    }
                    dataOffset += csize;
                    if ((csize & 1) != 0) { in.read(); dataOffset++; }
                } else if ("data".equals(cid)) {
                    dataBytes = csize;
                    break;
                } else {
                    long skip = csize + (csize & 1);
                    long skipped = 0;
                    while (skipped < skip) {
                        long s = in.skip(skip - skipped);
                        if (s <= 0) break;
                        skipped += s;
                    }
                    dataOffset += skipped;
                }
            }

            if (audioFmt != 1 || channels != 2 || (bitsPerSample != 16 && bitsPerSample != 24) || dataBytes <= 0) {
                return false;
            }
            int bytesPerSample = bitsPerSample / 8;
            int frameBytes = channels * bytesPerSample;
            long totalSamples = Math.min(dataBytes, Math.max(0L, wavFile.length() - dataOffset)) / frameBytes;

            // Compute MD5 of raw little-endian PCM bytes
            byte[] md5 = new byte[16];
            try {
                MessageDigest md = MessageDigest.getInstance("MD5");
                try (BufferedInputStream mdIn = new BufferedInputStream(new FileInputStream(wavFile), 65536)) {
                    long sk = 0;
                    while (sk < dataOffset) {
                        long s = mdIn.skip(dataOffset - sk);
                        if (s <= 0) break;
                        sk += s;
                    }
                    byte[] tmp = new byte[65536];
                    long rem = totalSamples * frameBytes;
                    while (rem > 0) {
                        int n = mdIn.read(tmp, 0, (int) Math.min(tmp.length, rem));
                        if (n <= 0) break;
                        md.update(tmp, 0, n);
                        rem -= n;
                    }
                    md5 = md.digest();
                }
            } catch (Exception ignored) {}

            BufferedOutputStream bos = new BufferedOutputStream(out, 65536);
            writeHeader(bos, sampleRate, channels, bitsPerSample, totalSamples, md5);

            byte[] rawBuf = new byte[BLOCK_SIZE * frameBytes];
            int[] chL = new int[BLOCK_SIZE];
            int[] chR = new int[BLOCK_SIZE];
            int[] chM = new int[BLOCK_SIZE];
            int[] chS = new int[BLOCK_SIZE];

            long frameNumber = 0;
            long remaining = totalSamples;
            while (remaining > 0) {
                int nFrames = (int) Math.min(BLOCK_SIZE, remaining);
                int need = nFrames * frameBytes;
                int got = readFully(in, rawBuf, need);
                nFrames = got / frameBytes;
                if (nFrames <= 0) break;

                if (bitsPerSample == 16) {
                    for (int i = 0; i < nFrames; i++) {
                        int o = i * 4;
                        int l = (rawBuf[o] & 0xFF) | (rawBuf[o + 1] << 8);
                        int r = (rawBuf[o + 2] & 0xFF) | (rawBuf[o + 3] << 8);
                        chL[i] = l;
                        chR[i] = r;
                        chM[i] = (l + r) >> 1;
                        chS[i] = l - r;
                    }
                } else {
                    for (int i = 0; i < nFrames; i++) {
                        int o = i * 6;
                        int l = (rawBuf[o] & 0xFF) | ((rawBuf[o + 1] & 0xFF) << 8) | (rawBuf[o + 2] << 16);
                        int r = (rawBuf[o + 3] & 0xFF) | ((rawBuf[o + 4] & 0xFF) << 8) | (rawBuf[o + 5] << 16);
                        chL[i] = l;
                        chR[i] = r;
                        chM[i] = (l + r) >> 1;
                        chS[i] = l - r;
                    }
                }

                // Encode all 4 stereo channel assignments and pick the smallest!
                // 0: Independent (L, R) -> code 1
                // 1: Left-Side (L, S)   -> code 8
                // 2: Right-Side (S, R)  -> code 9
                // 3: Mid-Side (M, S)    -> code 10
                SubframeEnc encL = encodeSubframe(chL, nFrames, bitsPerSample);
                SubframeEnc encR = encodeSubframe(chR, nFrames, bitsPerSample);
                SubframeEnc encS = encodeSubframe(chS, nFrames, bitsPerSample + 1);
                SubframeEnc encM = encodeSubframe(chM, nFrames, bitsPerSample);

                int szInd = encL.bitLen + encR.bitLen;
                int szLS  = encL.bitLen + encS.bitLen;
                int szRS  = encS.bitLen + encR.bitLen;
                int szMS  = encM.bitLen + encS.bitLen;

                int chAssign = 1; // independent stereo
                SubframeEnc s0 = encL, s1 = encR;
                int best = szInd;
                if (szLS < best) { best = szLS; chAssign = 8; s0 = encL; s1 = encS; }
                if (szRS < best) { best = szRS; chAssign = 9; s0 = encS; s1 = encR; }
                if (szMS < best) { best = szMS; chAssign = 10; s0 = encM; s1 = encS; }

                writeFrame(bos, sampleRate, bitsPerSample, nFrames, frameNumber, chAssign, s0, s1);
                frameNumber++;
                remaining -= nFrames;
            }
            bos.flush();
            return true;
        }
    }

    private static void writeHeader(OutputStream out, int sr, int ch, int bps, long totalSamples, byte[] md5) throws IOException {
        out.write(new byte[]{'f', 'L', 'a', 'C'});
        // Last metadata block (1) | type STREAMINFO (0) = 0x80, length = 34
        out.write(0x80);
        out.write(0x00); out.write(0x00); out.write(0x22);

        BitBuf b = new BitBuf();
        b.writeBits(BLOCK_SIZE, 16); // min block size
        b.writeBits(BLOCK_SIZE, 16); // max block size
        b.writeBits(0, 24);          // min frame size (unknown)
        b.writeBits(0, 24);          // max frame size (unknown)
        b.writeBits(sr, 20);
        b.writeBits(ch - 1, 3);
        b.writeBits(bps - 1, 5);
        b.writeBits((int) ((totalSamples >>> 32) & 0xF), 4);
        b.writeBits((int) (totalSamples & 0xFFFFFFFFL), 32);
        byte[] info = b.toByteArray();
        out.write(info);
        out.write(md5, 0, 16);
    }

    private static void writeFrame(OutputStream out, int sr, int bps, int nFrames, long frameNumber,
                                   int chAssign, SubframeEnc s0, SubframeEnc s1) throws IOException {
        BitBuf hdr = new BitBuf();
        hdr.writeBits(0x3FFE, 14); // sync code
        hdr.writeBits(0, 1);       // reserved
        hdr.writeBits(0, 1);       // fixed block size strategy

        int bsCode = (nFrames == 4096) ? 12 : 7; // 12=4096, 7=16-bit (n-1) at end of header
        hdr.writeBits(bsCode, 4);

        int srCode;
        if (sr == 48000) srCode = 10;
        else if (sr == 96000) srCode = 11;
        else if (sr == 44100) srCode = 9;
        else srCode = 13; // 16-bit Hz at end of header
        hdr.writeBits(srCode, 4);

        hdr.writeBits(chAssign, 4);
        int bpsCode = (bps == 16) ? 4 : 6; // 4=16-bit, 6=24-bit
        hdr.writeBits(bpsCode, 3);
        hdr.writeBits(0, 1); // reserved

        writeUtf8(hdr, frameNumber);
        if (bsCode == 7) hdr.writeBits(nFrames - 1, 16);
        if (srCode == 13) hdr.writeBits(sr, 16);

        byte[] hdrBytes = hdr.toByteArray();
        int crc8 = calcCrc8(hdrBytes);

        BitBuf frame = new BitBuf();
        for (byte b : hdrBytes) frame.writeBits(b & 0xFF, 8);
        frame.writeBits(crc8, 8);
        frame.append(s0.buf);
        frame.append(s1.buf);
        frame.alignToByte();

        byte[] frameBytes = frame.toByteArray();
        int crc16 = calcCrc16(frameBytes);
        out.write(frameBytes);
        out.write((crc16 >>> 8) & 0xFF);
        out.write(crc16 & 0xFF);
    }

    private static class SubframeEnc {
        final BitBuf buf;
        final int bitLen;
        SubframeEnc(BitBuf buf) { this.buf = buf; this.bitLen = buf.bitLength(); }
    }

    private static SubframeEnc encodeSubframe(int[] samples, int n, int bps) {
        // Check CONSTANT subframe
        boolean allSame = true;
        int first = samples[0];
        for (int i = 1; i < n; i++) {
            if (samples[i] != first) { allSame = false; break; }
        }
        if (allSame) {
            BitBuf b = new BitBuf();
            b.writeBits(0, 1);     // zero pad
            b.writeBits(0, 6);     // CONSTANT
            b.writeBits(0, 1);     // no wasted bits
            b.writeSigned(first, bps);
            return new SubframeEnc(b);
        }

        // Try Fixed LPC orders 0..4 and pick lowest residual bit cost
        int maxOrder = Math.min(4, n);
        int bestOrder = 0;
        long bestAbsSum = Long.MAX_VALUE;
        int[] bestRes = new int[n];
        int[] tmpRes = new int[n];

        for (int ord = 0; ord <= maxOrder; ord++) {
            long sum = computeFixedResidual(samples, n, ord, tmpRes);
            if (sum < bestAbsSum) {
                bestAbsSum = sum;
                bestOrder = ord;
                System.arraycopy(tmpRes, 0, bestRes, 0, n);
            }
        }

        // Encode best FIXED subframe
        BitBuf fixed = new BitBuf();
        fixed.writeBits(0, 1);                  // zero pad
        fixed.writeBits(8 + bestOrder, 6);      // FIXED order 0..4
        fixed.writeBits(0, 1);                  // no wasted bits
        for (int i = 0; i < bestOrder; i++) {
            fixed.writeSigned(samples[i], bps);
        }
        encodeResidualRice(fixed, bestRes, n, bestOrder);

        // Compare against VERBATIM (in case signal is pure white noise)
        int verbatimBits = 8 + n * bps;
        if (fixed.bitLength() <= verbatimBits) {
            return new SubframeEnc(fixed);
        }
        BitBuf verb = new BitBuf();
        verb.writeBits(0, 1);
        verb.writeBits(1, 6); // VERBATIM
        verb.writeBits(0, 1);
        for (int i = 0; i < n; i++) verb.writeSigned(samples[i], bps);
        return new SubframeEnc(verb);
    }

    private static long computeFixedResidual(int[] s, int n, int ord, int[] res) {
        long sum = 0;
        switch (ord) {
            case 0:
                for (int i = 0; i < n; i++) { res[i] = s[i]; sum += Math.abs((long) res[i]); }
                break;
            case 1:
                for (int i = 1; i < n; i++) { res[i] = s[i] - s[i - 1]; sum += Math.abs((long) res[i]); }
                break;
            case 2:
                for (int i = 2; i < n; i++) { res[i] = s[i] - 2 * s[i - 1] + s[i - 2]; sum += Math.abs((long) res[i]); }
                break;
            case 3:
                for (int i = 3; i < n; i++) { res[i] = s[i] - 3 * s[i - 1] + 3 * s[i - 2] - s[i - 3]; sum += Math.abs((long) res[i]); }
                break;
            case 4:
                for (int i = 4; i < n; i++) { res[i] = s[i] - 4 * s[i - 1] + 6 * s[i - 2] - 4 * s[i - 3] + s[i - 4]; sum += Math.abs((long) res[i]); }
                break;
        }
        return sum;
    }

    private static void encodeResidualRice(BitBuf out, int[] res, int n, int ord) {
        // Choose partition order p (0..4) such that (n % (1<<p) == 0) and (n >> p) > ord
        int maxP = 0;
        for (int p = 1; p <= 4; p++) {
            int parts = 1 << p;
            if ((n % parts) == 0 && (n / parts) > ord) maxP = p;
        }

        int bestP = 0;
        long bestBits = Long.MAX_VALUE;
        int[] bestK = null;
        boolean bestUseRice2 = false;

        for (int p = 0; p <= maxP; p++) {
            int parts = 1 << p;
            int partLen = n / parts;
            int[] ks = new int[parts];
            boolean needRice2 = false;
            long bits = 6; // method(2) + order(4)

            for (int part = 0; part < parts; part++) {
                int start = (part == 0) ? ord : part * partLen;
                int end = (part + 1) * partLen;
                int cnt = end - start;
                long uSum = 0;
                int maxU = 0;
                for (int i = start; i < end; i++) {
                    int r = res[i];
                    int u = (r >= 0) ? (r << 1) : ((-r << 1) - 1);
                    uSum += u;
                    if (u > maxU) maxU = u;
                }
                int k = 0;
                if (cnt > 0 && uSum > cnt) {
                    long mean = uSum / cnt;
                    while ((1L << k) < mean && k < 30) k++;
                }
                // Guard against huge unary quotients
                while ((maxU >>> k) > 1024 && k < 30) k++;
                if (k >= 15) needRice2 = true;
                ks[part] = k;

                long pBits = needRice2 ? 5 : 4;
                for (int i = start; i < end; i++) {
                    int r = res[i];
                    int u = (r >= 0) ? (r << 1) : ((-r << 1) - 1);
                    pBits += (u >>> k) + 1 + k;
                }
                bits += pBits;
            }
            if (bits < bestBits) {
                bestBits = bits;
                bestP = p;
                bestK = ks;
                bestUseRice2 = needRice2;
            }
        }

        out.writeBits(bestUseRice2 ? 1 : 0, 2); // 0=RICE(4-bit param), 1=RICE2(5-bit param)
        out.writeBits(bestP, 4);
        int parts = 1 << bestP;
        int partLen = n / parts;
        int paramBits = bestUseRice2 ? 5 : 4;

        for (int part = 0; part < parts; part++) {
            int start = (part == 0) ? ord : part * partLen;
            int end = (part + 1) * partLen;
            int k = bestK[part];
            out.writeBits(k, paramBits);
            int mask = (k == 0) ? 0 : ((1 << k) - 1);
            for (int i = start; i < end; i++) {
                int r = res[i];
                int u = (r >= 0) ? (r << 1) : ((-r << 1) - 1);
                int q = u >>> k;
                out.writeUnary(q);
                if (k > 0) out.writeBits(u & mask, k);
            }
        }
    }

    private static void writeUtf8(BitBuf b, long v) {
        if (v < 0x80) {
            b.writeBits((int) v, 8);
        } else if (v < 0x800) {
            b.writeBits((int) (0xC0 | (v >>> 6)), 8);
            b.writeBits((int) (0x80 | (v & 0x3F)), 8);
        } else if (v < 0x10000) {
            b.writeBits((int) (0xE0 | (v >>> 12)), 8);
            b.writeBits((int) (0x80 | ((v >>> 6) & 0x3F)), 8);
            b.writeBits((int) (0x80 | (v & 0x3F)), 8);
        } else if (v < 0x200000) {
            b.writeBits((int) (0xF0 | (v >>> 18)), 8);
            b.writeBits((int) (0x80 | ((v >>> 12) & 0x3F)), 8);
            b.writeBits((int) (0x80 | ((v >>> 6) & 0x3F)), 8);
            b.writeBits((int) (0x80 | (v & 0x3F)), 8);
        } else {
            b.writeBits((int) (0xF8 | (v >>> 24)), 8);
            b.writeBits((int) (0x80 | ((v >>> 18) & 0x3F)), 8);
            b.writeBits((int) (0x80 | ((v >>> 12) & 0x3F)), 8);
            b.writeBits((int) (0x80 | ((v >>> 6) & 0x3F)), 8);
            b.writeBits((int) (0x80 | (v & 0x3F)), 8);
        }
    }

    private static int calcCrc8(byte[] data) {
        int crc = 0;
        for (byte b : data) crc = CRC8_TABLE[(crc ^ (b & 0xFF)) & 0xFF];
        return crc & 0xFF;
    }

    private static int calcCrc16(byte[] data) {
        int crc = 0;
        for (byte b : data) crc = ((crc << 8) ^ CRC16_TABLE[((crc >>> 8) ^ (b & 0xFF)) & 0xFF]) & 0xFFFF;
        return crc & 0xFFFF;
    }

    private static int readFully(BufferedInputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) break;
            off += n;
        }
        return off;
    }

    private static final class BitBuf {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
        private int cur = 0;
        private int bits = 0;

        int bitLength() { return bytes.size() * 8 + bits; }

        void writeBits(int val, int count) {
            if (count <= 0) return;
            for (int i = count - 1; i >= 0; i--) {
                cur = (cur << 1) | ((val >>> i) & 1);
                bits++;
                if (bits == 8) {
                    bytes.write(cur);
                    cur = 0;
                    bits = 0;
                }
            }
        }

        void writeSigned(int val, int count) {
            writeBits(val, count);
        }

        void writeUnary(int zeros) {
            while (zeros >= 8) {
                writeBits(0, 8);
                zeros -= 8;
            }
            if (zeros > 0) writeBits(0, zeros);
            writeBits(1, 1);
        }

        void append(BitBuf other) {
            byte[] arr = other.bytes.toByteArray();
            if (bits == 0) {
                bytes.write(arr, 0, arr.length);
            } else {
                for (byte b : arr) writeBits(b & 0xFF, 8);
            }
            if (other.bits > 0) writeBits(other.cur, other.bits);
        }

        void alignToByte() {
            if (bits > 0) {
                bytes.write(cur << (8 - bits));
                cur = 0;
                bits = 0;
            }
        }

        byte[] toByteArray() {
            alignToByte();
            return bytes.toByteArray();
        }
    }
}
