package com.fishtts.reader.trilingual;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Normalize English punctuation while leaving unknown words for the TTS model's pronunciation fallback. */
public final class EnglishSpeechText {
    private static final Pattern WORD = Pattern.compile("[\\p{sc=Latin}\\p{M}]+(?:['’][\\p{sc=Latin}\\p{M}]+)*");
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:[.,]\\d+)*");

    public static String prepare(String value, Set<String> words) {
        String text = value.replace('’', '\'').replaceAll("[\"“”„‘\\[\\]{}()<>]", " ")
                .replaceAll("(?<![\\p{L}\\p{M}])'|'(?![\\p{L}\\p{M}])", " ")
                .replaceAll("[-—–]+", " ");
        Matcher matcher = WORD.matcher(text);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            String word = matcher.group(), lower = word.toLowerCase(Locale.ROOT);
            if (words.contains(lower)) continue;
            String replacement;
            if (lower.endsWith("'s") && words.contains(lower.substring(0, lower.length() - 2))) {
                replacement = word.substring(0, word.length() - 2) + " fishttspossessivez";
            } else {
                // Do not turn proper names or uncommon words into a sequence of letter names.
                // Both offline engines can process the original word through their normal frontend.
                replacement = word;
            }
            matcher.appendReplacement(output, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(output);
        return output.toString();
    }

    /** Sherpa's lexicon frontend skips OOV words; route their whole phrase to Android's offline voice. */
    public static boolean hasUnknownWords(String value, Set<String> words) {
        Matcher matcher = WORD.matcher(value);
        while (matcher.find()) {
            String lower = matcher.group().toLowerCase(Locale.ROOT);
            if (!words.contains(lower)
                    && !(lower.endsWith("'s") && words.contains(lower.substring(0, lower.length() - 2)))) {
                return true;
            }
        }
        return NUMBER.matcher(value).find();
    }

    public static String forDeviceTts(String value) {
        return value.replaceAll("(?i)\\s+fishttspossessivez\\b", "'s");
    }
}
