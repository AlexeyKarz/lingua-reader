package com.example.reader.ingestion;

/** Versioned guidance is included in the literary cache key through bookContext. */
final class CefrAdaptation {
    private CefrAdaptation() {}

    static String instructions(String level) {
        if (level == null) return "";
        String language = switch (level) {
            case "A1" -> "Use very common concrete words, very short sentences and basic clauses. Repeat nouns when pronouns would be unclear.";
            case "A2" -> "Use common everyday words, short sentences, and simple connectors. Avoid nested clauses and unexplained idioms.";
            case "A2/B1" -> "Aim at upper A2 / early B1: everyday vocabulary, short connected sentences, and straightforward narration. Use occasional simple subordinate clauses.";
            case "B1" -> "Use familiar vocabulary and clear connected narration. Prefer straightforward clauses; paraphrase rare idioms and archaic expressions.";
            case "B2" -> "Use varied but accessible vocabulary and moderately complex sentences. Clarify rare or archaic expressions through natural paraphrase.";
            case "C1" -> "Retain nuanced vocabulary and complex grammar, but use clear contemporary language instead of unnecessarily obscure or archaic phrasing.";
            case "C2" -> "Retain the full linguistic richness and subtlety of the work in natural target-language prose.";
            default -> throw new IllegalArgumentException("Unsupported CEFR level");
        };
        return "Reading adaptation v1 — CEFR target " + level + ". " + language
                + " Simplify language, not the story: preserve every event, factual detail, speaker, point of view, and their order."
                + " You may split a long sentence into shorter sentences within the same passage. Do not summarize or abridge."
                + " Keep names consistent, retain dialogue/verse boundaries, and do not invent explanations, exercises, headings, or a CEFR label."
                + " Output only the adapted translation in the target language.";
    }
}
