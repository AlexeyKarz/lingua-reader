package com.example.reader.dictionary;

import java.util.List;

public record DictionaryEntry(
        long id,
        String entryKey,
        String sourceLang,
        String targetLang,
        String surface,
        String normalized,
        String lemma,
        String partOfSpeech,
        String gender,
        String baseSurface,
        String baseNormalized,
        List<String> formTags,
        List<String> definitions,
        List<String> examples,
        List<String> translations,
        String sourceName,
        String sourceUrl,
        List<DictionaryPronunciation> pronunciations
) {
    public DictionaryEntry(long id, String entryKey, String sourceLang, String targetLang,
            String surface, String normalized, String lemma, String partOfSpeech, String gender,
            String baseSurface, String baseNormalized, List<String> formTags, List<String> definitions,
            List<String> examples, List<String> translations, String sourceName, String sourceUrl) {
        this(id, entryKey, sourceLang, targetLang, surface, normalized, lemma, partOfSpeech, gender,
                baseSurface, baseNormalized, formTags, definitions, examples, translations, sourceName, sourceUrl, List.of());
    }

    public DictionaryEntry withPronunciations(List<DictionaryPronunciation> values) {
        return new DictionaryEntry(id, entryKey, sourceLang, targetLang, surface, normalized, lemma,
                partOfSpeech, gender, baseSurface, baseNormalized, formTags, definitions, examples,
                translations, sourceName, sourceUrl, values);
    }
}
