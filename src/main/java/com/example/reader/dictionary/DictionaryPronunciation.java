package com.example.reader.dictionary;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/** Dictionary-sourced IPA; qualifiers belong to this pronunciation, not the whole entry. */
public record DictionaryPronunciation(String ipa, List<String> tags, String form) {
    public DictionaryPronunciation {
        tags = tags == null ? List.of() : List.copyOf(tags);
        form = form == null ? "" : form;
    }

    static List<DictionaryPronunciation> fromSounds(JsonNode sounds) {
        List<DictionaryPronunciation> result = new ArrayList<>();
        if (!sounds.isArray()) return result;
        for (JsonNode sound : sounds) {
            if (!sound.path("ipa").isTextual()) continue;
            String ipa = sound.path("ipa").asText().strip();
            if (ipa.isEmpty()) continue;
            List<String> tags = new ArrayList<>();
            for (String field : List.of("tags", "raw_tags")) {
                JsonNode values = sound.path(field);
                if (!values.isArray()) continue;
                for (JsonNode value : values) {
                    if (value.isTextual()) addTag(tags, value.asText());
                }
            }
            if (sound.path("note").isTextual()) addTag(tags, sound.path("note").asText());
            String form = sound.path("form").isTextual() ? sound.path("form").asText().strip() : "";
            var value = new DictionaryPronunciation(ipa, tags, form);
            if (!result.contains(value)) result.add(value);
        }
        return result;
    }

    private static void addTag(List<String> tags, String text) {
        String value = text.strip();
        if (!value.isEmpty() && !tags.contains(value)) tags.add(value);
    }
}
