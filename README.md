# ForensicRecorder (Android)

Gravador Android ultraleve (~45 KB, zero dependências externas) para **forense acústica, processamento de sinais e fusão multimodal de sensores**.

## Recursos (v1.3)

- **Áudio Estéreo Sem Perdas (`48 kHz` / `96 kHz`, `PCM16` / `PCM24` / `Float32`)**:
  - Seletor de fonte de áudio (`CAMCORDER`, `MIC`, `UNPROCESSED`) com detecção automática de `supports_unprocessed` para destravar estéreo real de 2 microfones em aparelhos Xiaomi/MediaTek.
  - Indicador ao vivo de **Estéreo Real (`Δ L−R` e energia `Side`)** + espectrograma waterfall em tempo real.
  - **Encoder FLAC 100% sem perdas em Java puro** (`FlacEncoder.java`, RFC 9639: LPC fixo ordens 0–4, decorrelação estéreo L/R, M/S, L/S, R/S, Golomb-Rice, CRC-8/16 e MD5) empacotado com **ZIP Deflate nível 9** (`~5–7×` menor que WAV Float32, bit-a-bit idêntico).
- **Sensores Sincronizados em `elapsedRealtimeNanos` (`sensors.csv`)**:
  - `ACCEL` (~100 Hz), `GYRO` (~50–100 Hz), `MAG` (~50 Hz), `ORIENT` (Azimute/Pitch/Roll), `LIGHT` (lux), `PRESSURE`, `BATTERY` (nível/carga/temperatura) e `SCREEN` (ON/OFF).
  - **Proximidade `OFF` por padrão** para evitar ativar emissores ultrassônicos virtuais (~22 kHz) durante gravações ultrassônicas.
- **Cadeia de Custódia (`meta.json`)**:
  - `SHA-256` do WAV original, fuso horário, timestamp monotônico `t0_mono_ns`, lista de microfones MEMS físicos (`getMicrophones()`), contagem de clipping e snapshot opcional de GPS.
- **Exportação & Uso em Qualquer Chat de IA**:
  - **`Salvar ZIP`** direto em `Downloads/ForensicRecorder/` (via `MediaStore`, sem permissões legadas no Android 10–15).
  - **`Enviar ZIP`** pelo menu nativo de compartilhamento.
  - **`Copiar Prompt`**: copia um prompt sucinto preenchido com os metadados reais da sessão explicando a estrutura do ZIP e como analisá-lo em qualquer chat.

## Estrutura do Pacote `.zip` Exportado

```text
Forensic_YYYYMMDD_HHMMSS.zip
├── audio.flac      # Áudio estéreo sem perdas (ou audio.wav se Float32)
├── sensors.csv     # Série temporal sincronizada: t_rel_s,sensor,x,y,z,extra
└── meta.json       # Metadados, hardware MEMS e SHA-256 do WAV original
```

## Como Compilar o APK

Requer JDK 11+ e Android SDK Build-Tools 35 (`aapt2`, `d8`, `zipalign`, `apksigner`):

```bash
./build_apk.sh ForensicRecorder-v1.3-debug.apk
```
