package com.example.reader.ingestion;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GenerateLiteraryEditionRequestTest {
    @Test
    void normalizesGeneratedDictionaryOptionsAndKeepsThemInJobRequest() {
        var request = new GenerateLiteraryEditionRequest("Story", "en", "el", null, null,
                null, null, null, null, null, null, null, "A2/B1", true,
                java.util.Arrays.asList(" EN ", "ru", "EL", "en", null, "")).withDefaults();
        request.validate();
        assertThat(request.dictionaryTargetLangs()).containsExactly("en", "ru");
        assertThat(request.toJobRequest().dictionaryWarmup()).isTrue();
        assertThat(request.toJobRequest().dictionaryTargetLangs()).containsExactly("en", "ru");
        var invalid = new GenerateLiteraryEditionRequest("Story", "en", "el", null, null,
                null, null, null, null, null, null, null, null, true, java.util.List.of("el")).withDefaults();
        assertThatThrownBy(invalid::validate).hasMessageContaining("dictionaryTargetLangs");
    }

    @Test
    void normalizesAdaptationLevelAndKeepsFaithfulCreditSeparate() {
        var adapted = new GenerateLiteraryEditionRequest("Story", "en", "el", null, null,
                "AI literary translation", null, null, null, null, null, null, " a2/b1 ").withDefaults();
        adapted.validate();
        assertThat(adapted.cefrLevel()).isEqualTo("A2/B1");
        assertThat(adapted.translator()).isEqualTo("AI adaptation · A2/B1");
        assertThat(adapted.withDefaults()).isEqualTo(adapted);
        assertThat(CefrAdaptation.instructions(adapted.cefrLevel()))
                .contains("upper A2 / early B1", "Do not summarize or abridge", "preserve every event");
        assertThat(CefrAdaptation.instructions(null)).isEmpty();
    }

    @Test
    void rejectsUnsupportedLevelBeforeCallingAi() {
        var invalid = new GenerateLiteraryEditionRequest("Story", "en", "el", null, null,
                null, null, null, null, null, null, null, "beginner").withDefaults();
        assertThatThrownBy(invalid::validate).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cefrLevel");
    }

    @Test
    void withDefaultsNormalizesFieldsAndBuildsJobRequest() {
        GenerateLiteraryEditionRequest normalized = new GenerateLiteraryEditionRequest(
                " A Book ",
                " DE ",
                " EN ",
                1915,
                " Publisher ",
                " ",
                null,
                null,
                null,
                null,
                null,
                " gpt-4o "
        ).withDefaults();

        assertThat(normalized.workTitle()).isEqualTo("A Book");
        assertThat(normalized.sourceLang()).isEqualTo("de");
        assertThat(normalized.targetLang()).isEqualTo("en");
        assertThat(normalized.publisher()).isEqualTo("Publisher");
        assertThat(normalized.translator()).isEqualTo("AI literary translation");
        assertThat(normalized.bodyOnly()).isTrue();
        assertThat(normalized.replaceExisting()).isTrue();
        assertThat(normalized.maxSourceChars()).isEqualTo(250_000);
        assertThat(normalized.chunkMaxChars()).isEqualTo(1_800);
        assertThat(normalized.contextChars()).isEqualTo(600);
        assertThat(normalized.model()).isEqualTo("gpt-4o");

        IngestionRequest jobRequest = normalized.toJobRequest();
        assertThat(jobRequest.workTitle()).isEqualTo("A Book");
        assertThat(jobRequest.lang()).isEqualTo("en");
        assertThat(jobRequest.fileSpec()).isEqualTo("ai-literary://de/en/A Book");
        assertThat(jobRequest.year()).isEqualTo(1915);
        assertThat(jobRequest.publisher()).isEqualTo("Publisher");
        assertThat(jobRequest.translator()).isEqualTo("AI literary translation");
        assertThat(jobRequest.originalLang()).isEqualTo("de");
    }

    @Test
    void validateRejectsMissingAndUnsafeInputs() {
        assertThatThrownBy(() -> new GenerateLiteraryEditionRequest(
                "Book", "en", "en", null, null, null,
                null, null, 1, 1, 0, null
        ).withDefaults().validate())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("sourceLang and targetLang must differ");

        assertThatThrownBy(() -> new GenerateLiteraryEditionRequest(
                "Book", "de", "en", null, null, null,
                null, null, 0, 1, 0, null
        ).withDefaults().validate())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxSourceChars must be >= 1");

        assertThatThrownBy(() -> new GenerateLiteraryEditionRequest(
                "Book", "de", "en", null, null, null,
                null, null, 1, 1, 0, "bad model"
        ).withDefaults().validate())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("model contains unsupported characters");
    }
}
