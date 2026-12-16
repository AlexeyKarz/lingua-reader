package com.example.reader.ingestion;

import com.example.reader.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import com.example.reader.translate.TranslateService;
import com.example.reader.reader.ReaderRepository;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "translate.provider=stub",
        "mlr.admin.enabled=false"
})
class LiteraryEditionGenerationServiceIntegrationTest extends PostgresIntegrationTest {

    private final List<String> createdTitles = new ArrayList<>();

    @Autowired
    LiteraryEditionGenerationService service;

    @Autowired
    JdbcTemplate jdbc;

    @SpyBean
    TranslateService translateService;

    @SpyBean
    SemanticAlignmentClient alignmentClient;

    @Test
    void semanticGroupsArePersistedAndReadableInReverse() throws Exception {
        doReturn(true).when(alignmentClient).enabled();
        doAnswer(invocation -> {
            List<SemanticAlignmentClient.Sentence> source = invocation.getArgument(0);
            List<SemanticAlignmentClient.Sentence> target = invocation.getArgument(1);
            return new SemanticAlignmentClient.Response("semantic-passage-v1", "none", List.of(
                    new SemanticAlignmentClient.Group(source.stream().map(SemanticAlignmentClient.Sentence::id).toList(),
                            target.stream().map(SemanticAlignmentClient.Sentence::id).toList(), .88)));
        }).when(alignmentClient).align(anyList(), anyList(), anyString(), anyString());
        String title = "CI Semantic " + UUID.randomUUID();
        long work = insertWork(title, "en");
        long edition = insertEdition(work, "en", "test://semantic", "epub");
        long chapter = insertSegment(edition, "chapter", 1, null, "Garden");
        long paragraph = insertSegment(edition, "paragraph", 1, chapter, "He entered, sat, and smiled.");
        insertSegment(edition, "sentence", 1, paragraph, "He entered, sat, and smiled.");
        doReturn("Μπήκε. Κάθισε. Χαμογέλασε.").when(translateService).literary(anyString(), eq("en"), eq("el"), anyString(), isNull());
        var result = service.generate(new GenerateLiteraryEditionRequest(title,"en","el",null,null,null,
                true,true,10000,1800,600,null), null);
        var sentences = reader.fetchSentencePage(result.editionId(), null, 0, 20);
        var links = reader.fetchAlignmentsForLeftIdsAnyMethod(work, result.editionId(), edition,
                sentences.stream().map(com.example.reader.reader.SentenceDto::id).toList());
        assertThat(links).hasSize(3);
        assertThat(links).allSatisfy(link -> { assertThat(link.groupId()).isNotBlank(); assertThat(link.score()).isEqualTo(.88); });
        assertThat(links.stream().map(com.example.reader.reader.AlignmentLinkDto::groupId).distinct()).hasSize(1);
        assertThat(result.warning()).isNull();
        assertThat(jdbc.queryForObject("select count(*) from translation_passage where target_edition_id=?",Integer.class,result.editionId())).isEqualTo(1);
    }

    @Test
    void workerFailureDoesNotLosePaidTranslationAndWarnsAboutApproximation() throws Exception {
        doReturn(true).when(alignmentClient).enabled();
        doThrow(new IllegalStateException("worker down")).when(alignmentClient).align(anyList(), anyList(), anyString(), anyString());
        String title = "CI Semantic fallback " + UUID.randomUUID();
        long work = insertWork(title,"en");
        long edition = insertEdition(work,"en","test://fallback","epub");
        long chapter = insertSegment(edition,"chapter",1,null,"Garden");
        long paragraph = insertSegment(edition,"paragraph",1,chapter,"He entered.");
        insertSegment(edition,"sentence",1,paragraph,"He entered.");
        doReturn("Μπήκε.").when(translateService).literary(anyString(),eq("en"),eq("el"),anyString(),isNull());
        var result = service.generate(new GenerateLiteraryEditionRequest(title,"en","el",null,null,null,
                true,true,10000,1800,600,null), null);
        assertThat(result.sentences()).isEqualTo(1);
        assertThat(result.warning()).contains("approximate", "without regenerating");
        assertThat(jdbc.queryForObject("select max(score) from alignment where edition_tgt_id=?", Double.class, result.editionId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from translation_passage where target_edition_id=?",Integer.class,result.editionId())).isEqualTo(1);
    }

    @Autowired
    ReaderRepository reader;

    @Autowired
    IngestionJobRepository jobs;

    @Test
    void adaptsEnglishToGreekAndCoversEverySentenceInBothReadingDirections() throws Exception {
        String title = "CI Adaptation " + UUID.randomUUID();
        long workId = insertWork(title, "en");
        long english = insertEdition(workId, "en", "test://english", "epub");
        long chapter = insertSegment(english, "chapter", 1, null, "The garden");
        String passage = "The boy entered the garden, saw the tree, and smiled.";
        long paragraph = insertSegment(english, "paragraph", 1, chapter, passage);
        long originalSentence = insertSegment(english, "sentence", 1, paragraph, passage);
        doReturn("Το αγόρι μπήκε στον κήπο. Είδε το δέντρο. Χαμογέλασε.")
                .when(translateService).literary(eq(passage), eq("en"), eq("el"), anyString(), isNull());

        var request = new GenerateLiteraryEditionRequest(title, "en", "el", null, null,
                null, true, true, 10_000, 1800, 600, null, "A2/B1", true, List.of("en", "ru")).withDefaults();
        var result = service.generate(request, null);
        assertThat(result.sentences()).isEqualTo(3);
        assertThat(jdbc.queryForObject("select original_lang from work where id = ?", String.class, workId)).isEqualTo("en");
        assertThat(reader.fetchEditionMeta(result.editionId()).cefrLevel()).isEqualTo("A2/B1");
        assertThat(reader.fetchEditionMeta(result.editionId()).translator()).isEqualTo("AI adaptation · A2/B1");
        var greekSentences = reader.fetchSentencePage(result.editionId(), null, 0, 20);
        var reverseLinks = reader.fetchAlignmentsForLeftIdsAnyMethod(workId, result.editionId(), english,
                greekSentences.stream().map(com.example.reader.reader.SentenceDto::id).toList());
        assertThat(reverseLinks).hasSize(3);
        assertThat(reverseLinks).allSatisfy(link -> assertThat(link.rightId()).isEqualTo(originalSentence));
        var context = ArgumentCaptor.forClass(String.class);
        verify(translateService).literary(eq(passage), eq("en"), eq("el"), context.capture(), isNull());
        assertThat(context.getValue()).contains("CEFR target A2/B1", "Do not summarize or abridge");

        long jobId = jobs.createGenerated(request);
        try {
            assertThat(jobs.findById(jobId).cefrLevel()).isEqualTo("A2/B1");
            assertThat(jobs.findById(jobId).dictionaryWarmup()).isTrue();
            assertThat(jobs.findById(jobId).dictionaryTargetLangs()).containsExactly("en", "ru");
            jobs.markSucceeded(jobId, result, "Translation saved. Dictionary import warning: test");
            assertThat(jobs.findById(jobId).message()).contains("Dictionary import warning");
            assertThat(jobs.findById(jobId).editionId()).isEqualTo(result.editionId());
        } finally {
            jdbc.update("delete from ingestion_job where id = ?", jobId);
        }

        // A faithful translation gets a different edition, not an overwrite of the adaptation.
        var faithful = service.generate(new GenerateLiteraryEditionRequest(title, "en", "el", null, null,
                null, true, true, 10_000, 1800, 600, null), null);
        assertThat(faithful.editionId()).isNotEqualTo(result.editionId());
        assertThat(reader.fetchEditionMeta(result.editionId()).cefrLevel()).isEqualTo("A2/B1");
    }

    @AfterEach
    void cleanup() {
        createdTitles.forEach(this::deleteWork);
        createdTitles.clear();
    }

    @Test
    void generatesEditionWhenBodyOnlySourceHasNoBodyStartMarker() throws Exception {
        String title = "CI Test Literary " + UUID.randomUUID();
        long workId = insertWork(title, "el");
        long sourceEditionId = insertEdition(workId, "el", "test://source-el", "epub");
        long chapterId = insertSegment(sourceEditionId, "chapter", 1, null, "Chapter 1");
        long paragraphId = insertSegment(sourceEditionId, "paragraph", 1, chapterId, "Πρώτη πρόταση. Δεύτερη πρόταση.");
        insertSegment(sourceEditionId, "sentence", 1, paragraphId, "Πρώτη πρόταση.");
        insertSegment(sourceEditionId, "sentence", 2, paragraphId, "Δεύτερη πρόταση.");

        IngestionResult result = service.generate(
                new GenerateLiteraryEditionRequest(
                        title,
                        "el",
                        "en",
                        1911,
                        "Generated",
                        "AI",
                        true,
                        true,
                        10_000,
                        1_000,
                        0,
                        null
                ),
                null
        );

        assertThat(result.workId()).isEqualTo(workId);
        assertThat(result.chapters()).isEqualTo(1);
        assertThat(result.paragraphs()).isEqualTo(1);
        assertThat(result.sentences()).isGreaterThan(0);

        String generatedParagraph = jdbc.queryForObject(
                """
                select s.text
                from segment s
                join edition e on e.id = s.edition_id
                where e.work_id = ?
                  and e.lang = 'en'
                  and s.level = 'paragraph'
                order by s.id
                limit 1
                """,
                String.class,
                workId
        );
        assertThat(generatedParagraph).contains("Literary translation stub [el->en]");

        Integer alignmentCount = jdbc.queryForObject(
                """
                select count(*)
                from alignment
                where work_id = ?
                  and edition_src_id = ?
                  and edition_tgt_id = ?
                  and method = 'ai-literary-v1-el-en'
                """,
                Integer.class,
                workId,
                sourceEditionId,
                result.editionId()
        );
        assertThat(alignmentCount).isEqualTo(2);
    }

    @Test
    void estimatesGenerationInReadableUnits() throws Exception {
        String title = "CI Test Estimate " + UUID.randomUUID();
        long workId = insertWork(title, "el");
        long sourceEditionId = insertEdition(workId, "el", "test://estimate-el", "text-play");
        long chapterId = insertSegment(sourceEditionId, "chapter", 1, null, "Play");
        long paragraphId = insertSegment(sourceEditionId, "paragraph", 1, chapterId, "Πρώτη γραμμή του έργου.");
        insertSegment(sourceEditionId, "sentence", 1, paragraphId, "Πρώτη γραμμή του έργου.");
        jdbc.update("update segment set speaker = 'ΜΗΔΕΙΑ' where id = ?", paragraphId);
        long secondParagraphId = insertSegment(sourceEditionId, "paragraph", 2, chapterId, "Δεύτερη γραμμή του έργου.");
        insertSegment(sourceEditionId, "sentence", 1, secondParagraphId, "Δεύτερη γραμμή του έργου.");
        jdbc.update("update segment set speaker = 'ΜΗΔΕΙΑ' where id = ?", secondParagraphId);

        LiteraryGenerationEstimate estimate = service.estimate(new GenerateLiteraryEditionRequest(
                title, "el", "en", null, null, null, true, true,
                10_000, 1_800, 600, null
        ));

        assertThat(estimate.sourceWords()).isGreaterThan(0);
        assertThat(estimate.estimatedInputTokens()).isGreaterThan(0);
        assertThat(estimate.sourceParagraphs()).isEqualTo(2);
        // One grouped dialogue request plus one cached character-name request.
        assertThat(estimate.translationBatches()).isEqualTo(2);
        assertThat(estimate.withinSourceLimit()).isTrue();
        assertThat(estimate.summary()).contains("words", "AI requests", "minutes");

        IngestionResult result = service.generate(new GenerateLiteraryEditionRequest(
                title, "el", "en", null, null, "AI", true, true,
                10_000, 1_800, 600, null
        ), null);
        assertThat(result.paragraphs()).isEqualTo(1);
        String translatedSpeaker = jdbc.queryForObject(
                "select speaker from segment where edition_id = ? and level = 'paragraph' limit 1",
                String.class,
                result.editionId()
        );
        assertThat(translatedSpeaker).isNotEqualTo("ΜΗΔΕΙΑ").contains("LITERARY TRANSLATION STUB");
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
                1911,
                originalLang
        );
        assertThat(id).isNotNull();
        return id;
    }

    private long insertEdition(long workId, String lang, String sourceUri, String format) {
        Long id = jdbc.queryForObject(
                """
                insert into edition(work_id, lang, source_uri, format)
                values (?, ?, ?, ?)
                returning id
                """,
                Long.class,
                workId,
                lang,
                sourceUri,
                format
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
                delete from embedding
                where segment_id in (
                  select s.id
                  from segment s
                  join edition e on e.id = s.edition_id
                  join work w on w.id = e.work_id
                  where w.title = ?
                )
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
