package com.example.reader.ingestion;

import com.example.reader.translate.AdminTranslationContext;
import com.example.reader.translate.TranslateService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class LiteraryEditionGenerationService {
    private final JdbcTemplate jdbc;
    private final SegmentWriter writer;
    private final EpubExtractor extractor;
    private final TranslateService translateService;
    private final SemanticAlignmentClient alignmentClient;
    private final TranslationPassages passages;

    public LiteraryEditionGenerationService(
            JdbcTemplate jdbc,
            SegmentWriter writer,
            EpubExtractor extractor,
            TranslateService translateService,
            SemanticAlignmentClient alignmentClient,
            TranslationPassages passages
    ) {
        this.jdbc = jdbc;
        this.writer = writer;
        this.extractor = extractor;
        this.translateService = translateService;
        this.alignmentClient = alignmentClient;
        this.passages = passages;
    }

    @Transactional(rollbackFor = Exception.class)
    public IngestionResult generate(GenerateLiteraryEditionRequest rawRequest, IngestionProgressSink sink) throws Exception {
        return generate(rawRequest, sink, null, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public IngestionResult regenerate(GenerateLiteraryEditionRequest request, long sourceId, long targetId) throws Exception {
        return generate(request, null, sourceId, targetId);
    }

    private IngestionResult generate(GenerateLiteraryEditionRequest rawRequest, IngestionProgressSink sink,
                                    Long sourceId, Long targetId) throws Exception {
        GenerateLiteraryEditionRequest request = rawRequest.withDefaults();
        request.validate();

        publish(sink, "resolve_source", "Resolving source edition", 0, 0, 0);
        SourceEdition source = sourceId == null ? sourceEdition(request.workTitle(), request.sourceLang())
                : jdbc.queryForObject("""
                    select w.id, e.id, w.title, w.author, e.body_start_segment_id
                    from edition e join work w on w.id=e.work_id where e.id=? and e.lang=? and w.title=?
                    """, (rs, row) -> new SourceEdition(rs.getLong(1), rs.getString(3), rs.getString(4),
                        rs.getLong(2), (Long) rs.getObject(5)), sourceId, request.sourceLang(), request.workTitle());
        List<SourceParagraph> paragraphs = sourceParagraphs(source.editionId(), source.bodyStartSegmentId(), request.bodyOnly());
        Long effectiveBodyStart = request.bodyOnly() ? source.bodyStartSegmentId() : null;
        if (paragraphs.isEmpty()) {
            throw new IllegalArgumentException("No source paragraphs found for " + request.workTitle() + " [" + request.sourceLang() + "]");
        }

        List<TranslationBatch> batches = translationBatches(paragraphs, request.chunkMaxChars());

        int sourceChars = paragraphs.stream().mapToInt(p -> p.text().length()).sum();
        if (sourceChars > request.maxSourceChars()) {
            throw new IllegalArgumentException(
                    "Source text is too large for AI literary generation: " + sourceChars + " > " + request.maxSourceChars()
            );
        }

        int estimatedChunks = batches.stream()
                .mapToInt(batch -> chunkBatchText(batch, request.chunkMaxChars()).size())
                .sum();
        publish(
                sink,
                "estimate",
                "Generating " + estimatedChunks + " translation request chunks from " + sourceChars + " source characters",
                0,
                0,
                0
        );

        String sourceUri = "ai-literary://" + request.sourceLang() + "/" + request.targetLang() + "/" + source.workId();
        long editionId = ensureGeneratedEdition(
                source.workId(),
                request.targetLang(),
                request.publisher(),
                request.translator(),
                request.year(),
                sourceUri,
                request.replaceExisting(),
                request.cefrLevel(), targetId
        );
        jdbc.update("update edition set cefr_level = ? where id = ?", request.cefrLevel(), editionId);

        int chapters = 0;
        int translatedParagraphs = 0;
        int sentences = 0;
        Long currentSourceChapterId = null;
        Long generatedChapterId = null;
        Long firstSentenceId = null;
        String previousTranslatedParagraph = "";
        Map<String, String> translatedSpeakers = new HashMap<>();
        int alignmentFallbacks = 0;

        for (TranslationBatch batch : batches) {
            SourceParagraph paragraph = batch.paragraphs().getFirst();
            if (currentSourceChapterId == null || !currentSourceChapterId.equals(paragraph.chapterId())) {
                generatedChapterId = writer.insertSegment(
                        editionId,
                        "chapter",
                        paragraph.chapterOrd(),
                        null,
                        paragraph.chapterTitle(),
                        "ai-literary:chapter:" + paragraph.chapterId()
                );
                currentSourceChapterId = paragraph.chapterId();
                chapters++;
            }

            List<String> requestChunks = chunkBatchText(batch, request.chunkMaxChars());
            List<String> translatedChunks = new ArrayList<>();
            for (int i = 0; i < requestChunks.size(); i++) {
                String context = generationContext(
                        request, source, paragraph, translatedParagraphs + 1, batches.size(),
                        i + 1, requestChunks.size(), previousTranslatedParagraph
                );
                if (batch.play()) {
                    context += " | This is a play passage. Preserve verse/dialogue line breaks and translate only the spoken lines.";
                }
                String finalContext = context;
                String requestText = requestChunks.get(i);
                translatedChunks.add(translateValidated(requestText, request, finalContext, translatedParagraphs + 1));
            }
            String translatedParagraph = String.join(batch.play() ? "\n" : " ", translatedChunks).trim();
            if (translatedParagraph.isBlank()) {
                throw new IllegalStateException("AI literary generation returned empty text for paragraph " + paragraph.paragraphOrd());
            }
            String translatedSpeaker = translateSpeaker(batch.speaker(), source, request, translatedSpeakers);
            long paragraphId = writer.insertSegment(
                    editionId,
                    "paragraph",
                    paragraph.paragraphOrd(),
                    generatedChapterId,
                    translatedParagraph,
                    "ai-literary:paragraph:" + paragraph.paragraphId(),
                    translatedSpeaker
            );

            List<Long> generatedSentenceIds = new ArrayList<>();
            for (EpubExtractor.Sent sentence : extractor.splitSentences(request.targetLang(), translatedParagraph)) {
                long sentenceId = writer.insertSegment(
                        editionId,
                        "sentence",
                        sentence.ord(),
                        paragraphId,
                        sentence.text(),
                        "ai-literary:sentence:" + paragraph.paragraphId() + ":" + sentence.ord(),
                        translatedSpeaker
                );
                if (firstSentenceId == null) {
                    firstSentenceId = sentenceId;
                }
                generatedSentenceIds.add(sentenceId);
                sentences++;
            }
            boolean semanticFailed = insertGeneratedAlignments(
                    source.workId(),
                    source.editionId(),
                    editionId,
                    request.sourceLang(),
                    request.targetLang(),
                    batch.paragraphs().stream().map(SourceParagraph::paragraphId).toList(),
                    generatedSentenceIds,
                    effectiveBodyStart,
                    alignmentFallbacks == 0
            );
            if (semanticFailed) alignmentFallbacks++;

            previousTranslatedParagraph = translatedParagraph;
            translatedParagraphs++;
            if (translatedParagraphs % 10 == 0 || translatedParagraphs == batches.size()) {
                publish(
                        sink,
                        "generate_literary",
                        "Generated passage " + translatedParagraphs + " / " + batches.size(),
                        chapters,
                        translatedParagraphs,
                        sentences
                );
            }
        }

        if (firstSentenceId != null) {
            jdbc.update("update edition set body_start_segment_id = ? where id = ?", firstSentenceId, editionId);
        }

        publish(sink, "done", "Generated literary edition", chapters, translatedParagraphs, sentences);
        String warning = alignmentFallbacks == 0 ? null : "Semantic alignment was unavailable for "
                + alignmentFallbacks + " passage(s). Translation is saved; positional matches are approximate. "
                + "Realignment can be run separately without regenerating the translation.";
        return new IngestionResult(source.workId(), editionId, chapters, translatedParagraphs, sentences, warning);
    }

    public LiteraryGenerationEstimate estimate(GenerateLiteraryEditionRequest rawRequest) {
        GenerateLiteraryEditionRequest request = rawRequest.withDefaults();
        request.validate();
        SourceEdition source = sourceEdition(request.workTitle(), request.sourceLang());
        List<SourceParagraph> paragraphs = sourceParagraphs(source.editionId(), source.bodyStartSegmentId(), request.bodyOnly());
        if (paragraphs.isEmpty()) {
            throw new IllegalArgumentException("No source paragraphs found for " + request.workTitle() + " [" + request.sourceLang() + "]");
        }
        int characters = paragraphs.stream().mapToInt(p -> p.text().length()).sum();
        int words = paragraphs.stream().mapToInt(p -> wordCount(p.text())).sum();
        List<TranslationBatch> translationBatches = translationBatches(paragraphs, request.chunkMaxChars());
        int contentRequests = translationBatches.stream()
                .mapToInt(batch -> chunkBatchText(batch, request.chunkMaxChars()).size())
                .sum();
        int speakerRequests = (int) paragraphs.stream().map(SourceParagraph::speaker)
                .filter(speaker -> speaker != null && !speaker.isBlank()).distinct().count();
        int batches = contentRequests + speakerRequests;
        boolean nonLatin = paragraphs.stream().limit(50).map(SourceParagraph::text)
                .flatMapToInt(String::codePoints).filter(Character::isLetter)
                .anyMatch(cp -> cp > 0x024f);
        double charsPerToken = nonLatin ? 2.4 : 4.0;
        int sourceTokens = (int) Math.ceil(characters / charsPerToken);
        int repeatedPromptTokens = batches * (180 + (int) Math.ceil(
                (request.contextChars() + CefrAdaptation.instructions(request.cefrLevel()).length()) / charsPerToken));
        int inputTokens = sourceTokens + repeatedPromptTokens;
        int outputTokens = (int) Math.ceil(sourceTokens * 1.25);
        int minutes = Math.max(1, (int) Math.ceil(batches * 2.5 / 60.0));
        boolean within = characters <= request.maxSourceChars();
        String summary = "%s words, about %s input tokens, %s AI requests, roughly %s minutes"
                .formatted(formatNumber(words), formatNumber(inputTokens), formatNumber(batches), formatNumber(minutes));
        String warning = !within
                ? "This source exceeds the configured maximum. Increase the advanced source limit before starting."
                : batches > 250
                    ? "This source is highly fragmented. Review play batching and estimated cost before starting."
                    : "Token counts are approximate and depend on the selected model and translation length.";
        return new LiteraryGenerationEstimate(
                characters, words, paragraphs.size(), batches, inputTokens, outputTokens,
                minutes, within, summary, warning
        );
    }

    private SourceEdition sourceEdition(String workTitle, String sourceLang) {
        List<SourceEdition> rows = jdbc.query(
                """
                select w.id as work_id, w.title, w.author, e.id as edition_id, e.body_start_segment_id
                from work w
                join edition e on e.work_id = w.id
                where w.title = ?
                  and e.lang = ?
                order by e.id desc
                limit 1
                """,
                (rs, rowNum) -> new SourceEdition(
                        rs.getLong("work_id"),
                        rs.getString("title"),
                        rs.getString("author"),
                        rs.getLong("edition_id"),
                        (Long) rs.getObject("body_start_segment_id")
                ),
                workTitle,
                sourceLang
        );
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Source edition not found for " + workTitle + " [" + sourceLang + "]");
        }
        return rows.getFirst();
    }

    private List<SourceParagraph> sourceParagraphs(long editionId, Long bodyStartSegmentId, boolean bodyOnly) {
        Long effectiveBodyStart = bodyOnly ? bodyStartSegmentId : null;
        if (effectiveBodyStart == null) {
            return jdbc.query(
                    """
                    select ch.id as chapter_id,
                           ch.ord as chapter_ord,
                           ch.text as chapter_title,
                           p.id as paragraph_id,
                           p.ord as paragraph_ord,
                           p.text as paragraph_text,
                           p.speaker
                    from segment p
                    left join segment ch on ch.id = p.parent_id and ch.level = 'chapter'
                    where p.edition_id = ?
                      and p.level = 'paragraph'
                    order by coalesce(ch.ord, 0), p.ord, p.id
                    """,
                    this::mapSourceParagraph,
                    editionId
            );
        }

        return jdbc.query(
                """
                select ch.id as chapter_id,
                       ch.ord as chapter_ord,
                       ch.text as chapter_title,
                       p.id as paragraph_id,
                       p.ord as paragraph_ord,
                       p.text as paragraph_text,
                       p.speaker
                from segment p
                left join segment ch on ch.id = p.parent_id and ch.level = 'chapter'
                where p.edition_id = ?
                  and p.level = 'paragraph'
                  and exists (
                    select 1
                    from segment s
                    where s.parent_id = p.id
                      and s.level = 'sentence'
                      and s.id >= ?
                  )
                order by coalesce(ch.ord, 0), p.ord, p.id
                """,
                this::mapSourceParagraph,
                editionId,
                effectiveBodyStart
        );
    }

    private SourceParagraph mapSourceParagraph(ResultSet rs, int rowNum) throws SQLException {
        return new SourceParagraph(
                rs.getLong("chapter_id"),
                rs.getInt("chapter_ord"),
                rs.getString("chapter_title") == null ? "Chapter " + rs.getInt("chapter_ord") : rs.getString("chapter_title"),
                rs.getLong("paragraph_id"),
                rs.getInt("paragraph_ord"),
                rs.getString("paragraph_text"),
                rs.getString("speaker")
        );
    }

    private List<Long> sourceSentenceIds(long paragraphId, Long bodyStartSegmentId) {
        if (bodyStartSegmentId == null) {
            return jdbc.query(
                    """
                    select id
                    from segment
                    where parent_id = ?
                      and level = 'sentence'
                    order by id
                    """,
                    (rs, rowNum) -> rs.getLong("id"),
                    paragraphId
            );
        }

        return jdbc.query(
                """
                select id
                from segment
                where parent_id = ?
                  and level = 'sentence'
                  and id >= ?
                order by id
                """,
                (rs, rowNum) -> rs.getLong("id"),
                paragraphId,
                bodyStartSegmentId
        );
    }

    private List<TranslationBatch> translationBatches(List<SourceParagraph> paragraphs, int maxChars) {
        List<TranslationBatch> batches = new ArrayList<>();
        List<SourceParagraph> current = new ArrayList<>();
        int currentChars = 0;

        for (SourceParagraph paragraph : paragraphs) {
            boolean play = paragraph.speaker() != null && !paragraph.speaker().isBlank();
            if (!play) {
                flushBatch(batches, current);
                batches.add(new TranslationBatch(List.of(paragraph), paragraph.text(), null, false));
                currentChars = 0;
                continue;
            }

            boolean compatible = current.isEmpty()
                    || (current.getFirst().chapterId() == paragraph.chapterId()
                    && current.getFirst().speaker().equals(paragraph.speaker()));
            int added = paragraph.text().length() + (current.isEmpty() ? 0 : 1);
            if (!compatible || (!current.isEmpty() && currentChars + added > maxChars)) {
                flushBatch(batches, current);
                currentChars = 0;
            }
            current.add(paragraph);
            currentChars += added;
        }
        flushBatch(batches, current);
        return batches;
    }

    private List<String> chunkBatchText(TranslationBatch batch, int maxChars) {
        if (batch.play() && batch.text() != null && batch.text().trim().length() <= maxChars) {
            return List.of(batch.text().trim());
        }
        return chunkText(batch.text(), maxChars);
    }

    private void flushBatch(List<TranslationBatch> batches, List<SourceParagraph> current) {
        if (current.isEmpty()) return;
        String text = current.stream().map(SourceParagraph::text).reduce((a, b) -> a + "\n" + b).orElse("");
        batches.add(new TranslationBatch(List.copyOf(current), text, current.getFirst().speaker(), true));
        current.clear();
    }

    private int wordCount(String text) {
        if (text == null || text.isBlank()) return 0;
        return text.trim().split("\\s+").length;
    }

    private String formatNumber(int value) {
        return String.format(java.util.Locale.ROOT, "%,d", value);
    }

    private String translateValidated(
            String sourceText,
            GenerateLiteraryEditionRequest request,
            String context,
            int passageNumber
    ) {
        String lastInvalid = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            String attemptContext = attempt == 1 ? context : context
                    + " | Retry " + attempt
                    + ": the previous output was a refusal or incomplete. Translate the entire supplied text; output only the translation.";
            String translated = AdminTranslationContext.call(() -> translateService.literary(
                    sourceText, request.sourceLang(), request.targetLang(), attemptContext, request.model()
            ));
            String problem = invalidTranslationReason(sourceText, translated);
            if (problem == null) return translated.trim();
            lastInvalid = problem;
        }
        throw new IllegalStateException(
                "AI returned an invalid translation for passage " + passageNumber + " after 3 attempts: " + lastInvalid
        );
    }

    private String translateSpeaker(
            String speaker,
            SourceEdition source,
            GenerateLiteraryEditionRequest request,
            Map<String, String> translatedSpeakers
    ) {
        if (speaker == null || speaker.isBlank()) return speaker;
        return translatedSpeakers.computeIfAbsent(speaker, sourceSpeaker -> {
            String context = "Work: " + source.title()
                    + " | Translate this play character name using its conventional form in the target language."
                    + " Output only the character name, without explanation or punctuation.";
            String translated = translateValidated(sourceSpeaker, request, context, 0).strip();
            boolean uppercase = sourceSpeaker.equals(sourceSpeaker.toUpperCase(Locale.ROOT));
            return uppercase ? translated.toUpperCase(Locale.ROOT) : translated;
        });
    }

    private String invalidTranslationReason(String sourceText, String translated) {
        if (translated == null || translated.isBlank()) return "empty output";
        String normalized = translated.toLowerCase(Locale.ROOT).replace('’', '\'').replace('‘', '\'');
        if (normalized.contains("i can't help")
                || normalized.contains("i cannot help")
                || normalized.contains("i can't assist")
                || normalized.contains("i cannot assist")
                || normalized.contains("sorry, but i")
                || normalized.contains("извините, я не могу")
                || normalized.contains("не могу помочь с этой просьбой")
                || normalized.contains("δεν μπορώ να βοηθήσω")
                || normalized.contains("je ne peux pas vous aider")
                || normalized.contains("no puedo ayudar")) {
            return "model refusal: " + translated.strip();
        }
        if (sourceText.length() >= 400 && translated.strip().length() < sourceText.length() / 4) {
            return "suspiciously short output (" + translated.strip().length()
                    + " characters for " + sourceText.length() + " source characters)";
        }
        return null;
    }

    private boolean insertGeneratedAlignments(
            long workId,
            long sourceEditionId,
            long generatedEditionId,
            String sourceLang,
            String targetLang,
            List<Long> sourceParagraphIds,
            List<Long> generatedSentenceIds,
            Long bodyStartSegmentId,
            boolean trySemantic
    ) {
        List<Long> sourceSentenceIds = sourceParagraphIds.stream()
                .flatMap(id -> sourceSentenceIds(id, bodyStartSegmentId).stream())
                .toList();
        if (sourceSentenceIds.isEmpty() || generatedSentenceIds.isEmpty()) {
            return false;
        }

        passages.record(workId,sourceEditionId,generatedEditionId,
                alignmentSentences(sourceSentenceIds),alignmentSentences(generatedSentenceIds));

        if (alignmentClient.enabled() && trySemantic) {
            SemanticAlignmentClient.Response response = null;
            try {
                response = alignmentClient.align(alignmentSentences(sourceSentenceIds),
                        alignmentSentences(generatedSentenceIds), sourceLang, targetLang);
            } catch (Exception unavailable) {
                if (unavailable instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Alignment interrupted", unavailable);
                }
                // Preserve paid translation. A warning is retained on the completed job.
            }
            if (response != null) {
                String semanticMethod = "ai-semantic-v1-" + response.normalization() + "-" + sourceLang + "-" + targetLang;
                for (var group : response.groups()) {
                    if (group.source().isEmpty() || group.target().isEmpty()) continue;
                    var groupId = java.util.UUID.randomUUID();
                    for (Long left : group.source()) for (Long right : group.target()) {
                        jdbc.update("""
                            insert into alignment(work_id, edition_src_id, edition_tgt_id,
                              left_segment_id, right_segment_id, method, score, group_id)
                            values (?, ?, ?, ?, ?, ?, ?, ?)
                            """, workId, sourceEditionId, generatedEditionId, left, right,
                                semanticMethod, group.score(), groupId);
                    }
                }
                return false;
            }
        }

        String method = "ai-literary-v1-" + sourceLang + "-" + targetLang;
        int sourceLast = sourceSentenceIds.size() - 1;
        int targetLast = generatedSentenceIds.size() - 1;
        // Adaptation often splits one source sentence into several simpler sentences.
        // Cover both sides so every generated sentence is readable as a left-hand sentence too.
        int last = Math.max(sourceLast, targetLast);
        for (int i = 0; i <= last; i++) {
            int sourceIndex = last == 0 ? 0 : (int) Math.round((double) i * sourceLast / last);
            int targetIndex = last == 0 ? 0 : (int) Math.round((double) i * targetLast / last);
            jdbc.update(
                    """
                    insert into alignment(
                      work_id, edition_src_id, edition_tgt_id, left_segment_id, right_segment_id, method, score
                    )
                    values (?, ?, ?, ?, ?, ?, ?)
                    on conflict on constraint alignment_left_right_unique do nothing
                    """,
                    workId,
                    sourceEditionId,
                    generatedEditionId,
                    sourceSentenceIds.get(sourceIndex),
                    generatedSentenceIds.get(targetIndex),
                    method,
                    0.0 // A positional approximation is not measured semantic confidence.
            );
        }
        return alignmentClient.enabled();
    }

    private List<SemanticAlignmentClient.Sentence> alignmentSentences(List<Long> ids) {
        return new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc).query(
                "select id, text from segment where id in (:ids) order by id", Map.of("ids", ids),
                (rs, row) -> new SemanticAlignmentClient.Sentence(rs.getLong("id"), rs.getString("text")));
    }

    private long ensureGeneratedEdition(
            long workId,
            String lang,
            String publisher,
            String translator,
            Integer year,
            String sourceUri,
            boolean replaceExisting,
            String cefrLevel, Long targetId
    ) {
        List<Long> existing = jdbc.query(
                """
                select id
                from edition
                where work_id = ?
                  and lang = ?
                  and translator = ?
                  and (?::bigint is null or id = ?)
                order by id desc
                limit 1
                """,
                (rs, rowNum) -> rs.getLong("id"),
                workId,
                lang,
                translator, targetId, targetId
        );

        if (!existing.isEmpty()) {
            long editionId = existing.getFirst();
            String existingLevel = jdbc.queryForObject("select cefr_level from edition where id = ?", String.class, editionId);
            if (!java.util.Objects.equals(existingLevel, cefrLevel)) {
                throw new IllegalArgumentException("An edition with this translator credit has a different reading level. Use a distinct translator credit to preserve it.");
            }
            if (!replaceExisting) {
                Integer count = jdbc.queryForObject(
                        "select count(*) from segment where edition_id = ?",
                        Integer.class,
                        editionId
                );
                if (count != null && count > 0) {
                    throw new IllegalArgumentException("Generated edition already has content; enable replaceExisting to regenerate it");
                }
            }
            deleteEditionContent(workId, editionId);
            jdbc.update(
                    """
                    update edition
                    set publisher = coalesce(?, publisher),
                        year = coalesce(?, year),
                        source_uri = ?,
                        format = 'ai-literary'
                    where id = ?
                    """,
                    publisher,
                    year,
                    sourceUri,
                    editionId
            );
            return editionId;
        }

        if (targetId != null) throw new IllegalArgumentException("Selected AI edition no longer matches its metadata");
        // Generated variants share their source URI. Do not use the upload helper's URI-based
        // deduplication: that would reuse a different reading level or translator credit.
        return jdbc.queryForObject("""
                insert into edition(work_id, lang, publisher, translator, year, source_uri, format)
                values (?, ?, ?, ?, ?, ?, 'ai-literary') returning id
                """, Long.class, workId, lang, publisher, translator, year, sourceUri);
    }

    private void deleteEditionContent(long workId, long editionId) {
        passages.invalidate(editionId);
        jdbc.update(
                """
                delete from alignment
                where work_id = ?
                  and (edition_src_id = ? or edition_tgt_id = ?)
                """,
                workId,
                editionId,
                editionId
        );
        jdbc.update(
                """
                delete from embedding
                where segment_id in (select id from segment where edition_id = ?)
                """,
                editionId
        );
        jdbc.update("delete from segment where edition_id = ?", editionId);
        jdbc.update("update edition set body_start_segment_id = null where id = ?", editionId);
    }

    private String generationContext(
            GenerateLiteraryEditionRequest request,
            SourceEdition source,
            SourceParagraph paragraph,
            int paragraphIndex,
            int paragraphTotal,
            int chunkIndex,
            int chunkTotal,
            String previousTranslatedParagraph
    ) {
        List<String> parts = new ArrayList<>();
        if (request.cefrLevel() != null) parts.add(CefrAdaptation.instructions(request.cefrLevel()));
        parts.add("Work: " + source.title());
        if (source.author() != null && !source.author().isBlank()) {
            parts.add("Author: " + source.author());
        }
        parts.add("Chapter: " + paragraph.chapterTitle());
        if (paragraph.speaker() != null && !paragraph.speaker().isBlank()) {
            parts.add("Speaker: " + paragraph.speaker());
        }
        parts.add("Paragraph: " + paragraphIndex + "/" + paragraphTotal);
        if (chunkTotal > 1) {
            parts.add("Paragraph chunk: " + chunkIndex + "/" + chunkTotal);
        }
        if (request.contextChars() > 0 && previousTranslatedParagraph != null && !previousTranslatedParagraph.isBlank()) {
            String previous = previousTranslatedParagraph.length() <= request.contextChars()
                    ? previousTranslatedParagraph
                    : previousTranslatedParagraph.substring(previousTranslatedParagraph.length() - request.contextChars());
            parts.add("Previous translated paragraph: " + previous);
        }
        return String.join(" | ", parts);
    }

    private List<String> chunkText(String text, int maxChars) {
        String cleaned = text == null ? "" : text.trim().replaceAll("\\s+", " ");
        if (cleaned.isBlank()) {
            return List.of();
        }
        if (cleaned.length() <= maxChars) {
            return List.of(cleaned);
        }

        List<String> chunks = new ArrayList<>();
        List<String> current = new ArrayList<>();
        int currentLength = 0;
        for (String sentence : cleaned.split("(?<=[.!?;:…])\\s+")) {
            if (sentence.length() > maxChars) {
                if (!current.isEmpty()) {
                    chunks.add(String.join(" ", current));
                    current.clear();
                    currentLength = 0;
                }
                chunks.addAll(chunkLongSentence(sentence, maxChars));
                continue;
            }

            int added = sentence.length() + (current.isEmpty() ? 0 : 1);
            if (!current.isEmpty() && currentLength + added > maxChars) {
                chunks.add(String.join(" ", current));
                current.clear();
                currentLength = 0;
            }
            current.add(sentence);
            currentLength += sentence.length() + (current.size() == 1 ? 0 : 1);
        }

        if (!current.isEmpty()) {
            chunks.add(String.join(" ", current));
        }
        return chunks;
    }

    private List<String> chunkLongSentence(String sentence, int maxChars) {
        List<String> chunks = new ArrayList<>();
        List<String> current = new ArrayList<>();
        int currentLength = 0;
        for (String word : sentence.split("\\s+")) {
            int added = word.length() + (current.isEmpty() ? 0 : 1);
            if (!current.isEmpty() && currentLength + added > maxChars) {
                chunks.add(String.join(" ", current));
                current.clear();
                currentLength = 0;
            }
            current.add(word);
            currentLength += word.length() + (current.size() == 1 ? 0 : 1);
        }
        if (!current.isEmpty()) {
            chunks.add(String.join(" ", current));
        }
        return chunks;
    }

    private void publish(IngestionProgressSink sink, String step, String message, int chapters, int paragraphs, int sentences) {
        if (sink != null) {
            sink.update(step, message, chapters, paragraphs, sentences);
        }
    }

    private record SourceEdition(long workId, String title, String author, long editionId, Long bodyStartSegmentId) {
    }

    private record SourceParagraph(
            long chapterId,
            int chapterOrd,
            String chapterTitle,
            long paragraphId,
            int paragraphOrd,
            String text,
            String speaker
    ) {
    }

    private record TranslationBatch(
            List<SourceParagraph> paragraphs,
            String text,
            String speaker,
            boolean play
    ) {}
}
