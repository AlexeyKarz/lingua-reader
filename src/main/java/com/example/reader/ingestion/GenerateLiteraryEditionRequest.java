package com.example.reader.ingestion;

import java.util.regex.Pattern;
import java.util.List;

public record GenerateLiteraryEditionRequest(
        String workTitle,
        String sourceLang,
        String targetLang,
        Integer year,
        String publisher,
        String translator,
        Boolean bodyOnly,
        Boolean replaceExisting,
        Integer maxSourceChars,
        Integer chunkMaxChars,
        Integer contextChars,
        String model,
        String cefrLevel,
        Boolean dictionaryWarmup,
        List<String> dictionaryTargetLangs
) {
    public GenerateLiteraryEditionRequest(String workTitle, String sourceLang, String targetLang,
            Integer year, String publisher, String translator, Boolean bodyOnly, Boolean replaceExisting,
            Integer maxSourceChars, Integer chunkMaxChars, Integer contextChars, String model, String cefrLevel) {
        this(workTitle, sourceLang, targetLang, year, publisher, translator, bodyOnly, replaceExisting,
                maxSourceChars, chunkMaxChars, contextChars, model, cefrLevel, false, List.of());
    }
    public GenerateLiteraryEditionRequest(String workTitle, String sourceLang, String targetLang,
            Integer year, String publisher, String translator, Boolean bodyOnly, Boolean replaceExisting,
            Integer maxSourceChars, Integer chunkMaxChars, Integer contextChars, String model) {
        this(workTitle, sourceLang, targetLang, year, publisher, translator, bodyOnly, replaceExisting,
                maxSourceChars, chunkMaxChars, contextChars, model, null);
    }
    public static final int DEFAULT_MAX_SOURCE_CHARS = 250_000;
    static final int LEGACY_DEFAULT_MAX_SOURCE_CHARS = 120_000;

    private static final String DEFAULT_TRANSLATOR = "AI literary translation";
    private static final int MAX_MODEL_LENGTH = 128;
    private static final Pattern MODEL_NAME_PATTERN = Pattern.compile("[A-Za-z0-9._:/+-]+");

    public GenerateLiteraryEditionRequest withDefaults() {
        String level = trimToNull(cefrLevel);
        if (level != null) level = level.toUpperCase(java.util.Locale.ROOT);
        String credit = trimToNull(translator);
        if (credit == null || credit.equals(DEFAULT_TRANSLATOR)) {
            credit = level == null ? DEFAULT_TRANSLATOR : "AI adaptation · " + level;
        }
        return new GenerateLiteraryEditionRequest(
                trimToNull(workTitle),
                lower(trimToNull(sourceLang)),
                lower(trimToNull(targetLang)),
                year,
                trimToNull(publisher),
                credit,
                bodyOnly == null || bodyOnly,
                replaceExisting == null || replaceExisting,
                maxSourceChars == null ? DEFAULT_MAX_SOURCE_CHARS : maxSourceChars,
                chunkMaxChars == null ? 1_800 : chunkMaxChars,
                contextChars == null ? 600 : contextChars,
                trimToNull(model),
                level,
                Boolean.TRUE.equals(dictionaryWarmup),
                dictionaryTargetLangs == null ? List.of() : dictionaryTargetLangs.stream()
                        .filter(value -> value != null && !value.isBlank())
                        .map(value -> lower(value.trim()))
                        .filter(value -> !value.equals(lower(trimToNull(targetLang))))
                        .distinct().toList()
        );
    }

    public void validate() {
        if (Boolean.TRUE.equals(dictionaryWarmup)) {
            if (dictionaryTargetLangs == null || dictionaryTargetLangs.isEmpty()) {
                throw new IllegalArgumentException("dictionaryTargetLangs is required when dictionaryWarmup is enabled");
            }
            if (dictionaryTargetLangs.stream().anyMatch(value -> !value.matches("[a-z]{2,3}(?:-[a-z0-9]+)*"))) {
                throw new IllegalArgumentException("Invalid dictionary target language");
            }
        }
        if (cefrLevel != null && !java.util.Set.of("A1", "A2", "A2/B1", "B1", "B2", "C1", "C2").contains(cefrLevel)) {
            throw new IllegalArgumentException("cefrLevel must be A1, A2, A2/B1, B1, B2, C1, or C2");
        }
        if (workTitle == null || workTitle.isBlank()) {
            throw new IllegalArgumentException("workTitle is required");
        }
        if (sourceLang == null || sourceLang.isBlank()) {
            throw new IllegalArgumentException("sourceLang is required");
        }
        if (targetLang == null || targetLang.isBlank()) {
            throw new IllegalArgumentException("targetLang is required");
        }
        if (sourceLang.equals(targetLang)) {
            throw new IllegalArgumentException("sourceLang and targetLang must differ");
        }
        if (maxSourceChars == null || maxSourceChars < 1) {
            throw new IllegalArgumentException("maxSourceChars must be >= 1");
        }
        if (chunkMaxChars == null || chunkMaxChars < 1) {
            throw new IllegalArgumentException("chunkMaxChars must be >= 1");
        }
        if (contextChars == null || contextChars < 0) {
            throw new IllegalArgumentException("contextChars must be >= 0");
        }
        if (model != null) {
            if (model.length() > MAX_MODEL_LENGTH) {
                throw new IllegalArgumentException("model must be at most " + MAX_MODEL_LENGTH + " characters");
            }
            if (!MODEL_NAME_PATTERN.matcher(model).matches()) {
                throw new IllegalArgumentException("model contains unsupported characters");
            }
        }
    }

    public IngestionRequest toJobRequest() {
        return new IngestionRequest(
                workTitle,
                targetLang,
                "ai-literary://" + sourceLang + "/" + targetLang + "/" + workTitle,
                year,
                publisher,
                translator,
                null,
                null,
                sourceLang,
                "prose",
                dictionaryWarmup,
                dictionaryTargetLangs
        );
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(java.util.Locale.ROOT);
    }
}
