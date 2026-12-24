package com.forensic.recorder;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MicrophoneInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class MainActivity extends Activity {
    private static final int BG = 0xFF0D1017;
    private static final int CARD = 0xFF161B26;
    private static final int CYAN = 0xFF22D3EE;
    private static final int ORANGE = 0xFFFB923C;
    private static final int GREEN = 0xFF34D399;
    private static final int PURPLE = 0xFFA78BFA;
    private static final int RED = 0xFFEF4444;
    private static final int TEXT = 0xFFE6EAF2;
    private static final int MUTED = 0xFF94A3B8;

    private static final String[] SOURCES = {"CAMCORDER", "MIC", "UNPROCESSED"};
    private static final String[] FORMATS = {"PCM16", "PCM24", "Float32"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int currentTab = 0;
    private int reqSr = 48000;
    private int srcIdx = 0; // Default CAMCORDER (or UNPROCESSED if natively supported)
    private int fmtIdx = 0; // Default PCM16 -> lossless FLAC inside ZIP!
    private boolean reqProx = false, reqGps = true;

    private LinearLayout contentContainer;
    private TextView timerTv, statusTv, sensorsTv, clipTv, stereoTv;
    private Button recBtn, srBtn, fmtBtn, srcBtn;
    private CheckBox cbProx, cbGps;
    private LiveAudioCanvas liveCanvas;
    private boolean wasRecording = false;

    private final Runnable uiTick = new Runnable() {
        @Override
        public void run() {
            if (currentTab == 0 && timerTv != null) {
                boolean rec = ForensicService.isRecording;
                double t = ForensicService.elapsedSec;
                int m = (int) (t / 60);
                double s = t - m * 60;
                timerTv.setText(String.format(Locale.US, "%02d:%04.1f", m, s));
                timerTv.setTextColor(rec ? CYAN : TEXT);
                statusTv.setText(ForensicService.statusText);
                recBtn.setText(rec ? "■ PARAR GRAVAÇÃO" : "● INICIAR GRAVAÇÃO");
                recBtn.setBackgroundColor(rec ? RED : CYAN);
                clipTv.setText(String.format(Locale.US, "L: %.1f dBFS  |  R: %.1f dBFS  |  Clip: %d",
                        ForensicService.rmsL, ForensicService.rmsR, ForensicService.clippedSamples));
                if (rec) {
                    if (ForensicService.isTrueStereo) {
                        stereoTv.setText(String.format(Locale.US,
                                "✓ ESTÉREO REAL (2 mics)  |  Δ L−R: %+.1f dB  |  Side: %.1f dBFS",
                                ForensicService.stereoDeltaDb, ForensicService.stereoDiffDb));
                        stereoTv.setTextColor(GREEN);
                    } else {
                        stereoTv.setText("⚠ MONO DUPLICADO (L == R)  |  Tente fonte CAMCORDER ou MIC");
                        stereoTv.setTextColor(ORANGE);
                    }
                } else {
                    stereoTv.setText("Estéreo: aguardando gravação (" + SOURCES[srcIdx] + ")");
                    stereoTv.setTextColor(MUTED);
                }
                String proxStr = rec
                        ? (ForensicService.proximityActive
                            ? (ForensicService.proxCm >= 0 ? String.format(Locale.US, "%.1f cm", ForensicService.proxCm) : "ON")
                            : "OFF (22kHz limpo)")
                        : (reqProx ? "ON" : "OFF (22kHz limpo)");
                sensorsTv.setText(String.format(Locale.US,
                        "Azimute: %.1f°  |  Pitch/Roll: %.0f°/%.0f°\n" +
                        "Accel: %.2f m/s²  |  Mag: %.1f µT  |  Eventos: %d\n" +
                        "Luz: %s  |  Prox: %s  |  Pressão: %s",
                        ForensicService.azimuthDeg, ForensicService.pitchDeg, ForensicService.rollDeg,
                        ForensicService.accelMag, ForensicService.magUt, ForensicService.sensorEvents,
                        ForensicService.lightLux >= 0 ? String.format(Locale.US, "%.0f lx", ForensicService.lightLux) : "N/D",
                        proxStr,
                        ForensicService.pressureHpa >= 0 ? String.format(Locale.US, "%.1f hPa", ForensicService.pressureHpa) : "N/D"
                ));
                if (liveCanvas != null) {
                    if (rec) liveCanvas.pushSpectrum(ForensicService.spectrumBins);
                    liveCanvas.invalidate();
                }
                srBtn.setEnabled(!rec); fmtBtn.setEnabled(!rec); srcBtn.setEnabled(!rec);
                cbProx.setEnabled(!rec); cbGps.setEnabled(!rec);
                wasRecording = rec;
            }
            handler.postDelayed(this, 80);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        boolean suppUnproc = am != null && "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        srcIdx = suppUnproc ? 2 : 0; // UNPROCESSED if natively supported, else CAMCORDER (true stereo)

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setBackgroundColor(CARD);
        header.setPadding(dp(16), dp(14), dp(16), dp(12));
        header.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("ForensicRecorder v1.3");
        title.setTextColor(CYAN);
        title.setTextSize(20);
        title.setTypeface(null, Typeface.BOLD);
        TextView sub = new TextView(this);
        sub.setText(Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE);
        sub.setTextColor(MUTED);
        sub.setTextSize(12);
        header.addView(title);
        header.addView(sub);
        root.addView(header);

        // Tab Bar
        LinearLayout tabs = new LinearLayout(this);
        tabs.setBackgroundColor(CARD);
        tabs.setPadding(dp(8), 0, dp(8), dp(8));
        String[] names = {"Gravar", "Sessões (ZIP)", "Diagnóstico"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Button tb = new Button(this);
            tb.setText(names[i]);
            tb.setTextSize(12);
            tb.setTextColor(TEXT);
            tb.setBackgroundColor(0xFF1F2737);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
            lp.setMargins(dp(4), 0, dp(4), 0);
            tb.setLayoutParams(lp);
            tb.setOnClickListener(v -> showTab(idx));
            tabs.addView(tb);
        }
        root.addView(tabs);

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1f));
        contentContainer = new LinearLayout(this);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        contentContainer.setPadding(dp(14), dp(14), dp(14), dp(20));
        scroll.addView(contentContainer);
        root.addView(scroll);

        setContentView(root);
        showTab(0);
    }

    @Override protected void onResume() { super.onResume(); handler.post(uiTick); }
    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(uiTick); }

    private void showTab(int tab) {
        currentTab = tab;
        contentContainer.removeAllViews();
        if (tab == 0) buildRecordTab();
        else if (tab == 1) buildSessionsTab();
        else buildDiagnosticsTab();
    }

    private void buildRecordTab() {
        LinearLayout card = makeCard();
        timerTv = new TextView(this);
        timerTv.setText("00:00.0");
        timerTv.setTextSize(38);
        timerTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timerTv.setTextColor(TEXT);
        timerTv.setGravity(Gravity.CENTER);
        card.addView(timerTv);

        statusTv = new TextView(this);
        statusTv.setText(ForensicService.statusText);
        statusTv.setTextColor(MUTED);
        statusTv.setTextSize(12);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setPadding(0, dp(4), 0, dp(12));
        card.addView(statusTv);

        recBtn = new Button(this);
        recBtn.setText("● INICIAR GRAVAÇÃO");
        recBtn.setTextColor(BG);
        recBtn.setTypeface(null, Typeface.BOLD);
        recBtn.setBackgroundColor(CYAN);
        recBtn.setOnClickListener(v -> {
            if (ForensicService.isRecording) {
                Intent i = new Intent(this, ForensicService.class);
                i.setAction(ForensicService.ACTION_STOP);
                startService(i);
            } else {
                if (liveCanvas != null) liveCanvas.clearHistory();
                requestPermsAndStart();
            }
        });
        card.addView(recBtn);

        LinearLayout opts = new LinearLayout(this);
        opts.setPadding(0, dp(10), 0, 0);
        srcBtn = new Button(this);
        srcBtn.setText(SOURCES[srcIdx]);
        srcBtn.setTextSize(11);
        srcBtn.setTextColor(CYAN); srcBtn.setBackgroundColor(0xFF232C3F);
        srcBtn.setOnClickListener(v -> {
            srcIdx = (srcIdx + 1) % SOURCES.length;
            srcBtn.setText(SOURCES[srcIdx]);
        });
        srBtn = new Button(this);
        srBtn.setText((reqSr / 1000) + " kHz");
        srBtn.setTextSize(11);
        srBtn.setTextColor(TEXT); srBtn.setBackgroundColor(0xFF232C3F);
        srBtn.setOnClickListener(v -> { reqSr = (reqSr == 48000) ? 96000 : 48000; srBtn.setText((reqSr / 1000) + " kHz"); });
        fmtBtn = new Button(this);
        fmtBtn.setText(FORMATS[fmtIdx]);
        fmtBtn.setTextSize(11);
        fmtBtn.setTextColor(TEXT); fmtBtn.setBackgroundColor(0xFF232C3F);
        fmtBtn.setOnClickListener(v -> {
            fmtIdx = (fmtIdx + 1) % FORMATS.length;
            fmtBtn.setText(FORMATS[fmtIdx]);
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, dp(38), 1.4f);
        slp.setMargins(dp(2), 0, dp(2), 0);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        blp.setMargins(dp(2), 0, dp(2), 0);
        opts.addView(srcBtn, slp); opts.addView(srBtn, blp); opts.addView(fmtBtn, blp);
        card.addView(opts);

        LinearLayout cbs = new LinearLayout(this);
        cbs.setPadding(0, dp(6), 0, 0);
        cbProx = new CheckBox(this);
        cbProx.setText("Proximidade (liga 22 kHz)");
        cbProx.setTextSize(12);
        cbProx.setTextColor(TEXT);
        cbProx.setChecked(reqProx);
        cbProx.setOnCheckedChangeListener((b, ch) -> reqProx = ch);
        cbGps = new CheckBox(this);
        cbGps.setText("GPS inicial");
        cbGps.setTextSize(12);
        cbGps.setTextColor(TEXT);
        cbGps.setChecked(reqGps);
        cbGps.setOnCheckedChangeListener((b, ch) -> reqGps = ch);
        cbs.addView(cbProx); cbs.addView(cbGps);
        card.addView(cbs);
        contentContainer.addView(card);

        // Live VU + Waterfall Card
        LinearLayout vCard = makeCard();
        TextView vh = new TextView(this);
        vh.setText("VU ESTÉREO & ESPECTROGRAMA AO VIVO (0 – Nyquist)");
        vh.setTextColor(MUTED); vh.setTextSize(11); vh.setTypeface(null, Typeface.BOLD);
        vCard.addView(vh);

        clipTv = new TextView(this);
        clipTv.setTextColor(CYAN); clipTv.setTextSize(11); clipTv.setTypeface(Typeface.MONOSPACE);
        clipTv.setPadding(0, dp(4), 0, dp(2));
        vCard.addView(clipTv);

        stereoTv = new TextView(this);
        stereoTv.setTextColor(MUTED); stereoTv.setTextSize(11); stereoTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        stereoTv.setPadding(0, 0, 0, dp(6));
        vCard.addView(stereoTv);

        liveCanvas = new LiveAudioCanvas(this);
        liveCanvas.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(170)));
        vCard.addView(liveCanvas);
        contentContainer.addView(vCard);

        // Live Sensors Card
        LinearLayout sCard = makeCard();
        TextView sh = new TextView(this);
        sh.setText("SENSORES SINCRONIZADOS (elapsedRealtimeNanos)");
        sh.setTextColor(MUTED); sh.setTextSize(11); sh.setTypeface(null, Typeface.BOLD);
        sCard.addView(sh);
        sensorsTv = new TextView(this);
        sensorsTv.setTextColor(TEXT); sensorsTv.setTextSize(12); sensorsTv.setTypeface(Typeface.MONOSPACE);
        sensorsTv.setPadding(0, dp(6), 0, 0);
        sCard.addView(sensorsTv);
        contentContainer.addView(sCard);
    }

    private void buildSessionsTab() {
        File root = new File(getFilesDir(), "sessions");
        File[] dirs = root.exists() ? root.listFiles() : null;
        if (dirs == null || dirs.length == 0) {
            TextView tv = new TextView(this);
            tv.setText("Nenhuma sessão gravada ainda. Use a aba 'Gravar'.");
            tv.setTextColor(MUTED); tv.setPadding(0, dp(30), 0, 0); tv.setGravity(Gravity.CENTER);
            contentContainer.addView(tv);
            return;
        }
        Arrays.sort(dirs, Comparator.comparing(File::getName).reversed());
        for (File d : dirs) {
            if (!d.isDirectory()) continue;
            LinearLayout c = makeCard();
            String info = d.getName();
            long bytes = 0;
            File[] fs = d.listFiles();
            if (fs != null) for (File f : fs) bytes += f.length();
            try {
                File mf = new File(d, "meta.json");
                if (mf.exists()) {
                    byte[] raw = new byte[(int) mf.length()];
                    try (FileInputStream fis = new FileInputStream(mf)) { fis.read(raw); }
                    JSONObject j = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                    String stTag = j.has("stereo_verified")
                            ? (j.optBoolean("stereo_verified") ? "Estéreo REAL" : "Mono dup.")
                            : "Estéreo N/D";
                    info = String.format(Locale.US, "%s\n%.1f s · %d kHz · %s · %s · %s\n%.2f MB · SHA-256: %s…",
                            d.getName(), j.optDouble("duration_sec"), j.optInt("sample_rate") / 1000,
                            j.optString("audio_format"), j.optString("audio_source"), stTag,
                            bytes / 1048576.0, j.optString("audio_sha256").substring(0, Math.min(14, j.optString("audio_sha256").length())));
                }
            } catch (Exception ignored) {}

            TextView tv = new TextView(this);
            tv.setText(info); tv.setTextColor(TEXT); tv.setTextSize(12); tv.setTypeface(Typeface.MONOSPACE);
            c.addView(tv);

            LinearLayout row1 = new LinearLayout(this);
            row1.setPadding(0, dp(8), 0, 0);
            Button saveBtn = new Button(this);
            saveBtn.setText("Salvar ZIP"); saveBtn.setTextSize(11.5f); saveBtn.setTextColor(BG); saveBtn.setBackgroundColor(GREEN);
            saveBtn.setOnClickListener(v -> saveSessionZipToDownloads(d, saveBtn));
            Button exp = new Button(this);
            exp.setText("Enviar ZIP"); exp.setTextSize(11.5f); exp.setTextColor(BG); exp.setBackgroundColor(CYAN);
            exp.setOnClickListener(v -> shareSessionZip(d));

            LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, dp(38), 1.15f);
            LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, dp(38), 1.0f);
            p2.setMargins(dp(6), 0, 0, 0);
            row1.addView(saveBtn, p1);
            row1.addView(exp, p2);
            c.addView(row1);

            LinearLayout row2 = new LinearLayout(this);
            row2.setPadding(0, dp(6), 0, 0);
            Button promptBtn = new Button(this);
            promptBtn.setText("Copiar Prompt"); promptBtn.setTextSize(11.5f); promptBtn.setTextColor(BG); promptBtn.setBackgroundColor(PURPLE);
            promptBtn.setOnClickListener(v -> copySessionPrompt(d, promptBtn));
            Button del = new Button(this);
            del.setText("Excluir"); del.setTextSize(11.5f); del.setTextColor(TEXT); del.setBackgroundColor(RED);
            del.setOnClickListener(v -> { deleteRec(d); showTab(1); });

            LinearLayout.LayoutParams p3 = new LinearLayout.LayoutParams(0, dp(36), 1.5f);
            LinearLayout.LayoutParams p4 = new LinearLayout.LayoutParams(0, dp(36), 0.7f);
            p4.setMargins(dp(6), 0, 0, 0);
            row2.addView(promptBtn, p3);
            row2.addView(del, p4);
            c.addView(row2);
            contentContainer.addView(c);
        }
    }

    private void buildDiagnosticsTab() {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        SensorManager sm = (SensorManager) getSystemService(SENSOR_SERVICE);

        LinearLayout c1 = makeCard();
        StringBuilder sb = new StringBuilder();
        sb.append("APARELHO & ÁUDIO NATIVO\n");
        sb.append("Modelo: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("UNPROCESSED: ").append("true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)) ? "SIM (Nativo)" : "NÃO (Fallback)").append("\n");
        sb.append("Taxa/Buffer Nativo: ").append(am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)).append(" Hz / ")
          .append(am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)).append(" fr\n\n");
        sb.append("FORMATOS SUPORTADOS (Estéreo):\n");
        int[] srs = {48000, 96000};
        for (int sr : srs) {
            boolean fOk = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT) > 0;
            boolean pOk = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT) > 0;
            sb.append(String.format(Locale.US, " • %d kHz Float32: %s | PCM16: %s\n", sr / 1000, fOk ? "OK" : "NÃO", pOk ? "OK" : "NÃO"));
        }
        TextView t1 = new TextView(this); t1.setText(sb.toString()); t1.setTextColor(TEXT); t1.setTextSize(12); t1.setTypeface(Typeface.MONOSPACE);
        c1.addView(t1);
        contentContainer.addView(c1);

        LinearLayout c2 = makeCard();
        StringBuilder msb = new StringBuilder("MICROFONES FÍSICOS (getMicrophones):\n");
        try {
            List<MicrophoneInfo> mics = am.getMicrophones();
            for (MicrophoneInfo m : mics) {
                MicrophoneInfo.Coordinate3F p = m.getPosition();
                String pos = (p == MicrophoneInfo.POSITION_UNKNOWN) ? "N/D"
                        : String.format(Locale.US, "(%.3f, %.3f, %.3f) m", p.x, p.y, p.z);
                msb.append(String.format(Locale.US, " • #%d %s | pos=%s | dir=%d\n", m.getId(), m.getDescription(), pos, m.getDirectionality()));
            }
        } catch (Exception e) { msb.append(" Indisponível no HAL.\n"); }
        TextView t2 = new TextView(this); t2.setText(msb.toString()); t2.setTextColor(CYAN); t2.setTextSize(11.5f); t2.setTypeface(Typeface.MONOSPACE);
        c2.addView(t2);
        contentContainer.addView(c2);

        LinearLayout c3 = makeCard();
        StringBuilder ssb = new StringBuilder("SENSORES FORENSES DISPONÍVEIS:\n");
        int[] types = {Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_MAGNETIC_FIELD,
                Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_LIGHT, Sensor.TYPE_PROXIMITY, Sensor.TYPE_PRESSURE};
        String[] labels = {"Acelerômetro", "Giroscópio", "Magnetômetro", "Rotação 3D", "Luz", "Proximidade", "Barômetro"};
        for (int i = 0; i < types.length; i++) {
            Sensor s = sm.getDefaultSensor(types[i]);
            if (s != null) {
                String hz = (s.getMinDelay() > 0) ? String.format(Locale.US, "%.0f Hz", 1e6 / s.getMinDelay()) : "Evento";
                ssb.append(String.format(Locale.US, " • %s (%s): %s [%s]\n", labels[i], hz, s.getName(), s.getVendor()));
            } else {
                ssb.append(" • ").append(labels[i]).append(": Ausente\n");
            }
        }
        TextView t3 = new TextView(this); t3.setText(ssb.toString()); t3.setTextColor(GREEN); t3.setTextSize(11.5f); t3.setTypeface(Typeface.MONOSPACE);
        c3.addView(t3);
        contentContainer.addView(c3);
    }

    private void requestPermsAndStart() {
        List<String> miss = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            miss.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            miss.add(Manifest.permission.POST_NOTIFICATIONS);
        if (reqGps && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            miss.add(Manifest.permission.ACCESS_FINE_LOCATION);
            miss.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (miss.isEmpty()) launchService();
        else requestPermissions(miss.toArray(new String[0]), 101);
    }

    @Override
    public void onRequestPermissionsResult(int reqCode, String[] perms, int[] grants) {
        if (reqCode == 101 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            launchService();
        }
    }

    private void launchService() {
        Intent i = new Intent(this, ForensicService.class);
        i.setAction(ForensicService.ACTION_START);
        i.putExtra(ForensicService.EXTRA_SR, reqSr);
        i.putExtra(ForensicService.EXTRA_FMT, FORMATS[fmtIdx]);
        i.putExtra(ForensicService.EXTRA_SOURCE, SOURCES[srcIdx]);
        i.putExtra(ForensicService.EXTRA_PROX, reqProx);
        i.putExtra(ForensicService.EXTRA_GPS, reqGps);
        startForegroundService(i);
    }

    private long writeSessionZip(File dir, OutputStream out) throws Exception {
        final long[] totalOut = {0L};
        OutputStream countingOut = new OutputStream() {
            @Override public void write(int b) throws java.io.IOException { out.write(b); totalOut[0]++; }
            @Override public void write(byte[] b, int off, int len) throws java.io.IOException { out.write(b, off, len); totalOut[0] += len; }
            @Override public void flush() throws java.io.IOException { out.flush(); }
            @Override public void close() throws java.io.IOException { out.close(); }
        };
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(countingOut, 65536))) {
            zos.setLevel(Deflater.BEST_COMPRESSION); // Level 9 max lossless compression
            byte[] buf = new byte[65536];
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (!f.isFile()) continue;
                    if ("audio.wav".equals(f.getName())) {
                        // Try bit-exact lossless FLAC encoding first (works for PCM16 & PCM24 stereo)
                        File tmpFlac = new File(getCacheDir(), "tmp_" + dir.getName() + ".flac");
                        boolean flacOk = false;
                        try {
                            try (FileOutputStream fos = new FileOutputStream(tmpFlac)) {
                                flacOk = FlacEncoder.encodeWavToFlac(f, fos);
                            }
                            if (flacOk && tmpFlac.length() > 64 && tmpFlac.length() < f.length()) {
                                // Store already-compressed FLAC with STORED + exact CRC32 (no double-compression waste)
                                CRC32 crc = new CRC32();
                                try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(tmpFlac))) {
                                    int n; while ((n = bis.read(buf)) > 0) crc.update(buf, 0, n);
                                }
                                ZipEntry ze = new ZipEntry("audio.flac");
                                ze.setMethod(ZipEntry.STORED);
                                ze.setSize(tmpFlac.length());
                                ze.setCompressedSize(tmpFlac.length());
                                ze.setCrc(crc.getValue());
                                zos.putNextEntry(ze);
                                try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(tmpFlac))) {
                                    int n; while ((n = bis.read(buf)) > 0) zos.write(buf, 0, n);
                                }
                                zos.closeEntry();
                                continue;
                            }
                        } catch (Exception ignored) {
                            flacOk = false;
                        } finally {
                            if (tmpFlac.exists()) tmpFlac.delete();
                        }
                    }
                    // Fallback (Float32 WAV, sensors.csv, meta.json): Deflate level 9 (BEST_COMPRESSION)
                    zos.putNextEntry(new ZipEntry(f.getName()));
                    try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(f))) {
                        int n; while ((n = bis.read(buf)) > 0) zos.write(buf, 0, n);
                    }
                    zos.closeEntry();
                }
            }
        }
        return totalOut[0];
    }

    private void saveSessionZipToDownloads(File dir, Button btn) {
        String zipName = "Forensic_" + dir.getName() + ".zip";
        btn.setEnabled(false);
        btn.setText("Comprimindo…");
        new Thread(() -> {
            String savedWhere = null;
            String err = null;
            long zipBytes = 0;
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, zipName);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ForensicRecorder");
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) throw new Exception("MediaStore retornou URI nula");
                    try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                        if (os == null) throw new Exception("Falha ao abrir OutputStream");
                        zipBytes = writeSessionZip(dir, os);
                    }
                    savedWhere = "Downloads/ForensicRecorder/" + zipName;
                } else {
                    File dl = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ForensicRecorder");
                    dl.mkdirs();
                    File outFile = new File(dl, zipName);
                    try (OutputStream os = new FileOutputStream(outFile)) {
                        zipBytes = writeSessionZip(dir, os);
                    }
                    savedWhere = outFile.getAbsolutePath();
                }
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String fWhere = savedWhere;
            final String fErr = err;
            final double fMb = zipBytes / 1048576.0;
            handler.post(() -> {
                btn.setEnabled(true);
                if (fWhere != null) {
                    btn.setText(String.format(Locale.US, "✓ %.2f MB", fMb));
                    Toast.makeText(this, String.format(Locale.US, "Salvo (%.2f MB): %s", fMb, fWhere), Toast.LENGTH_LONG).show();
                } else {
                    btn.setText("Salvar ZIP");
                    Toast.makeText(this, "Erro ao salvar: " + fErr, Toast.LENGTH_LONG).show();
                }
            });
        }).start();
    }

    private void shareSessionZip(File dir) {
        Toast.makeText(this, "Comprimindo ZIP sem perdas…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                File expDir = new File(getCacheDir(), "exports");
                expDir.mkdirs();
                File zip = new File(expDir, "Forensic_" + dir.getName() + ".zip");
                try (OutputStream os = new FileOutputStream(zip)) {
                    writeSessionZip(dir, os);
                }
                handler.post(() -> {
                    Uri uri = Uri.parse("content://com.forensic.recorder.export/" + zip.getName());
                    Intent sh = new Intent(Intent.ACTION_SEND);
                    sh.setType("application/zip");
                    sh.putExtra(Intent.EXTRA_STREAM, uri);
                    sh.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(sh, "Exportar Pacote Forense (.zip)"));
                });
            } catch (Exception e) {
                handler.post(() -> Toast.makeText(this, "Erro ao exportar: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private void copySessionPrompt(File dir, Button btn) {
        String durStr = "?", srStr = "48", fmtStr = "PCM_16", srcStr = "CAMCORDER", stStr = "true", proxStr = "false";
        String devStr = Build.MANUFACTURER + " " + Build.MODEL;
        int evCnt = 0;
        try {
            File mf = new File(dir, "meta.json");
            if (mf.exists()) {
                byte[] raw = new byte[(int) mf.length()];
                try (FileInputStream fis = new FileInputStream(mf)) { fis.read(raw); }
                JSONObject j = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                durStr = String.format(Locale.US, "%.1f", j.optDouble("duration_sec"));
                srStr = String.valueOf(j.optInt("sample_rate", 48000) / 1000);
                fmtStr = j.optString("audio_format", "PCM_16");
                srcStr = j.optString("audio_source", "CAMCORDER");
                stStr = j.optBoolean("stereo_verified", false) ? "estéreo real (2 mics)" : "mono duplicado";
                proxStr = j.optBoolean("proximity_enabled", false) ? "ON" : "OFF";
                evCnt = j.optInt("sensor_events", 0);
                JSONObject dev = j.optJSONObject("device");
                if (dev != null) devStr = dev.optString("manufacturer") + " " + dev.optString("model");
            }
        } catch (Exception ignored) {}

        String audioFile = ("PCM_16".equals(fmtStr) || "PCM_24".equals(fmtStr)) ? "audio.flac (sem perdas)" : "audio.wav (Float32)";
        String prompt =
                "Analise este pacote ZIP do ForensicRecorder como perito em forense acústica, processamento de sinais e fusão de sensores.\n\n" +
                "Conteúdo do ZIP (sessão " + dir.getName() + " · " + devStr + "):\n" +
                "- " + audioFile + ": " + durStr + " s, " + srStr + " kHz, " + fmtStr + ", fonte " + srcStr + " (" + stStr + "; L=Mic Topo, R=Mic Base).\n" +
                "- sensors.csv (" + evCnt + " eventos, sincronizados em t_rel_s via elapsedRealtimeNanos): ACCEL (~100 Hz), GYRO (~50-100 Hz), MAG (~50 Hz), ORIENT (Az/Pitch/Roll), LIGHT (lux), BATTERY, SCREEN (Proximidade: " + proxStr + ").\n" +
                "- meta.json: metadados do aparelho, microfones MEMS, fuso e SHA-256 do WAV original.\n\n" +
                "Como trabalhar os dados:\n" +
                "1. Decodifique o áudio (se FLAC) e valide o SHA-256 (cabeçalho WAV 44 bytes + PCM).\n" +
                "2. Ouça o áudio diretamente (e gere clipes filtrados/amplificados/transpostos se necessário).\n" +
                "3. Extraia o máximo cruzando áudio + sensores: espectrograma, ENF (50/60 Hz), ultrassom (18-24 kHz), TDOA/ILD estéreo, acústica, bioacústica/fala/máquinas, orientação 3D, anomalias magnéticas/inclinação geomagnética, luz e — se o celular estiver apoiado em um corpo — cardiografia (PCG + SCG/GCG), FC, HRV e respiração.\n" +
                "4. Separe claramente o que foi MEDIDO do que foi INFERIDO e indique os limites.";

        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("ForensicRecorder Prompt", prompt));
            btn.setText("✓ Prompt copiado!");
            Toast.makeText(this, "Prompt copiado para a área de transferência!", Toast.LENGTH_SHORT).show();
            handler.postDelayed(() -> btn.setText("Copiar Prompt"), 2500);
        }
    }

    private void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) for (File c : fs) deleteRec(c);
        }
        f.delete();
    }

    private LinearLayout makeCard() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackgroundColor(CARD);
        l.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, 0, 0, dp(12));
        l.setLayoutParams(lp);
        return l;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private static class LiveAudioCanvas extends View {
        private final Paint p = new Paint();
        private final ArrayList<float[]> hist = new ArrayList<>();

        public LiveAudioCanvas(Context c) { super(c); }
        public void clearHistory() { hist.clear(); }
        public void pushSpectrum(float[] bins) {
            if (bins == null || bins.length < 64) return;
            hist.add(bins.clone());
            if (hist.size() > 72) hist.remove(0);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            p.setColor(0xFF090B10);
            canvas.drawRect(0, 0, w, h, p);

            // Top 28px: Stereo L/R VU bars
            float vuH = 12f;
            float lNorm = Math.max(0f, Math.min(1f, (ForensicService.rmsL + 96f) / 96f));
            float rNorm = Math.max(0f, Math.min(1f, (ForensicService.rmsR + 96f) / 96f));
            p.setColor(CYAN); canvas.drawRect(0, 4, w * lNorm, 4 + vuH, p);
            p.setColor(ORANGE); canvas.drawRect(0, 20, w * rNorm, 20 + vuH, p);

            // Below 38px: Waterfall Spectrogram (72 cols x 64 bins)
            float specTop = 38f, specH = h - specTop;
            float cw = w / 72f, ch = specH / 64f;
            for (int x = 0; x < hist.size(); x++) {
                float[] bins = hist.get(x);
                for (int b = 0; b < 64; b++) {
                    float t = Math.max(0f, Math.min(1f, (bins[b] + 95f) / 75f));
                    int r = (int) (Math.min(1f, t * 2.2f) * 255);
                    int g = (int) (Math.max(0f, (t - 0.35f) * 1.55f) * 255);
                    int bl = (int) ((t < 0.5f ? t * 1.4f : (1f - t) * 1.4f) * 200);
                    p.setColor(Color.rgb(r, g, bl));
                    float y = h - (b + 1) * ch;
                    canvas.drawRect(x * cw, y, (x + 1) * cw + 0.5f, y + ch + 0.5f, p);
                }
            }
        }
    }
}
