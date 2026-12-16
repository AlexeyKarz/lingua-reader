package com.example.reader.reader;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.stream.LongStream;
import static org.assertj.core.api.Assertions.assertThat;

class AlignedPaginationTest {
    private List<Long> ids(int count) { return LongStream.rangeClosed(1, count).boxed().toList(); }
    private AlignmentLinkDto link(long left, long right, String group) {
        return new AlignmentLinkDto(left, right, 1, group);
    }

    @Test
    void happyPrinceGroupExtendsFirstPageWithoutRepeatingOnNextPage() {
        var pages = AlignedPagination.pages(ids(42), List.of(link(20, 100, "quote"), link(21, 100, "quote")), 20);
        assertThat(pages).containsExactly(new AlignedPagination.Slice(0, 21),
                new AlignedPagination.Slice(21, 41), new AlignedPagination.Slice(41, 42));
    }

    @Test
    void supportsLegacySharedTargetsAndTransitiveGroups() {
        var pages = AlignedPagination.pages(ids(6), List.of(link(2, 10, null), link(3, 10, null),
                link(3, 11, "group"), link(5, 12, "group")), 2);
        assertThat(pages).containsExactly(new AlignedPagination.Slice(0, 5), new AlignedPagination.Slice(5, 6));
    }

    @Test
    void coversEverySentenceExactlyOnceEvenWhenGroupIsBiggerThanPage() {
        var links = List.of(link(1, 100, "large"), link(8, 101, "large"));
        var pages = AlignedPagination.pages(ids(10), links, 2);
        assertThat(pages).containsExactly(new AlignedPagination.Slice(0, 8), new AlignedPagination.Slice(8, 10));
        assertThat(pages.stream().flatMap(p -> ids(10).subList(p.start(), p.end()).stream()).toList())
                .containsExactlyElementsOf(ids(10));
    }

    @Test
    void unalignedEmptyAndOutsideBodySentencesAreSafe() {
        assertThat(AlignedPagination.pages(List.of(), List.of(), 20)).isEmpty();
        assertThat(AlignedPagination.pages(ids(5), List.of(link(99, 100, "outside")), 2))
                .containsExactly(new AlignedPagination.Slice(0, 2), new AlignedPagination.Slice(2, 4),
                        new AlignedPagination.Slice(4, 5));
    }
}
