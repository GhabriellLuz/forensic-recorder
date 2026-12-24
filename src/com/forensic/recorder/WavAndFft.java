package com.forensic.recorder;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public class WavAndFft {
    public static final int FFT_N = 1024;
    private static final float[] HANN = new float[FFT_N];
    static {
        for (int i = 0; i < FFT_N; i++) {
            HANN[i] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (FFT_N - 1))));
        }
    }

    public static float[] compute64BinsDb(float[] mono) {
        float[] re = new float[FFT_N];
        float[] im = new float[FFT_N];
        int cnt = Math.min(mono.length, FFT_N);
        for (int i = 0; i < cnt; i++) re[i] = mono[i] * HANN[i];

        for (int i = 1, j = 0; i < FFT_N; i++) {
            int bit = FFT_N >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float tr = re[i]; re[i] = re[j]; re[j] = tr;
                float ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= FFT_N; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            float wlenRe = (float) Math.cos(ang), wlenIm = (float) Math.sin(ang);
            int half = len >> 1;
            for (int i = 0; i < FFT_N; i += len) {
                float wRe = 1f, wIm = 0f;
                for (int k = 0; k < half; k++) {
                    float uRe = re[i + k], uIm = im[i + k];
                    float vRe = re[i + k + half] * wRe - im[i + k + half] * wIm;
                    float vIm = re[i + k + half] * wIm + im[i + k + half] * wRe;
                    re[i + k] = uRe + vRe; im[i + k] = uIm + vIm;
                    re[i + k + half] = uRe - vRe; im[i + k + half] = uIm - vIm;
                    float nwRe = wRe * wlenRe - wIm * wlenIm;
                    wIm = wRe * wlenIm + wIm * wlenRe; wRe = nwRe;
                }
            }
        }
        float[] out = new float[64];
        int step = (FFT_N / 2) / 64;
        for (int b = 0; b < 64; b++) {
            float maxM = 1e-7f;
            for (int k = b * step; k < (b + 1) * step; k++) {
                float m = (float) Math.sqrt(re[k] * re[k] + im[k] * im[k]) / (FFT_N / 2f);
                if (m > maxM) maxM = m;
            }
            float db = (float) (20.0 * Math.log10(maxM));
            out[b] = Math.max(-105f, Math.min(0f, db));
        }
        return out;
    }

    public static class WavWriter {
        private final File file;
        private final int sr, ch, bits;
        private final short fmt;
        private final BufferedOutputStream out;
        public long dataBytes = 0;

        public WavWriter(File file, int sr, int ch, int bitsPerSample, boolean isFloat32) throws IOException {
            this.file = file;
            this.sr = sr;
            this.ch = ch;
            this.bits = isFloat32 ? 32 : bitsPerSample;
            this.fmt = (short) (isFloat32 ? 3 : 1);
            this.out = new BufferedOutputStream(new FileOutputStream(file), 65536);
            out.write(buildHeader(0));
        }

        private byte[] buildHeader(long dataSize) {
            long byteRate = (long) sr * ch * (bits / 8);
            short blockAlign = (short) (ch * (bits / 8));
            int riffSize = (int) Math.min(36L + dataSize, 0xFFFFFFFFL);
            int dSize = (int) Math.min(dataSize, 0xFFFFFFFFL);
            ByteBuffer bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            bb.put("RIFF".getBytes(StandardCharsets.US_ASCII));
            bb.putInt(riffSize);
            bb.put("WAVE".getBytes(StandardCharsets.US_ASCII));
            bb.put("fmt ".getBytes(StandardCharsets.US_ASCII));
            bb.putInt(16);
            bb.putShort(fmt);
            bb.putShort((short) ch);
            bb.putInt(sr);
            bb.putInt((int) byteRate);
            bb.putShort(blockAlign);
            bb.putShort((short) bits);
            bb.put("data".getBytes(StandardCharsets.US_ASCII));
            bb.putInt(dSize);
            return bb.array();
        }

        public void writeFloat(float[] samples, int count) throws IOException {
            ByteBuffer bb = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count; i++) bb.putFloat(samples[i]);
            byte[] b = bb.array();
            out.write(b);
            dataBytes += b.length;
        }

        public void writePcm16(short[] samples, int count) throws IOException {
            ByteBuffer bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count; i++) bb.putShort(samples[i]);
            byte[] b = bb.array();
            out.write(b);
            dataBytes += b.length;
        }

        public void writePcm24(byte[] rawBytes, int count) throws IOException {
            out.write(rawBytes, 0, count);
            dataBytes += count;
        }

        public String closeAndSha256() {
            try {
                out.flush();
                out.close();
                try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                    raf.seek(0);
                    raf.write(buildHeader(dataBytes));
                }
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (FileInputStream fis = new FileInputStream(file)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = fis.read(buf)) > 0) md.update(buf, 0, n);
                }
                byte[] dig = md.digest();
                StringBuilder sb = new StringBuilder();
                for (byte b : dig) sb.append(String.format("%02x", b));
                return sb.toString();
            } catch (Exception e) {
                return "error";
            }
        }
    }
}
