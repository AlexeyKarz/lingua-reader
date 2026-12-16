package com.example.reader.reader;

import java.util.*;

/** Page boundaries are between complete alignment groups, not fixed sentence offsets. */
final class AlignedPagination {
    record Slice(int start, int end) {}

    static List<Slice> pages(List<Long> sentenceIds, List<AlignmentLinkDto> links, int size) {
        if (size < 1) throw new IllegalArgumentException("Page size must be positive");
        Map<Long, Integer> positions = new HashMap<>();
        for (int i = 0; i < sentenceIds.size(); i++) positions.put(sentenceIds.get(i), i);
        Map<String, int[]> spans = new HashMap<>();
        for (var link : links) {
            Integer position = positions.get(link.leftId());
            if (position == null) continue;
            // Legacy alignments have no group ID; a shared counterpart still must stay together.
            include(spans, "target:" + link.rightId(), position);
            if (link.groupId() != null) include(spans, "group:" + link.groupId(), position);
        }
        int[] ends = new int[sentenceIds.size()];
        for (var span : spans.values()) ends[span[0]] = Math.max(ends[span[0]], span[1]);
        boolean[] blocked = new boolean[sentenceIds.size() + 1];
        int furthest = -1;
        for (int i = 0; i < sentenceIds.size(); i++) {
            furthest = Math.max(furthest, ends[i]);
            blocked[i + 1] = furthest > i;
        }
        List<Slice> pages = new ArrayList<>();
        for (int start = 0; start < sentenceIds.size();) {
            int end = Math.min(sentenceIds.size(), start + size);
            while (blocked[end]) end++;
            pages.add(new Slice(start, end));
            start = end;
        }
        return pages;
    }

    private static void include(Map<String, int[]> spans, String key, int position) {
        int[] span = spans.computeIfAbsent(key, ignored -> new int[]{position, position});
        span[0] = Math.min(span[0], position);
        span[1] = Math.max(span[1], position);
    }
}
