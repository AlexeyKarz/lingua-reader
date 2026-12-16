package com.example.reader.dictionary;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DictionaryPronunciationTest {
    @Test
    void preservesIpaVariantsQualifiersAndFormsWithoutTreatingAudioAsIpa() throws Exception {
        var sounds = new ObjectMapper().readTree("""
                [{"ipa":" [haˈloː] ","tags":["Germany"],"raw_tags":["Germany","standard"],"note":"careful speech"},
                 {"ipa":"[haˈloː]","tags":["Germany"],"raw_tags":["standard"],"note":"careful speech"},
                 {"ipa":"/other/","tags":["regional"],"form":"plural"},
                 {"audio":"test.ogg"},{"rhymes":"oː"},{"ipa":42},{"ipa":" "},null]
                """);
        assertThat(DictionaryPronunciation.fromSounds(sounds)).containsExactly(
                new DictionaryPronunciation("[haˈloː]", List.of("Germany", "standard", "careful speech"), ""),
                new DictionaryPronunciation("/other/", List.of("regional"), "plural"));
        assertThat(DictionaryPronunciation.fromSounds(new ObjectMapper().readTree("null"))).isEmpty();
    }
}
