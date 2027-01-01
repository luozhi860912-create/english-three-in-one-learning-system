package com.fishtts.reader.trilingual;

import android.content.Context;
import android.util.Log;

import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.GeneratedAudio;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class OfflineSpeech {
    private static final String TAG = "FishTTSOfflineSpeech";
    private static final Pattern WORD_TOKEN = Pattern.compile("\\S+");
    private static final Pattern ABBREVIATION = Pattern.compile("(?i)(?:mr|mrs|ms|dr|prof|sr|jr|st|vs|etc|e\\.g|i\\.e|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec|[a-z])\\.");
    static final String PROFILE = BuildConfig.ENGLISH_TTS_ENGINE + "-zh-baker-v1";
    private final Context context;
    private final Object lock = new Object();
    private OfflineTts english;
    private OfflineTts chinese;
    private AndroidEnglishFallback androidEnglishFallback;
    private Map<String, String> pinyinCharacters;
    private Set<String> englishWords;

    OfflineSpeech(Context context) {
        this.context = context.getApplicationContext();
    }

    File synthesize(String language, String text, File output) throws Exception {
        synchronized (lock) {
            OfflineTts engine;
            int speaker;
            if ("zh".equals(language)) {
                if (chinese == null) chinese = createChinese();
                engine = chinese;
                speaker = 0;
            } else if ("en".equals(language)) {
                if (english == null) english = createEnglish();
                engine = english;
                speaker = "kokoro".equals(BuildConfig.ENGLISH_TTS_ENGINE) ? 1 : 3;
            } else {
                throw new IllegalArgumentException("离线语音不支持语言：" + language);
            }

            GeneratedAudio audio = generateMixedText(language, text);
            if (audio == null || audio.getSamples() == null || audio.getSamples().length == 0 || audio.getSampleRate() <= 0) {
                Log.e(TAG, "Offline TTS returned empty audio; engine=" + BuildConfig.ENGLISH_TTS_ENGINE
                        + ", language=" + language + ", speaker=" + speaker
                        + ", chars=" + (text == null ? 0 : text.length())
                        + ", sampleRate=" + (audio == null ? 0 : audio.getSampleRate())
                        + ", samples=" + (audio == null || audio.getSamples() == null ? 0 : audio.getSamples().length));
                throw new IOException("离线语音模型没有生成有效音频");
            }
            normalizeSpeechLoudness(audio.getSamples());
            if (!audio.save(output.getAbsolutePath())) {
                throw new IOException("离线语音 WAV 写入失败");
            }
            return output;
        }
    }

    private void normalizeSpeechLoudness(float[] samples) {
        final float activeFloor = 0.01f, targetRms = 0.12f, peakLimit = 0.95f, maxGain = 4.0f;
        double sumSquares = 0;
        int activeSamples = 0;
        float peak = 0;
        for (float sample : samples) {
            float magnitude = Math.abs(sample);
            if (magnitude > peak) peak = magnitude;
            if (magnitude > activeFloor) {
                sumSquares += (double) sample * sample;
                activeSamples++;
            }
        }
        if (activeSamples == 0 || peak == 0) return;
        float gain = Math.min(maxGain, targetRms / (float) Math.sqrt(sumSquares / activeSamples));
        gain = Math.min(gain, peakLimit / peak);
        if (Math.abs(gain - 1.0f) < 0.01f) return;
        for (int i = 0; i < samples.length; i++) samples[i] *= gain;
    }

    // Each model only knows its own script. Keep foreign-script names instead of
    // passing them to a model that would silently omit them.
    private GeneratedAudio generateMixedText(String language, String text) throws IOException {
        List<String> pieces = new ArrayList<>();
        List<Boolean> chinesePieces = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        Boolean chineseScript = null;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i); i += Character.charCount(cp);
            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            Boolean next = Character.isLetter(cp) && script == Character.UnicodeScript.HAN ? Boolean.TRUE
                    : Character.isLetter(cp) && script == Character.UnicodeScript.LATIN ? Boolean.FALSE : null;
            if (next != null && chineseScript != null && !next.equals(chineseScript)) {
                pieces.add(current.toString()); chinesePieces.add(chineseScript); current.setLength(0);
            }
            if (next != null) chineseScript = next;
            current.appendCodePoint(cp);
        }
        if (current.length() > 0) { pieces.add(current.toString()); chinesePieces.add(chineseScript == null ? "zh".equals(language) : chineseScript); }
        List<String> expanded = new ArrayList<>(); List<Boolean> expandedScripts = new ArrayList<>();
        for (int i = 0; i < pieces.size(); i++) {
            String piece = pieces.get(i);
            if (chinesePieces.get(i)) { expanded.add(piece); expandedScripts.add(true); continue; }
            Matcher words = Pattern.compile("[\\p{sc=Latin}\\p{M}]+[1-5]?").matcher(piece); int start = 0;
            while (words.find()) {
                String converted = pinyinAsChinese(words.group());
                if (converted == null) continue;
                if (words.start() > start) { expanded.add(piece.substring(start, words.start())); expandedScripts.add(false); }
                expanded.add(converted); expandedScripts.add(true); start = words.end();
            }
            if (start < piece.length()) { expanded.add(piece.substring(start)); expandedScripts.add(false); }
        }
        pieces = expanded; chinesePieces = expandedScripts;
        List<GeneratedAudio> audioParts = new ArrayList<>();
        int rate = 0; long count = 0;
        for (int i = 0; i < pieces.size(); i++) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("配音已取消");
            String piece = pieces.get(i).trim();
            if (!piece.matches("(?s).*[\\p{L}\\p{N}].*")) continue;
            GeneratedAudio audio;
            if (chinesePieces.get(i)) {
                if (chinese == null) chinese = createChinese();
                audio = chinese.generate(piece, 0, 1.0f);
            } else {
                if (english == null) english = createEnglish();
                audio = generateEnglishInShortChunks(english, piece, "kokoro".equals(BuildConfig.ENGLISH_TTS_ENGINE) ? 1 : 3);
            }
            if (audio == null || audio.getSamples() == null || audio.getSamples().length == 0 || audio.getSampleRate() <= 0)
                throw new IOException("INVALID_AUDIO: 中英文片段未生成有效音频");
            if (rate == 0) rate = audio.getSampleRate();
            audioParts.add(audio);
            count += Math.max(1, Math.round((double) audio.getSamples().length * rate / audio.getSampleRate()));
        }
        if (audioParts.isEmpty()) throw new IOException("EMPTY_AUDIO: 没有可配音文字");
        int gap = rate / 20, edge = rate / 8;
        count += (long) gap * (audioParts.size() - 1) + 2L * edge;
        if (count > Integer.MAX_VALUE) throw new IOException("INVALID_AUDIO: 配音过长");
        float[] joined = new float[(int) count]; int offset = edge;
        for (int i = 0; i < audioParts.size(); i++) {
            GeneratedAudio part = audioParts.get(i); float[] samples = part.getSamples();
            int size = Math.max(1, (int) Math.round((double) samples.length * rate / part.getSampleRate()));
            for (int n = 0; n < size; n++) {
                double position = (double) n * part.getSampleRate() / rate;
                int left = Math.min(samples.length - 1, (int) position), right = Math.min(samples.length - 1, left + 1);
                float fraction = (float) (position - left);
                joined[offset++] = samples[left] + (samples[right] - samples[left]) * fraction;
            }
            if (i + 1 < audioParts.size()) offset += gap;
        }
        return new GeneratedAudio(joined, rate);
    }

    // Only tone-marked/numbered pinyin is converted; ordinary English words
    // are ambiguous and stay with the English model.
    private String pinyinAsChinese(String text) throws IOException {
        if (!text.matches("(?s).*(?:[1-5]|[āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜĀÁǍÀĒÉĚÈĪÍǏÌŌÓǑÒŪÚǓÙǕǗǙǛ]).*")) return null;
        if (pinyinCharacters == null) {
            pinyinCharacters = new HashMap<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(context.getAssets().open("tts/zh/matcha-icefall-zh-baker/lexicon.txt"), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length == 2 && parts[0].codePointCount(0, parts[0].length()) == 1
                            && Character.UnicodeScript.of(parts[0].codePointAt(0)) == Character.UnicodeScript.HAN
                            && parts[1].matches("[a-zv]+[1-5]")) pinyinCharacters.putIfAbsent(parts[1], parts[0]);
                }
            }
        }
        Matcher tokens = Pattern.compile("[\\p{sc=Latin}\\p{M}]+[1-5]?").matcher(text);
        StringBuffer out = new StringBuffer(); boolean found = false;
        while (tokens.find()) {
            String raw = Normalizer.normalize(tokens.group().toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
            StringBuilder syllable = new StringBuilder(); int tone = 0;
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c >= '1' && c <= '5') tone = c - '0';
                else if (c == '\u0304') tone = 1;
                else if (c == '\u0301') tone = 2;
                else if (c == '\u030c') tone = 3;
                else if (c == '\u0300') tone = 4;
                else if (c == '\u0308' && syllable.length() > 0 && syllable.charAt(syllable.length() - 1) == 'u') syllable.setCharAt(syllable.length() - 1, 'v');
                else if (c >= 'a' && c <= 'z') syllable.append(c);
                else return null;
            }
            String replacement = pinyinCharacters.get(syllable.toString() + tone);
            if (tone == 0 || replacement == null) return null;
            tokens.appendReplacement(out, Matcher.quoteReplacement(replacement)); found = true;
        }
        tokens.appendTail(out);
        return found ? out.toString() : null;
    }

    private GeneratedAudio generateEnglishInShortChunks(OfflineTts engine, String text, int speaker) throws IOException {
        // Keep a standalone "A" on the lexicon path too; it may be an article, not the letter name.
        if (englishWords == null) {
            Set<String> loaded = new HashSet<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(context.getAssets().open("tts/en/lexicon-en-us.txt"), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    int separator = line.indexOf("||");
                    if (separator < 0 || line.startsWith("#")) continue;
                    String word = line.substring(0, separator).trim().toLowerCase(Locale.ROOT);
                    if (!word.isEmpty() && !word.contains(" ")) loaded.add(word);
                }
            }
            englishWords = loaded;
        }
        text = EnglishSpeechText.prepare(text, englishWords);
        // Preserve longer natural phrases so the voice does not restart every
        // few words. Sentence and clause punctuation still ends a chunk early.
        List<String> chunks = splitEnglishChunks(text, 22);
        if (chunks.isEmpty()) throw new IOException("EMPTY_AUDIO: 英文配音没有可合成的词");
        List<GeneratedAudio> parts = new ArrayList<>(chunks.size());
        int sampleRate = 0;
        long sampleCount = 0;
        for (String chunk : chunks) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("英文配音已取消");
            boolean hasUnknown = EnglishSpeechText.hasUnknownWords(chunk, englishWords);
            GeneratedAudio audio = null;
            try {
                if (hasUnknown) {
                    if (androidEnglishFallback == null) androidEnglishFallback = new AndroidEnglishFallback(context);
                    audio = androidEnglishFallback.synthesize(EnglishSpeechText.forDeviceTts(chunk));
                } else {
                    audio = engine.generate(chunk, speaker, 1.0f);
                }
            } catch (Exception primaryError) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("英文配音已取消");
                Log.w(TAG, "Primary English synthesis failed; retrying with the bundled voice", primaryError);
            }
            if (audio == null || !isCompleteEnough(audio, chunk)) {
                // A second, slightly slower pass helps recover short/truncated
                // outputs. OOV phrases may use the bundled voice as a last resort.
                try {
                    GeneratedAudio retry = engine.generate(chunk, speaker, 0.9f);
                    if (hasAudio(retry)) audio = retry;
                } catch (Exception retryError) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("英文配音已取消");
                    Log.w(TAG, "Bundled English retry failed", retryError);
                }
            }
            if (!hasAudio(audio) || (!hasUnknown && !isCompleteEnough(audio, chunk))) {
                throw new IOException("INVALID_AUDIO: 英文分段输出过短，拒绝保存不完整配音");
            }
            if (hasUnknown && !isCompleteEnough(audio, chunk))
                Log.w(TAG, "Bundled English voice returned a short but valid OOV phrase; keeping it to avoid stopping playback");
            if (sampleRate == 0) sampleRate = audio.getSampleRate();
            parts.add(audio);
            sampleCount += Math.max(1, Math.round((double) audio.getSamples().length * sampleRate / audio.getSampleRate()));
        }
        int gapSamples = Math.max(1, sampleRate / 25); // 40 ms phrase boundary
        int edgeSamples = Math.max(1, sampleRate / 12); // Keep a short guard around the first and final phonemes.
        sampleCount += (long) gapSamples * Math.max(0, parts.size() - 1) + 2L * edgeSamples;
        if (sampleCount > Integer.MAX_VALUE) throw new IOException("INVALID_AUDIO: 英文配音长度超出安全范围");
        float[] joined = new float[(int) sampleCount];
        int offset = edgeSamples;
        for (int i = 0; i < parts.size(); i++) {
            GeneratedAudio audio = parts.get(i);
            float[] part = audio.getSamples();
            int size = Math.max(1, (int) Math.round((double) part.length * sampleRate / audio.getSampleRate()));
            for (int n = 0; n < size; n++) {
                double position = (double) n * audio.getSampleRate() / sampleRate;
                int left = Math.min(part.length - 1, (int) position), right = Math.min(part.length - 1, left + 1);
                float fraction = (float) (position - left);
                joined[offset++] = part[left] + (part[right] - part[left]) * fraction;
            }
            if (i + 1 < parts.size()) offset += gapSamples;
        }
        return new GeneratedAudio(joined, sampleRate);
    }

    private List<String> splitEnglishChunks(String text, int maxWords) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) return chunks;
        Matcher matcher = WORD_TOKEN.matcher(text.trim());
        StringBuilder chunk = new StringBuilder();
        int words = 0;
        while (matcher.find()) {
            String token = matcher.group();
            if (chunk.length() > 0) chunk.append(' ');
            chunk.append(token);
            if (token.matches(".*[\\p{L}\\p{N}].*")) words++;
            String bareToken = token.replaceAll("^[\\\"'“‘(\\[\\{]+|[\\\"'”’)\\]}]+$", "");
            boolean sentenceEnd = bareToken.matches(".*[.!?…]$") && !ABBREVIATION.matcher(bareToken).matches() && !bareToken.matches("(?i)(?:[a-z]\\.){2,}");
            boolean phraseEnd = words >= 7 && bareToken.matches(".*[,;:]$");
            if (words >= maxWords || sentenceEnd || phraseEnd) {
                addEnglishChunk(chunks, chunk.toString(), false);
                chunk.setLength(0);
                words = 0;
            }
        }
        if (chunk.length() > 0) addEnglishChunk(chunks, chunk.toString(), true);
        return chunks;
    }

    private void addEnglishChunk(List<String> chunks, String value, boolean finalChunk) {
        int start = 0;
        while (start < value.length()) {
            int cp = value.codePointAt(start);
            if (Character.isLetterOrDigit(cp)) break;
            start += Character.charCount(cp);
        }
        if (start >= value.length()) return;
        String chunk = value.substring(start).trim();
        if (finalChunk && !chunk.matches("(?s).*[.!?…][\\\"'”’)]*$")) chunk += ".";
        chunks.add(chunk);
    }

    private boolean isCompleteEnough(GeneratedAudio audio, String text) {
        if (!hasAudio(audio)) return false;
        int words = 0;
        Matcher matcher = WORD_TOKEN.matcher(text == null ? "" : text);
        while (matcher.find()) if (matcher.group().matches(".*[\\p{L}\\p{N}].*")) words++;
        double seconds = (double) audio.getSamples().length / audio.getSampleRate();
        // Conservative lower bound: reject empty or obviously clipped chunks,
        // without penalizing short interjections or fast model output.
        return seconds >= Math.max(0.12, words * 0.08);
    }

    private boolean hasAudio(GeneratedAudio audio) {
        return audio != null && audio.getSamples() != null && audio.getSamples().length > 0 && audio.getSampleRate() > 0;
    }

    void release() {
        synchronized (lock) {
            if (english != null) { english.release(); english = null; }
            if (chinese != null) { chinese.release(); chinese = null; }
            if (androidEnglishFallback != null) { androidEnglishFallback.release(); androidEnglishFallback = null; }
        }
    }

    private OfflineTts createEnglish() throws IOException {
        OfflineTtsModelConfig.Builder model = OfflineTtsModelConfig.builder()
                .setNumThreads(inferenceThreads())
                .setProvider("cpu");
        String lexicon = asset("tts/en/lexicon-en-us.txt").getAbsolutePath();
        if ("kokoro".equals(BuildConfig.ENGLISH_TTS_ENGINE)) {
            String dir = "tts/en/kokoro-en-v0_19/";
            OfflineTtsKokoroModelConfig kokoro = OfflineTtsKokoroModelConfig.builder()
                    .setModel(asset(dir + "model.onnx").getAbsolutePath())
                    .setVoices(asset(dir + "voices.bin").getAbsolutePath())
                    .setTokens(asset(dir + "tokens.txt").getAbsolutePath())
                    .setLexicon(lexicon)
                    .setLang("eng")
                    .build();
            model.setKokoro(kokoro);
        } else if ("kitten".equals(BuildConfig.ENGLISH_TTS_ENGINE)) {
            String dir = "tts/en/kitten-nano-en-v0_2-fp16/";
            OfflineTtsKittenModelConfig kitten = OfflineTtsKittenModelConfig.builder()
                    .setModel(asset(dir + "model.fp16.onnx").getAbsolutePath())
                    .setVoices(asset(dir + "voices.bin").getAbsolutePath())
                    .setTokens(asset(dir + "tokens.txt").getAbsolutePath())
                    .setLexicon(lexicon)
                    .build();
            model.setKitten(kitten);
        } else {
            throw new IllegalStateException("未知英语离线语音版本：" + BuildConfig.ENGLISH_TTS_ENGINE);
        }
        return new OfflineTts(OfflineTtsConfig.builder().setModel(model.build()).setMaxNumSentences(1).build());
    }

    private OfflineTts createChinese() throws IOException {
        String dir = "tts/zh/matcha-icefall-zh-baker/";
        File modelFile = asset(dir + "model-steps-3.onnx");
        File vocoder = asset("tts/zh/vocos-22khz-univ.onnx");
        File tokens = asset(dir + "tokens.txt");
        File lexicon = asset(dir + "lexicon.txt");
        File dateFst = asset(dir + "date.fst");
        File numberFst = asset(dir + "number.fst");
        File phoneFst = asset(dir + "phone.fst");
        OfflineTtsMatchaModelConfig matcha = OfflineTtsMatchaModelConfig.builder()
                .setAcousticModel(modelFile.getAbsolutePath())
                .setVocoder(vocoder.getAbsolutePath())
                .setTokens(tokens.getAbsolutePath())
                .setLexicon(lexicon.getAbsolutePath())
                .build();
        OfflineTtsModelConfig model = OfflineTtsModelConfig.builder()
                .setMatcha(matcha)
                .setNumThreads(inferenceThreads())
                .setProvider("cpu")
                .build();
        String rules = dateFst.getAbsolutePath() + "," + numberFst.getAbsolutePath() + "," + phoneFst.getAbsolutePath();
        return new OfflineTts(OfflineTtsConfig.builder().setModel(model).setRuleFsts(rules).setMaxNumSentences(100).build());
    }

    private File asset(String assetPath) throws IOException {
        if (!assetPath.startsWith("tts/") || assetPath.contains("..")) throw new IOException("无效的离线模型路径");
        String variant = BuildConfig.ENGLISH_TTS_ENGINE;
        File root = new File(context.getFilesDir(), "tts-models");
        File target = new File(root, variant + "/" + assetPath.substring(4)).getCanonicalFile();
        if (!target.toPath().startsWith(root.getCanonicalFile().toPath())) throw new IOException("离线模型路径越界");
        File marker = new File(target.getAbsolutePath() + ".ok");
        if (target.isFile() && target.length() > 0 && marker.isFile()) return target;
        File parent = target.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) throw new IOException("无法创建离线模型目录");
        File partial = new File(target.getAbsolutePath() + ".part");
        if (partial.exists()) partial.delete();
        try (InputStream input = context.getAssets().open(assetPath); FileOutputStream output = new FileOutputStream(partial)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        if (partial.length() == 0) { partial.delete(); throw new IOException("离线模型文件为空：" + assetPath); }
        if (target.exists() && !target.delete()) { partial.delete(); throw new IOException("无法替换离线模型文件：" + assetPath); }
        if (!partial.renameTo(target)) { partial.delete(); throw new IOException("离线模型文件落盘失败：" + assetPath); }
        if (marker.exists()) marker.delete();
        if (!marker.createNewFile()) throw new IOException("离线模型校验标记写入失败：" + assetPath);
        return target;
    }

    private static int inferenceThreads() {
        return Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
    }
}
