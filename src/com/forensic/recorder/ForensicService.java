package com.forensic.recorder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.MicrophoneInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

public class ForensicService extends Service implements SensorEventListener {
    public static final String ACTION_START = "com.forensic.recorder.START";
    public static final String ACTION_STOP = "com.forensic.recorder.STOP";
    public static final String EXTRA_SR = "sr";
    public static final String EXTRA_FMT = "fmt";
    public static final String EXTRA_SOURCE = "source";
    public static final String EXTRA_PROX = "prox";
    public static final String EXTRA_GPS = "gps";

    private static final String CH_ID = "forensic_rec_ch";
    private static final int NOTIF_ID = 1001;

    // Shared volatile live telemetry read by UI at ~15 fps
    public static volatile boolean isRecording = false;
    public static volatile double elapsedSec = 0.0;
    public static volatile float rmsL = -96f, rmsR = -96f, peakL = -96f, peakR = -96f;
    public static volatile float stereoDeltaDb = 0f, stereoDiffDb = -96f;
    public static volatile boolean isTrueStereo = false;
    public static volatile boolean proximityActive = false;
    public static volatile long clippedSamples = 0, sensorEvents = 0;
    public static volatile float[] spectrumBins = new float[64];
    public static volatile float azimuthDeg = 0f, pitchDeg = 0f, rollDeg = 0f;
    public static volatile float accelMag = 9.81f, magUt = 0f, lightLux = -1f, pressureHpa = -1f, proxCm = -1f;
    public static volatile String actualSource = "—", actualFormat = "PCM16", statusText = "Pronto para gravar";
    public static volatile int actualSampleRate = 48000;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private PowerManager.WakeLock wakeLock;
    private SensorManager sensorManager;
    private BufferedWriter csvWriter;
    private final Object csvLock = new Object();

    private File sessionDir;
    private String sessionId, t0Utc;
    private long t0MonoNs, totalFrames;
    private Location gpsLoc;
    private boolean useFloat, stereoVerified, proxEnabled;
    private int actualBits = 16;
    private final float[] rotMat = new float[9];
    private final float[] orient = new float[3];

    private final BroadcastReceiver sysRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (!running.get() || i == null) return;
            double tr = (SystemClock.elapsedRealtimeNanos() - t0MonoNs) / 1e9;
            String act = i.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(act)) writeCsv(tr, "SCREEN", 1, 0, 0, "ON");
            else if (Intent.ACTION_SCREEN_OFF.equals(act)) writeCsv(tr, "SCREEN", 0, 0, 0, "OFF");
            else if (Intent.ACTION_BATTERY_CHANGED.equals(act)) {
                int lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int plug = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                float temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
                writeCsv(tr, "BATTERY", lvl, plug, temp, "pct_plug_C");
            }
        }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationChannel ch = new NotificationChannel(CH_ID, "Gravação Forense", NotificationManager.IMPORTANCE_LOW);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_START.equals(intent.getAction())) {
            if (!running.get()) {
                String src = intent.getStringExtra(EXTRA_SOURCE);
                if (src == null) src = "CAMCORDER";
                String fmt = intent.getStringExtra(EXTRA_FMT);
                if (fmt == null) fmt = "PCM16";
                startSession(
                    intent.getIntExtra(EXTRA_SR, 48000),
                    fmt,
                    src,
                    intent.getBooleanExtra(EXTRA_PROX, false),
                    intent.getBooleanExtra(EXTRA_GPS, true)
                );
            }
        } else if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSession();
        }
        return START_NOT_STICKY;
    }

    private void startSession(int reqSr, String reqFmt, String reqSource, boolean reqProx, boolean reqGps) {
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH_ID)
                .setContentTitle("ForensicRecorder ativo")
                .setContentText("Gravando áudio cru + sensores sincronizados...")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        startForeground(NOTIF_ID, n);

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ForensicRecorder::Lock");
        wakeLock.acquire(4 * 60 * 60 * 1000L);

        Date now = new Date();
        sessionId = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now);
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US);
        iso.setTimeZone(TimeZone.getDefault());
        t0Utc = iso.format(now);
        sessionDir = new File(new File(getFilesDir(), "sessions"), sessionId);
        sessionDir.mkdirs();

        gpsLoc = reqGps ? getLastLoc() : null;
        proxEnabled = reqProx;
        proximityActive = reqProx;
        proxCm = -1f;
        stereoVerified = false;
        isTrueStereo = false;
        stereoDeltaDb = 0f;
        stereoDiffDb = -96f;

        int[] rates = (reqSr == 96000) ? new int[]{96000, 48000} : new int[]{48000};
        String[] fmts;
        if ("Float32".equals(reqFmt)) {
            fmts = new String[]{"Float32", "PCM16"};
        } else if ("PCM24".equals(reqFmt) && Build.VERSION.SDK_INT >= 31) {
            fmts = new String[]{"PCM24", "PCM16"};
        } else {
            fmts = new String[]{"PCM16"};
        }
        int[] srcs;
        String[] srcNames;
        if ("UNPROCESSED".equals(reqSource)) {
            srcs = new int[]{MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC};
            srcNames = new String[]{"UNPROCESSED", "CAMCORDER", "MIC"};
        } else if ("MIC".equals(reqSource)) {
            srcs = new int[]{MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.UNPROCESSED};
            srcNames = new String[]{"MIC", "CAMCORDER", "UNPROCESSED"};
        } else {
            srcs = new int[]{MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.UNPROCESSED};
            srcNames = new String[]{"CAMCORDER", "MIC", "UNPROCESSED"};
        }

        AudioRecord rec = null;
        int bufBytes = 16384;
        outer:
        for (int sr : rates) {
            for (String fl : fmts) {
                int enc;
                if ("Float32".equals(fl)) enc = AudioFormat.ENCODING_PCM_FLOAT;
                else if ("PCM24".equals(fl) && Build.VERSION.SDK_INT >= 31) enc = AudioFormat.ENCODING_PCM_24BIT_PACKED;
                else enc = AudioFormat.ENCODING_PCM_16BIT;
                int minB = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_STEREO, enc);
                if (minB <= 0) continue;
                bufBytes = Math.max(minB * 4, 16384);
                // Align to 6 bytes for PCM24 stereo
                bufBytes = ((bufBytes + 23) / 24) * 24;
                for (int s = 0; s < srcs.length; s++) {
                    try {
                        AudioFormat af = new AudioFormat.Builder()
                                .setEncoding(enc)
                                .setSampleRate(sr)
                                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                                .build();
                        AudioRecord ar = new AudioRecord.Builder()
                                .setAudioSource(srcs[s])
                                .setAudioFormat(af)
                                .setBufferSizeInBytes(bufBytes)
                                .build();
                        if (ar.getState() == AudioRecord.STATE_INITIALIZED) {
                            rec = ar;
                            actualSampleRate = sr;
                            useFloat = "Float32".equals(fl);
                            actualBits = "Float32".equals(fl) ? 32 : ("PCM24".equals(fl) ? 24 : 16);
                            actualFormat = fl;
                            actualSource = srcNames[s];
                            break outer;
                        } else {
                            ar.release();
                        }
                    } catch (Exception ignored) {}
                }
            }
        }

        if (rec == null) {
            statusText = "Erro ao abrir microfone (verifique permissão)";
            isRecording = false;
            stopSelf();
            return;
        }

        try {
            csvWriter = new BufferedWriter(new FileWriter(new File(sessionDir, "sensors.csv")), 32768);
            csvWriter.write("t_rel_s,sensor,x,y,z,extra\n");
        } catch (Exception ignored) {}

        t0MonoNs = SystemClock.elapsedRealtimeNanos();
        clippedSamples = 0; sensorEvents = 0; totalFrames = 0; elapsedSec = 0;
        running.set(true);
        isRecording = true;
        statusText = "Gravando (" + actualSource + " · " + (actualSampleRate / 1000) + " kHz · " + actualFormat + ")";

        registerSensors(reqProx);
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_BATTERY_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(sysRx, f, RECEIVER_NOT_EXPORTED);
        else registerReceiver(sysRx, f);

        final AudioRecord audioRec = rec;
        final int fBufBytes = bufBytes;
        new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            WavAndFft.WavWriter writer = null;
            try {
                writer = new WavAndFft.WavWriter(new File(sessionDir, "audio.wav"), actualSampleRate, 2, actualBits, useFloat);
                audioRec.startRecording();
                float[] monoFft = new float[1024];
                long lastUi = 0;
                if (useFloat) {
                    float[] buf = new float[Math.max(fBufBytes / 4, 2048)];
                    while (running.get()) {
                        int readN = audioRec.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING);
                        if (readN > 0) {
                            writer.writeFloat(buf, readN);
                            totalFrames += readN / 2;
                            long nowMs = SystemClock.elapsedRealtime();
                            if (nowMs - lastUi >= 65) {
                                lastUi = nowMs;
                                computeMetricsFloat(buf, readN, monoFft);
                            }
                        }
                    }
                } else if (actualBits == 24) {
                    int bLen = Math.max(((fBufBytes + 5) / 6) * 6, 6144);
                    byte[] buf = new byte[bLen];
                    while (running.get()) {
                        int readN = audioRec.read(buf, 0, buf.length);
                        if (readN > 0) {
                            int aligned = (readN / 6) * 6;
                            if (aligned > 0) {
                                writer.writePcm24(buf, aligned);
                                totalFrames += aligned / 6;
                                long nowMs = SystemClock.elapsedRealtime();
                                if (nowMs - lastUi >= 65) {
                                    lastUi = nowMs;
                                    computeMetricsPcm24(buf, aligned, monoFft);
                                }
                            }
                        }
                    }
                } else {
                    short[] buf = new short[Math.max(fBufBytes / 2, 2048)];
                    while (running.get()) {
                        int readN = audioRec.read(buf, 0, buf.length);
                        if (readN > 0) {
                            writer.writePcm16(buf, readN);
                            totalFrames += readN / 2;
                            long nowMs = SystemClock.elapsedRealtime();
                            if (nowMs - lastUi >= 65) {
                                lastUi = nowMs;
                                computeMetricsPcm16(buf, readN, monoFft);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { audioRec.stop(); } catch (Exception ignored) {}
                audioRec.release();
                String sha = (writer != null) ? writer.closeAndSha256() : "";
                finishSession(sha);
            }
        }, "ForensicAudio").start();
    }

    private void computeMetricsFloat(float[] b, int n, float[] mono) {
        double sL = 0, sR = 0, sDiff = 0; float pL = 1e-7f, pR = 1e-7f;
        int fr = n / 2;
        for (int i = 0; i < fr; i++) {
            float l = b[i * 2], r = b[i * 2 + 1];
            float d = l - r;
            sL += l * l; sR += r * r; sDiff += d * d;
            float al = Math.abs(l), ar = Math.abs(r);
            if (al > pL) pL = al; if (ar > pR) pR = ar;
            if (al >= 0.999f || ar >= 0.999f) clippedSamples++;
            if (i < 1024) mono[i] = 0.5f * (l + r);
        }
        int denom = Math.max(1, fr);
        rmsL = (float) Math.max(-96, 20 * Math.log10(Math.max(1e-7, Math.sqrt(sL / denom))));
        rmsR = (float) Math.max(-96, 20 * Math.log10(Math.max(1e-7, Math.sqrt(sR / denom))));
        peakL = (float) Math.max(-96, 20 * Math.log10(pL));
        peakR = (float) Math.max(-96, 20 * Math.log10(pR));
        stereoDeltaDb = rmsL - rmsR;
        double diffRms = Math.sqrt(sDiff / denom);
        stereoDiffDb = (float) Math.max(-120, 20 * Math.log10(Math.max(1e-7, diffRms)));
        isTrueStereo = diffRms > 1e-5;
        if (isTrueStereo) stereoVerified = true;
        spectrumBins = WavAndFft.compute64BinsDb(mono);
        elapsedSec = (double) totalFrames / actualSampleRate;
    }

    private void computeMetricsPcm16(short[] b, int n, float[] mono) {
        double sL = 0, sR = 0, sDiff = 0; float pL = 1e-7f, pR = 1e-7f;
        int fr = n / 2;
        for (int i = 0; i < fr; i++) {
            float l = b[i * 2] / 32768f, r = b[i * 2 + 1] / 32768f;
            float d = l - r;
            sL += l * l; sR += r * r; sDiff += d * d;
            float al = Math.abs(l), ar = Math.abs(r);
            if (al > pL) pL = al; if (ar > pR) pR = ar;
            if (b[i*2] == Short.MAX_VALUE || b[i*2] == Short.MIN_VALUE || b[i*2+1] == Short.MAX_VALUE || b[i*2+1] == Short.MIN_VALUE) clippedSamples++;
            if (i < 1024) mono[i] = 0.5f * (l + r);
        }
        int denom = Math.max(1, fr);
        rmsL = (float) Math.max(-96, 20 * Math.log10(Math.max(1e-7, Math.sqrt(sL / denom))));
        rmsR = (float) Math.max(-96, 20 * Math.log10(Math.max(1e-7, Math.sqrt(sR / denom))));
        peakL = (float) Math.max(-96, 20 * Math.log10(pL));
        peakR = (float) Math.max(-96, 20 * Math.log10(pR));
        stereoDeltaDb = rmsL - rmsR;
        double diffRms = Math.sqrt(sDiff / denom);
        stereoDiffDb = (float) Math.max(-120, 20 * Math.log10(Math.max(1e-7, diffRms)));
        isTrueStereo = diffRms > 1e-5;
        if (isTrueStereo) stereoVerified = true;
        spectrumBins = WavAndFft.compute64BinsDb(mono);
        elapsedSec = (double) totalFrames / actualSampleRate;
    }

    private void computeMetricsPcm24(byte[] b, int n, float[] mono) {
        double sL = 0, sR = 0, sDiff = 0; float pL = 1e-7f, pR = 1e-7f;
        int fr = n / 6;
        for (int i = 0; i < fr; i++) {
            int o = i * 6;
            int il = (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | (b[o + 2] << 16);
            int ir = (b[o + 3] & 0xFF) | ((b[o + 4] & 0xFF) << 8) | (b[o + 5] << 16);
            float l = il / 8388608f, r = ir / 8388608f;
            float d = l - r;
            sL += l * l; sR += r * r; sDiff += d * d;
            float al = Math.abs(l), ar = Math.abs(r);
            if (al > pL) pL = al; if (ar > pR) pR = ar;
            if (il >= 8388607 || il <= -8388608 || ir >= 8388607 || ir <= -8388608) clippedSamples++;
            if (i < 1024) mono[i] = 0.5f * (l + r);
        }
        int denom = Math.max(1, fr);
        rmsL = (float) Math.max(-96, 20 * Math.log10(Math.max(1e-7, Math.sqrt(sL / denom))));
        rmsR = (float) Math.max(-96, 20 * Math.log10(Math.max(1e-7, Math.sqrt(sR / denom))));
        peakL = (float) Math.max(-96, 20 * Math.log10(pL));
        peakR = (float) Math.max(-96, 20 * Math.log10(pR));
        stereoDeltaDb = rmsL - rmsR;
        double diffRms = Math.sqrt(sDiff / denom);
        stereoDiffDb = (float) Math.max(-120, 20 * Math.log10(Math.max(1e-7, diffRms)));
        isTrueStereo = diffRms > 1e-5;
        if (isTrueStereo) stereoVerified = true;
        spectrumBins = WavAndFft.compute64BinsDb(mono);
        elapsedSec = (double) totalFrames / actualSampleRate;
    }

    private void registerSensors(boolean enableProx) {
        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        int[][] list = {
            {Sensor.TYPE_ACCELEROMETER, 10000},
            {Sensor.TYPE_GYROSCOPE, 20000},
            {Sensor.TYPE_MAGNETIC_FIELD, 20000},
            {Sensor.TYPE_ROTATION_VECTOR, 20000},
            {Sensor.TYPE_LIGHT, 100000},
            {Sensor.TYPE_PRESSURE, 100000}
        };
        for (int[] item : list) {
            Sensor s = sensorManager.getDefaultSensor(item[0]);
            if (s != null) sensorManager.registerListener(this, s, item[1]);
        }
        if (enableProx) {
            Sensor p = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
            if (p != null) sensorManager.registerListener(this, p, SensorManager.SENSOR_DELAY_NORMAL);
        }
    }

    private void writeCsv(double tr, String name, float x, float y, float z, String ex) {
        synchronized (csvLock) {
            try {
                if (csvWriter != null) {
                    csvWriter.write(String.format(Locale.US, "%.6f,%s,%.5f,%.5f,%.5f,%s\n", tr, name, x, y, z, ex));
                    sensorEvents++;
                }
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (!running.get()) return;
        double tr = (e.timestamp - t0MonoNs) / 1e9;
        float x = e.values.length > 0 ? e.values[0] : 0f;
        float y = e.values.length > 1 ? e.values[1] : 0f;
        float z = e.values.length > 2 ? e.values[2] : 0f;
        switch (e.sensor.getType()) {
            case Sensor.TYPE_ACCELEROMETER:
                writeCsv(tr, "ACCEL", x, y, z, "");
                accelMag = (float) Math.sqrt(x*x + y*y + z*z);
                break;
            case Sensor.TYPE_GYROSCOPE:
                writeCsv(tr, "GYRO", x, y, z, "");
                break;
            case Sensor.TYPE_MAGNETIC_FIELD:
                writeCsv(tr, "MAG", x, y, z, "");
                magUt = (float) Math.sqrt(x*x + y*y + z*z);
                break;
            case Sensor.TYPE_ROTATION_VECTOR:
                SensorManager.getRotationMatrixFromVector(rotMat, e.values);
                SensorManager.getOrientation(rotMat, orient);
                azimuthDeg = (float) ((Math.toDegrees(orient[0]) + 360.0) % 360.0);
                pitchDeg = (float) Math.toDegrees(orient[1]);
                rollDeg = (float) Math.toDegrees(orient[2]);
                writeCsv(tr, "ORIENT", azimuthDeg, pitchDeg, rollDeg, "deg");
                break;
            case Sensor.TYPE_LIGHT:
                writeCsv(tr, "LIGHT", x, 0, 0, "lux"); lightLux = x; break;
            case Sensor.TYPE_PRESSURE:
                writeCsv(tr, "PRESSURE", x, 0, 0, "hPa"); pressureHpa = x; break;
            case Sensor.TYPE_PROXIMITY:
                writeCsv(tr, "PROXIMITY", x, 0, 0, "cm"); proxCm = x; break;
        }
    }

    @Override public void onAccuracyChanged(Sensor s, int a) {}

    private void stopSession() {
        if (!running.getAndSet(false)) { stopSelf(); return; }
        try { if (sensorManager != null) sensorManager.unregisterListener(this); } catch (Exception ignored) {}
        try { unregisterReceiver(sysRx); } catch (Exception ignored) {}
    }

    private void finishSession(String sha256) {
        synchronized (csvLock) {
            try { if (csvWriter != null) { csvWriter.flush(); csvWriter.close(); } } catch (Exception ignored) {}
            csvWriter = null;
        }
        double dur = (double) totalFrames / Math.max(1, actualSampleRate);
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            JSONObject meta = new JSONObject();
            meta.put("session_id", sessionId);
            meta.put("t0_utc", t0Utc);
            meta.put("timezone", TimeZone.getDefault().getID());
            meta.put("t0_mono_ns", t0MonoNs);
            meta.put("duration_sec", dur);
            meta.put("sample_rate", actualSampleRate);
            meta.put("channels", 2);
            meta.put("audio_format", useFloat ? "IEEE_FLOAT_32" : (actualBits == 24 ? "PCM_24" : "PCM_16"));
            meta.put("audio_source", actualSource);
            meta.put("stereo_verified", stereoVerified);
            meta.put("proximity_enabled", proxEnabled);
            meta.put("clipped_samples", clippedSamples);
            meta.put("audio_sha256", sha256);
            meta.put("sensor_events", sensorEvents);
            JSONObject dev = new JSONObject();
            dev.put("manufacturer", Build.MANUFACTURER);
            dev.put("model", Build.MODEL);
            dev.put("android_release", Build.VERSION.RELEASE);
            dev.put("sdk_int", Build.VERSION.SDK_INT);
            dev.put("supports_unprocessed", "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)));
            meta.put("device", dev);

            JSONArray mics = new JSONArray();
            try {
                List<MicrophoneInfo> ml = am.getMicrophones();
                for (MicrophoneInfo m : ml) {
                    JSONObject mo = new JSONObject();
                    mo.put("id", m.getId());
                    mo.put("desc", m.getDescription());
                    mo.put("location", m.getLocation());
                    mo.put("directionality", m.getDirectionality());
                    mo.put("sensitivity", m.getSensitivity());
                    mics.put(mo);
                }
            } catch (Exception ignored) {}
            meta.put("microphones", mics);

            if (gpsLoc != null) {
                JSONObject g = new JSONObject();
                g.put("lat", gpsLoc.getLatitude());
                g.put("lon", gpsLoc.getLongitude());
                g.put("alt_m", gpsLoc.getAltitude());
                g.put("acc_m", gpsLoc.getAccuracy());
                meta.put("gps_snapshot", g);
            }
            try (FileWriter fw = new FileWriter(new File(sessionDir, "meta.json"))) {
                fw.write(meta.toString(2));
            }
        } catch (Exception ignored) {}

        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        isRecording = false;
        statusText = String.format(Locale.US, "Salvo! %.1f s · SHA-256: %s…", dur, sha256.substring(0, Math.min(12, sha256.length())));
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private Location getLastLoc() {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            Location l = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            return (l != null) ? l : lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
        } catch (Exception e) { return null; }
    }
}
