package com.fishtts.reader.trilingual;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import com.k2fsa.sherpa.onnx.GeneratedAudio;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Offline system-voice fallback for words absent from the bundled pronunciation lexicon. */
final class AndroidEnglishFallback {
    private static final long INIT_TIMEOUT_SECONDS = 6;
    private static final long SYNTH_TIMEOUT_SECONDS = 6;
    private static final long MAX_WAV_BYTES = 32L * 1024 * 1024;

    private final Context context;
    private final AtomicLong sequence = new AtomicLong();
    private final Object pendingLock = new Object();
    private volatile TextToSpeech tts;
    private volatile CountDownLatch initialized;
    private volatile boolean initSucceeded;
    private volatile boolean disabled;
    private volatile Pending pending;

    private static final class Pending {
        final String id;
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean succeeded;
        Pending(String id) { this.id = id; }
    }

    AndroidEnglishFallback(Context context) {
        this.context = context.getApplicationContext();
    }

    GeneratedAudio synthesize(String text) throws IOException {
        if (disabled) throw new IOException("设备离线英语语音兜底不可用");
        try {
            ensureReady();
        } catch (IOException error) {
            disabled = true;
            throw error;
        }
        TextToSpeech engine = tts;
        File wav = new File(context.getCacheDir(), "fishtts-oov-" + sequence.incrementAndGet() + ".wav");
        String id = "fishtts-oov-" + sequence.get();
        Pending request = new Pending(id);
        synchronized (pendingLock) { pending = request; }
        try {
            if (wav.exists() && !wav.delete()) throw new IOException("无法清理旧的临时英语配音文件");
            int result = engine.synthesizeToFile(text, new Bundle(), wav, id);
            if (result == TextToSpeech.ERROR) throw new IOException("系统离线英语配音未能启动");
            boolean finished;
            try {
                finished = request.done.await(SYNTH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("离线英语配音已取消", interrupted);
            }
            if (!finished) {
                engine.stop();
                throw new IOException("系统离线英语配音超时");
            }
            if (!request.succeeded) throw new IOException("系统离线英语配音失败");
            return readPcmWave(wav);
        } catch (IOException error) {
            disabled = true;
            throw error;
        } finally {
            synchronized (pendingLock) { if (pending == request) pending = null; }
            if (wav.exists()) wav.delete();
        }
    }

    private void ensureReady() throws IOException {
        CountDownLatch ready = initialized;
        if (ready == null) {
            synchronized (this) {
                ready = initialized;
                if (ready == null) {
                    final CountDownLatch initLatch = new CountDownLatch(1);
                    ready = initLatch;
                    initialized = initLatch;
                    try {
                        tts = new TextToSpeech(context, status -> new Handler(Looper.getMainLooper()).post(() -> {
                            try {
                                TextToSpeech engine = tts;
                                if (status == TextToSpeech.SUCCESS && engine != null) {
                                    initSucceeded = selectOfflineEnglishVoice(engine);
                                    if (initSucceeded) {
                                        engine.setSpeechRate(1.0f);
                                        engine.setPitch(1.0f);
                                        engine.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                                            @Override public void onStart(String utteranceId) { }
                                            @Override public void onDone(String utteranceId) { finish(utteranceId, true); }
                                            @Override public void onError(String utteranceId) { finish(utteranceId, false); }
                                            @Override public void onError(String utteranceId, int errorCode) { finish(utteranceId, false); }
                                        });
                                    }
                                }
                            } catch (RuntimeException ignored) {
                                initSucceeded = false;
                            } finally {
                                initLatch.countDown();
                            }
                        }));
                    } catch (RuntimeException error) {
                        initLatch.countDown();
                        throw new IOException("无法启动系统离线英语语音", error);
                    }
                }
            }
        }
        try {
            if (!ready.await(INIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) throw new IOException("系统离线英语语音初始化超时");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("系统离线英语语音初始化已取消", interrupted);
        }
        if (!initSucceeded || tts == null) {
            disabled = true;
            throw new IOException("设备没有可用的离线英语语音；已停止生成，避免漏读或拼读生词。请在系统语音设置中安装英语语音包后重试。");
        }
    }

    private boolean selectOfflineEnglishVoice(TextToSpeech engine) {
        if (engine == null || engine.setLanguage(Locale.US) < TextToSpeech.LANG_AVAILABLE) return false;
        Set<Voice> voices = engine.getVoices();
        if (voices == null || voices.isEmpty()) return false;
        Voice best = null;
        int bestScore = Integer.MIN_VALUE;
        for (Voice voice : voices) {
            Locale locale = voice.getLocale();
            if (locale == null || !"en".equalsIgnoreCase(locale.getLanguage())) continue;
            if (voice.isNetworkConnectionRequired()) continue;
            String name = voice.getName() == null ? "" : voice.getName().toLowerCase(Locale.ROOT);
            boolean female = name.contains("female") || name.matches(".*(?:^|[-_#])f(?:emale)?(?:$|[-_#0-9]).*");
            boolean us = "US".equalsIgnoreCase(locale.getCountry());
            int score = (female ? 1000 : 0) + (us ? 100 : 0) + Math.max(0, voice.getQuality());
            if (score > bestScore) { best = voice; bestScore = score; }
        }
        if (best != null) {
            int result = engine.setVoice(best);
            return result != TextToSpeech.LANG_NOT_SUPPORTED && result != TextToSpeech.LANG_MISSING_DATA;
        }
        return false;
    }

    private void finish(String id, boolean success) {
        synchronized (pendingLock) {
            Pending request = pending;
            if (request == null || !request.id.equals(id)) return;
            request.succeeded = success;
            request.done.countDown();
        }
    }

    private GeneratedAudio readPcmWave(File file) throws IOException {
        if (!file.isFile() || file.length() < 44 || file.length() > MAX_WAV_BYTES)
            throw new IOException("系统离线英语语音返回了无效音频");
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            if (!"RIFF".equals(readAscii(input, 4))) throw new IOException("临时英语音频不是 WAV");
            input.readInt();
            if (!"WAVE".equals(readAscii(input, 4))) throw new IOException("临时英语音频格式错误");
            int format = 0, channels = 0, bits = 0, sampleRate = 0;
            long dataOffset = -1, dataLength = -1;
            while (input.getFilePointer() + 8 <= input.length()) {
                String chunk = readAscii(input, 4);
                long size = readUInt32LE(input);
                long next = input.getFilePointer() + size + (size & 1L);
                if (next > input.length()) throw new IOException("WAV 音频块长度无效");
                if ("fmt ".equals(chunk)) {
                    if (size < 16) throw new IOException("WAV 编码头不完整");
                    format = readUInt16LE(input);
                    channels = readUInt16LE(input);
                    sampleRate = (int) readUInt32LE(input);
                    input.skipBytes(6);
                    bits = readUInt16LE(input);
                } else if ("data".equals(chunk)) {
                    dataOffset = input.getFilePointer();
                    dataLength = size;
                }
                input.seek(next);
            }
            if (dataOffset < 0 || dataLength <= 0 || channels < 1 || channels > 2 || sampleRate <= 0 || bits % 8 != 0
                    || (format != 1 && format != 3) || (format == 3 && bits != 32))
                throw new IOException("设备的离线英语语音返回了不支持的 WAV 格式");
            int bytesPerSample = bits / 8;
            long frames = dataLength / (long) (bytesPerSample * channels);
            if (frames <= 0 || frames > Integer.MAX_VALUE) throw new IOException("离线英语音频长度无效");
            float[] samples = new float[(int) frames];
            input.seek(dataOffset);
            for (int i = 0; i < samples.length; i++) {
                double sum = 0;
                for (int c = 0; c < channels; c++) sum += readPcmSample(input, format, bits);
                samples[i] = (float) (sum / channels);
            }
            return new GeneratedAudio(samples, sampleRate);
        }
    }

    private double readPcmSample(RandomAccessFile input, int format, int bits) throws IOException {
        if (format == 3) return Float.intBitsToFloat(readInt32LE(input));
        if (bits == 8) return (input.readUnsignedByte() - 128) / 128.0;
        if (bits == 16) return (short) readUInt16LE(input) / 32768.0;
        if (bits == 24) {
            int value = input.readUnsignedByte() | (input.readUnsignedByte() << 8) | (input.readUnsignedByte() << 16);
            if ((value & 0x800000) != 0) value |= 0xff000000;
            return value / 8388608.0;
        }
        if (bits == 32) return readInt32LE(input) / 2147483648.0;
        throw new IOException("设备离线英语语音使用了不支持的 PCM 位深");
    }

    private String readAscii(RandomAccessFile input, int count) throws IOException {
        byte[] bytes = new byte[count];
        input.readFully(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private int readUInt16LE(RandomAccessFile input) throws IOException {
        return input.readUnsignedByte() | (input.readUnsignedByte() << 8);
    }

    private long readUInt32LE(RandomAccessFile input) throws IOException {
        return Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()));
    }

    private int readInt32LE(RandomAccessFile input) throws IOException {
        return Integer.reverseBytes(input.readInt());
    }

    void release() {
        TextToSpeech engine = tts;
        tts = null;
        if (engine != null) engine.shutdown();
    }
}
