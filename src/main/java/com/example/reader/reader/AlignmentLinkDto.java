package com.example.reader.reader;

public record AlignmentLinkDto(
        long leftId,
        long rightId,
        double score,
        String groupId
) {
    public AlignmentLinkDto(long leftId, long rightId, double score) { this(leftId, rightId, score, null); }
}
