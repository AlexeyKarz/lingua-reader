package com.example.reader.ingestion;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SentenceBoundariesTest {
    private final EpubExtractor extractor = new EpubExtractor();

    @Test
    void greekQuotesStayWithTheirSentence() throws Exception {
        var sentences = extractor.splitSentences("el", "«Πού πας;» ρώτησε. «Εδώ!»");
        assertThat(sentences).extracting(EpubExtractor.Sent::text)
                .containsExactly("«Πού πας;» ρώτησε.", "«Εδώ!»");
        assertThat(sentences).extracting(EpubExtractor.Sent::ord).containsExactly(1, 2);
    }

    @Test
    void trailingClosingQuoteIsNotAnotherSentence() throws Exception {
        assertThat(extractor.splitSentences("el", "«Καλημέρα! »"))
                .extracting(EpubExtractor.Sent::text).containsExactly("«Καλημέρα!»");
    }

    @Test
    void preservesDifferentDialogueTurnsAndEllipsis() throws Exception {
        assertThat(extractor.splitSentences("el", "«Ίσως…» «Ναι.»"))
                .extracting(EpubExtractor.Sent::text).containsExactly("«Ίσως…»", "«Ναι.»");
    }

    @Test
    void happyPrinceAttributionStaysWithQuotation() throws Exception {
        assertThat(extractor.splitSentences("el", "Κοίταξε ψηλά. «Τι παράξενο!» σκέφτηκε. «Δεν βρέχει!»"))
                .extracting(EpubExtractor.Sent::text)
                .containsExactly("Κοίταξε ψηλά.", "«Τι παράξενο!» σκέφτηκε.", "«Δεν βρέχει!»");
    }

    @Test
    void uppercaseNarrationAndUnquotedSentencesStaySeparate() throws Exception {
        assertThat(extractor.splitSentences("el", "«Σταμάτα!» Εκείνος έφυγε. άλλη πρόταση."))
                .extracting(EpubExtractor.Sent::text)
                .containsExactly("«Σταμάτα!»", "Εκείνος έφυγε.", "άλλη πρόταση.");
    }

    @Test
    void handlesCurlyQuotesAndSpacedClosingQuote() throws Exception {
        assertThat(extractor.splitSentences("el", "“Έλα! ” είπε. «Γιατί;» ρώτησε."))
                .extracting(EpubExtractor.Sent::text)
                .containsExactly("“Έλα!” είπε.", "«Γιατί;» ρώτησε.");
    }

    @Test
    void englishModelPreservesAttribution() throws Exception {
        assertThat(extractor.splitSentences("en", "He looked up. ‘That is very strange!’ he thought."))
                .extracting(EpubExtractor.Sent::text)
                .containsExactly("He looked up.", "‘That is very strange!’ he thought.");
    }
}
