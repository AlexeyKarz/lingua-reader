package com.example.reader.reader;

import com.example.reader.support.PostgresIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "translate.provider=stub",
        "mlr.admin.enabled=false"
})
@AutoConfigureMockMvc
class CatalogReaderIntegrationTest extends PostgresIntegrationTest {

    private final List<String> createdTitles = new ArrayList<>();

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @AfterEach
    void cleanup() {
        createdTitles.forEach(this::deleteWork);
        createdTitles.clear();
    }

    @Test
    void catalogListsInsertedWorksWithLanguageEditions() throws Exception {
        long workId = insertWork("CI Test Catalog " + UUID.randomUUID(), "en");
        insertEdition(workId, "en");
        insertAiEdition(workId, "de");

        String body = mockMvc.perform(get("/api/catalog/books"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        JsonNode entry = findCatalogEntry(body, workId);
        List<String> langs = StreamSupport.stream(entry.get("langs").spliterator(), false)
                .map(JsonNode::asText)
                .toList();
        assertThat(entry.get("title").asText()).startsWith("CI Test Catalog ");
        assertThat(entry.get("author").asText()).isEqualTo("CI Author");
        assertThat(entry.get("description").asText()).isEqualTo("CI Description");
        assertThat(entry.get("year").asInt()).isEqualTo(2026);
        assertThat(entry.get("originalLang").asText()).isEqualTo("en");
        assertThat(langs).containsExactlyInAnyOrder("en", "de");
        assertThat(entry.get("editionMeta").get("en").get("aiGenerated").asBoolean()).isFalse();
        assertThat(entry.get("editionMeta").get("de").get("aiGenerated").asBoolean()).isTrue();
        assertThat(entry.get("editionMeta").get("de").get("format").asText()).isEqualTo("ai-literary");
    }

    @Test
    void readerPagesReturnAlignedSentencesFromDatabase() throws Exception {
        long workId = insertWork("CI Test Reader " + UUID.randomUUID(), "en");
        long srcEdition = insertEdition(workId, "en");
        long tgtEdition = insertEdition(workId, "de");

        long srcChapter = insertSegment(srcEdition, "chapter", 0, null, "Chapter 1");
        long srcParagraph = insertSegment(srcEdition, "paragraph", 0, srcChapter, "Source paragraph");
        long srcSentence = insertSegment(srcEdition, "sentence", 0, srcParagraph, "Hello database.");
        long secondSrcSentence = insertSegment(srcEdition, "sentence", 1, srcParagraph, "Second source sentence.");

        long tgtChapter = insertSegment(tgtEdition, "chapter", 0, null, "Kapitel 1");
        long tgtParagraph = insertSegment(tgtEdition, "paragraph", 0, tgtChapter, "Target paragraph");
        long tgtSentence = insertSegment(tgtEdition, "sentence", 0, tgtParagraph, "Hallo Datenbank.");
        long secondTgtSentence = insertSegment(tgtEdition, "sentence", 1, tgtParagraph, "Zweiter Zielsatz.");

        jdbc.update("update edition set body_start_segment_id = ? where id = ?", srcSentence, srcEdition);
        jdbc.update("update edition set body_start_segment_id = ? where id = ?", tgtSentence, tgtEdition);
        insertAlignment(workId, srcEdition, tgtEdition, srcSentence, tgtSentence, "dp-mlMiniLM-v1-en-de");
        insertAlignment(workId, srcEdition, tgtEdition, secondSrcSentence, secondTgtSentence, "dp-mlMiniLM-v1-en-de");

        String body = mockMvc.perform(get("/api/reader/pages")
                        .param("bookId", String.valueOf(workId))
                        .param("src", "en")
                        .param("tgt", "de")
                        .param("page", "0")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        JsonNode json = objectMapper.readTree(body);
        assertThat(json.get("bookId").asText()).isEqualTo(String.valueOf(workId));
        assertThat(json.get("src").asText()).isEqualTo("en");
        assertThat(json.get("tgt").asText()).isEqualTo("de");
        assertThat(json.get("totalSrc").asInt()).isEqualTo(2);
        assertThat(json.get("totalTgt").asInt()).isEqualTo(2);
        assertThat(json.get("targetAiGenerated").asBoolean()).isFalse();
        assertThat(json.get("left").get(0).get("text").asText()).isEqualTo("Hello database.");
        assertThat(json.get("left").get(0).get("chapterTitle").asText()).isEqualTo("Chapter 1");
        assertThat(json.get("right").get(0).get("text").asText()).isEqualTo("Hallo Datenbank.");
        assertThat(json.get("alignments").get(0).get("leftId").asLong()).isEqualTo(srcSentence);
        assertThat(json.get("alignments").get(0).get("rightId").asLong()).isEqualTo(tgtSentence);
    }

    @Test
    void readerPagesShowTargetTextWhenEditionsExistWithoutAlignments() throws Exception {
        long workId = insertWork("CI Test Reader Unaligned " + UUID.randomUUID(), "el");
        long srcEdition = insertEdition(workId, "el");
        long tgtEdition = insertAiEdition(workId, "en");

        long srcChapter = insertSegment(srcEdition, "chapter", 0, null, "Chapter 1");
        long srcParagraph = insertSegment(srcEdition, "paragraph", 0, srcChapter, "Source paragraph");
        long srcSentence = insertSegment(srcEdition, "sentence", 0, srcParagraph, "Πρώτη πρόταση.");

        long tgtChapter = insertSegment(tgtEdition, "chapter", 0, null, "Chapter 1");
        long tgtParagraph = insertSegment(tgtEdition, "paragraph", 0, tgtChapter, "Target paragraph");
        long tgtSentence = insertSegment(tgtEdition, "sentence", 0, tgtParagraph, "First sentence.");

        jdbc.update("update edition set body_start_segment_id = ? where id = ?", srcSentence, srcEdition);
        jdbc.update("update edition set body_start_segment_id = ? where id = ?", tgtSentence, tgtEdition);

        String body = mockMvc.perform(get("/api/reader/pages")
                        .param("bookId", String.valueOf(workId))
                        .param("src", "el")
                        .param("tgt", "en")
                        .param("page", "0")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        JsonNode json = objectMapper.readTree(body);
        assertThat(json.get("left").get(0).get("text").asText()).isEqualTo("Πρώτη πρόταση.");
        assertThat(json.get("right").get(0).get("text").asText()).isEqualTo("First sentence.");
        assertThat(json.get("alignments")).isEmpty();
        assertThat(json.get("totalSrc").asInt()).isEqualTo(1);
        assertThat(json.get("totalTgt").asInt()).isEqualTo(1);
        assertThat(json.get("targetAiGenerated").asBoolean()).isTrue();
    }

    @Test
    void readerUsesSourceEditionAlignedToSelectedTargetInsteadOfNewestSourceEdition() throws Exception {
        long workId = insertWork("CI Test Reader Edition Pair " + UUID.randomUUID(), "es");
        long alignedSource = insertEdition(workId, "es");
        long english = insertAiEdition(workId, "en");

        long sourceChapter = insertSegment(alignedSource, "chapter", 0, null, "I");
        long sourceParagraph = insertSegment(alignedSource, "paragraph", 0, sourceChapter, "Texto fuente");
        long sourceSentence = insertSegment(alignedSource, "sentence", 0, sourceParagraph, "Texto fuente.");
        long targetChapter = insertSegment(english, "chapter", 0, null, "I");
        long targetParagraph = insertSegment(english, "paragraph", 0, targetChapter, "Target text");
        long targetSentence = insertSegment(english, "sentence", 0, targetParagraph, "Target text.");
        jdbc.update("update edition set body_start_segment_id = ? where id = ?", sourceSentence, alignedSource);
        jdbc.update("update edition set body_start_segment_id = ? where id = ?", targetSentence, english);
        insertAlignment(workId, alignedSource, english, sourceSentence, targetSentence, "ai-literary-v1-es-en");

        long newerSource = insertEdition(workId, "es", "test://newer/es", "epub", null);
        long newerChapter = insertSegment(newerSource, "chapter", 0, null, "I");
        long newerParagraph = insertSegment(newerSource, "paragraph", 0, newerChapter, "New source");
        long newerSentence = insertSegment(newerSource, "sentence", 0, newerParagraph, "New source.");
        jdbc.update("update edition set body_start_segment_id = ? where id = ?", newerSentence, newerSource);

        String body = mockMvc.perform(get("/api/reader/pages")
                        .param("bookId", String.valueOf(workId))
                        .param("src", "es")
                        .param("tgt", "en")
                        .param("page", "0")
                        .param("size", "10"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode json = objectMapper.readTree(body);
        assertThat(json.get("left").get(0).get("text").asText()).isEqualTo("Texto fuente.");
        assertThat(json.get("alignments")).hasSize(1);

        // The same stored link must work with AI on the left, even after re-uploading the original.
        String reversed = mockMvc.perform(get("/api/reader/pages")
                        .param("bookId", String.valueOf(workId)).param("src", "en").param("tgt", "es")
                        .param("size", "10"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode reverseJson = objectMapper.readTree(reversed);
        assertThat(reverseJson.get("left").get(0).get("text").asText()).isEqualTo("Target text.");
        assertThat(reverseJson.get("right").get(0).get("text").asText()).isEqualTo("Texto fuente.");
        assertThat(reverseJson.get("alignments").get(0).get("leftId").asLong()).isEqualTo(targetSentence);
        assertThat(reverseJson.get("alignments").get(0).get("rightId").asLong()).isEqualTo(sourceSentence);
    }

    private JsonNode findCatalogEntry(String body, long workId) throws Exception {
        JsonNode root = objectMapper.readTree(body);
        return StreamSupport.stream(root.spliterator(), false)
                .filter(entry -> entry.get("workId").asLong() == workId)
                .findFirst()
                .orElseThrow();
    }

    private long insertWork(String title, String originalLang) {
        createdTitles.add(title);
        Long id = jdbc.queryForObject(
                """
                insert into work(title, author, description, pub_year, original_lang, public_domain)
                values (?, ?, ?, ?, ?, true)
                returning id
                """,
                Long.class,
                title,
                "CI Author",
                "CI Description",
                2026,
                originalLang
        );
        assertThat(id).isNotNull();
        return id;
    }

    @Test
    void readerKeepsReverseManyToOneMatchTogetherAndReportsActualPageCount() throws Exception {
        long work = insertWork("CI Test Group Pages " + UUID.randomUUID(), "en");
        long en = insertEdition(work, "en"), el = insertEdition(work, "el");
        long english = insertSegment(en, "sentence", 0, null, "‘That is very strange!’ he thought.");
        long nextEnglish = insertSegment(en, "sentence", 1, null, "Another sentence.");
        long title = insertSegment(el, "sentence", 0, null, "Title excluded by body start");
        long quote = insertSegment(el, "sentence", 1, null, "«Τι παράξενο!»");
        long thought = insertSegment(el, "sentence", 2, null, "σκέφτηκε.");
        long nextGreek = insertSegment(el, "sentence", 3, null, "Άλλη πρόταση.");
        jdbc.update("update edition set body_start_segment_id = ? where id = ?", quote, el);
        insertAlignment(work, en, el, english, quote, "reprocess-test");
        insertAlignment(work, en, el, english, thought, "reprocess-test");
        insertAlignment(work, en, el, nextEnglish, nextGreek, "reprocess-test");
        // Legacy null group IDs must also work in reverse reading direction.
        var first = readerPage(work, "el", "en", 0, 1);
        assertThat(first.get("totalPages").asInt()).isEqualTo(2);
        assertThat(first.get("left").size()).isEqualTo(2);
        assertThat(first.get("left").get(0).get("id").asLong()).isEqualTo(quote).isNotEqualTo(title);
        assertThat(first.get("right").size()).isEqualTo(1);
        var second = readerPage(work, "el", "en", 1, 1);
        assertThat(second.get("sourceOffset").asInt()).isEqualTo(2);
        assertThat(second.get("left").get(0).get("id").asLong()).isEqualTo(nextGreek);
        assertThat(second.get("right").get(0).get("id").asLong()).isEqualTo(nextEnglish);
        assertThat(readerPage(work, "el", "en", 99, 1).get("page").asInt()).isEqualTo(1);
        assertThat(readerPage(work, "en", "el", 0, 1).get("right").size()).isEqualTo(2);
    }

    private JsonNode readerPage(long work, String src, String tgt, int page, int size) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/api/reader/pages")
                        .param("bookId", String.valueOf(work)).param("src", src).param("tgt", tgt)
                        .param("page", String.valueOf(page)).param("size", String.valueOf(size)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private long insertEdition(long workId, String lang) {
        return insertEdition(workId, lang, "test://" + workId + "/" + lang, "epub", null);
    }

    private long insertAiEdition(long workId, String lang) {
        return insertEdition(workId, lang, "ai-literary://el/" + lang + "/" + workId, "ai-literary", "AI literary translation");
    }

    private long insertEdition(long workId, String lang, String sourceUri, String format, String translator) {
        Long id = jdbc.queryForObject(
                """
                insert into edition(work_id, lang, source_uri, format, translator)
                values (?, ?, ?, ?, ?)
                returning id
                """,
                Long.class,
                workId,
                lang,
                sourceUri,
                format,
                translator
        );
        assertThat(id).isNotNull();
        return id;
    }

    private long insertSegment(long editionId, String level, int ord, Long parentId, String text) {
        Long id = jdbc.queryForObject(
                """
                insert into segment(edition_id, level, ord, parent_id, text)
                values (?, cast(? as segment_level), ?, ?, ?)
                returning id
                """,
                Long.class,
                editionId,
                level,
                ord,
                parentId,
                text
        );
        assertThat(id).isNotNull();
        return id;
    }

    private void insertAlignment(
            long workId,
            long srcEdition,
            long tgtEdition,
            long srcSentence,
            long tgtSentence,
            String method
    ) {
        jdbc.update(
                """
                insert into alignment(
                  work_id, edition_src_id, edition_tgt_id, left_segment_id, right_segment_id, method, score
                )
                values (?, ?, ?, ?, ?, ?, ?)
                """,
                workId,
                srcEdition,
                tgtEdition,
                srcSentence,
                tgtSentence,
                method,
                0.99
        );
    }

    private void deleteWork(String title) {
        jdbc.update(
                """
                delete from alignment
                where work_id in (select id from work where title = ?)
                """,
                title
        );
        jdbc.update(
                """
                delete from segment
                where edition_id in (
                  select e.id
                  from edition e
                  join work w on w.id = e.work_id
                  where w.title = ?
                )
                """,
                title
        );
        jdbc.update(
                """
                delete from edition
                where work_id in (select id from work where title = ?)
                """,
                title
        );
        jdbc.update("delete from work where title = ?", title);
    }
}
