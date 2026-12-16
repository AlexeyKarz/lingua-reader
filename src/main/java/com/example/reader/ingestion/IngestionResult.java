package com.example.reader.ingestion;

public record IngestionResult(
        long workId,
        long editionId,
        int chapters,
        int paragraphs,
        int sentences,
        String warning
) {
    public IngestionResult(long workId, long editionId, int chapters, int paragraphs, int sentences) {
        this(workId, editionId, chapters, paragraphs, sentences, null);
    }
}
