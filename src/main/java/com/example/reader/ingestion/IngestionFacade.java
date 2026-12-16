package com.example.reader.ingestion;

import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;

@Service
public class IngestionFacade {
    private static final Logger log = LoggerFactory.getLogger(IngestionFacade.class);

    private final ResourceLoader loader;
    private final EpubExtractor extractor;
    private final PlayTextExtractor playTextExtractor;
    private final PlainTextExtractor plainTextExtractor;
    private final PdfExtractor pdfExtractor;
    private final SegmentWriter writer;
    private final ExtractionDiagnostics diagnostics;

    public IngestionFacade(ResourceLoader loader, EpubExtractor extractor, PlayTextExtractor playTextExtractor,
                           PlainTextExtractor plainTextExtractor, PdfExtractor pdfExtractor, SegmentWriter writer,
                           ExtractionDiagnostics diagnostics) {
        this.loader = loader;
        this.extractor = extractor;
        this.playTextExtractor = playTextExtractor;
        this.plainTextExtractor = plainTextExtractor;
        this.pdfExtractor = pdfExtractor;
        this.writer = writer;
        this.diagnostics = diagnostics;
    }

    public IngestionResult ingest(IngestionRequest rawRequest, IngestionProgressSink sink) throws Exception {
        if (rawRequest == null) {
            throw new IllegalArgumentException("Ingestion request is required");
        }
        IngestionRequest request = rawRequest.withDefaults();
        request.validate();

        publish(sink, "resolve_resource", "Resolving book resource", 0, 0, 0);
        Resource res = resolveResource(request.fileSpec());
        if (!res.exists()) {
            throw new IllegalArgumentException("Book file not found: " + request.fileSpec());
        }

        publish(sink, "extract", "Extracting book content", 0, 0, 0);
        boolean play = "play".equals(request.contentType());
        boolean plainText = request.fileSpec().toLowerCase().endsWith(".txt");
        boolean pdf = request.fileSpec().toLowerCase().endsWith(".pdf");
        boolean aiCleanup = Boolean.TRUE.equals(request.ocrCleanup());
        var doc = play ? null : (pdf ? pdfExtractor.extract(res, request.lang(), aiCleanup, request.ocrCleanupModel()) : plainText ? plainTextExtractor.extract(res) : extractor.extract(res));
        var playDoc = play ? (pdf ? pdfExtractor.extractPlay(res, request.lang(), aiCleanup, request.ocrCleanupModel()) : plainText ? playTextExtractor.extract(res) : playTextExtractor.extractEpub(res)) : null;

        publish(sink, "upsert_entities", "Upserting work and edition", 0, 0, 0);
        long workId = writer.ensureWork(
                request.workTitle(),
                request.author(),
                request.year(),
                request.description(),
                request.originalLang()
        );
        long editionId = writer.ensureEdition(
                workId,
                request.lang(),
                request.publisher(),
                request.translator(),
                request.year(),
                request.fileSpec(),
                play ? (pdf ? (aiCleanup ? "pdf-ocr-ai-play" : "pdf-play") : plainText ? "text-play" : "epub-play")
                        : (pdf ? (aiCleanup ? "pdf-ocr-ai-prose" : "pdf-prose") : plainText ? "text-prose" : "epub3")
        );

        int chapterCount = 0;
        int paragraphCount = 0;
        int sentenceCount = 0;

        publish(sink, "write_segments", "Writing chapters, paragraphs and sentences", 0, 0, 0);
        if (play) {
            long chapterId = writer.insertSegment(editionId, "chapter", 1, null, request.workTitle(), null);
            chapterCount = 1;
            int paragraphOrd = 0;
            for (var unit : playDoc.units()) {
                long paragraphId = writer.insertSegment(
                        editionId, "paragraph", ++paragraphOrd, chapterId, unit.text(), null, unit.speaker()
                );
                paragraphCount++;
                writer.insertSegment(editionId, "sentence", 1, paragraphId, unit.text(), null, unit.speaker());
                sentenceCount++;
            }
            publish(sink, "write_segments", "Processed plain-text play", chapterCount, paragraphCount, sentenceCount);
        } else {
          int chapterOrd = 0;
          for (var ch : doc.chapters()) {
            long chapterId = writer.insertSegment(editionId, "chapter", ++chapterOrd, null, ch.title(), ch.cfi());
            chapterCount++;

            int paragraphOrd = 0;
            for (var para : ch.paragraphs()) {
                long paragraphId = writer.insertSegment(
                        editionId, "paragraph", ++paragraphOrd, chapterId, para.text(), para.cfi()
                );
                paragraphCount++;

                for (var s : extractor.splitSentences(request.lang(), para.text())) {
                    writer.insertSegment(editionId, "sentence", s.ord(), paragraphId, s.text(), s.cfi());
                    sentenceCount++;
                }
            }
            publish(
                    sink,
                    "write_segments",
                    "Processed chapter " + chapterOrd + " / " + doc.chapters().size(),
                    chapterCount,
                    paragraphCount,
                    sentenceCount
            );
          }
        }

        publish(sink, "done", "Ingestion completed", chapterCount, paragraphCount, sentenceCount);
        var report=diagnostics.inspect(editionId);
        String warning=report.warningCount()==0?null:"Extraction review: "+report.warningCount()
                +" potential issue(s). Text was preserved. Inspect extraction in Reprocess existing pairs.";
        return new IngestionResult(workId, editionId, chapterCount, paragraphCount, sentenceCount,warning);
    }

    private void publish(IngestionProgressSink sink, String step, String message, int chapters, int paragraphs, int sentences) {
        if (sink != null) {
            sink.update(step, message, chapters, paragraphs, sentences);
        }
    }

    private Resource resolveResource(String fileSpec) {
        if (fileSpec != null && !fileSpec.contains(":")) {
            Path path = Path.of(fileSpec).normalize();
            if (path.isAbsolute() && Files.exists(path)) {
                return loader.getResource("file:" + path);
            }
        }
        Resource res = loader.getResource(fileSpec);
        if (res.exists()) {
            return res;
        }

        if (fileSpec != null && fileSpec.startsWith("classpath:")) {
            String rel = fileSpec.substring("classpath:".length());
            while (rel.startsWith("/")) {
                rel = rel.substring(1);
            }
            Path fallback = Path.of("src", "main", "resources").resolve(rel).normalize();
            if (Files.exists(fallback)) {
                log.info("Classpath resource not found, falling back to source file path: {}", fallback.toAbsolutePath());
                return loader.getResource("file:" + fallback.toAbsolutePath());
            }
        }
        return res;
    }
}
