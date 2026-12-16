package com.example.reader.ingestion;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PdfExtractorTest {
    @TempDir
    Path tempDir;

    @Test
    void extractsTextAndPreservesPdfPages() throws Exception {
        Path pdf = tempDir.resolve("book.pdf");
        try (PDDocument document = new PDDocument()) {
            addPage(document, "First page sentence.");
            addPage(document, "Second page sentence.");
            document.save(pdf.toFile());
        }

        EpubExtractor.Doc result = extractor().extract(new FileSystemResource(pdf));

        assertThat(result.chapters()).extracting(EpubExtractor.Chapter::title)
                .containsExactly("Page 1", "Page 2");
        assertThat(result.chapters().stream()
                .flatMap(chapter -> chapter.paragraphs().stream())
                .map(EpubExtractor.Para::text))
                .contains("First page sentence.", "Second page sentence.");
    }

    @Test
    void explainsThatImageOnlyPdfsNeedOcr() throws Exception {
        Path pdf = tempDir.resolve("scan.pdf");
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            document.save(pdf.toFile());
        }

        PdfOcrService ocr = mock(PdfOcrService.class);
        when(ocr.extractPageData(any(PDDocument.class), eq("en"), eq(0)))
                .thenReturn(new PdfOcrService.OcrPage("", new byte[0]));

        assertThatThrownBy(() -> extractor(ocr).extract(new FileSystemResource(pdf)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require OCR");
    }

    @Test
    void usesLanguageAwareOcrForImageOnlyPdf() throws Exception {
        Path pdf = tempDir.resolve("greek-scan.pdf");
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            document.save(pdf.toFile());
        }
        PdfOcrService ocr = mock(PdfOcrService.class);
        when(ocr.extractPageData(any(PDDocument.class), eq("el"), eq(0)))
                .thenReturn(new PdfOcrService.OcrPage("Αναγνωρισμένο ελληνικό κείμενο.", new byte[0]));

        EpubExtractor.Doc result = extractor(ocr).extract(new FileSystemResource(pdf), "el");

        assertThat(result.chapters().getFirst().paragraphs())
                .extracting(EpubExtractor.Para::text)
                .containsExactly("Αναγνωρισμένο ελληνικό κείμενο.");
        verify(ocr).extractPageData(any(PDDocument.class), eq("el"), eq(0));
    }

    @Test
    void usesPageImagesForOptionalAiCleanup() throws Exception {
        Path pdf = tempDir.resolve("greek-vision-scan.pdf");
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            document.save(pdf.toFile());
        }
        byte[] image = new byte[]{1, 2, 3};
        PdfOcrService ocr = mock(PdfOcrService.class);
        when(ocr.extractPageData(any(PDDocument.class), eq("el"), eq(0)))
                .thenReturn(new PdfOcrService.OcrPage("κρεθάτι", image));
        var provider = mock(com.example.reader.translate.providers.ProviderClient.class);
        when(provider.cleanOcr("κρεθάτι", image, "el", "vision-model"))
                .thenReturn("κρεβάτι");
        PdfExtractor extractor = new PdfExtractor(
                new PlayTextExtractor(), ocr, new OcrCleanupService(provider)
        );

        EpubExtractor.Doc result = extractor.extract(
                new FileSystemResource(pdf), "el", true, "vision-model"
        );

        assertThat(result.chapters().getFirst().paragraphs())
                .extracting(EpubExtractor.Para::text)
                .containsExactly("κρεβάτι");
        verify(ocr).extractPageData(any(PDDocument.class), eq("el"), eq(0));
        verify(provider).cleanOcr("κρεθάτι", image, "el", "vision-model");
    }

    private PdfExtractor extractor() {
        return extractor(mock(PdfOcrService.class));
    }

    @Test
    void ocrIsSelectedPerPageForMixedPdf() throws Exception {
        Path pdf = tempDir.resolve("mixed.pdf");
        try (PDDocument document = new PDDocument()) {
            addPage(document, "Native text.");
            document.addPage(new PDPage());
            document.save(pdf.toFile());
        }
        var ocr = mock(PdfOcrService.class);
        when(ocr.extractPageData(any(), eq("en"), eq(1)))
                .thenReturn(new PdfOcrService.OcrPage("Scanned text.", new byte[0]));
        var result = extractor(ocr).extract(new FileSystemResource(pdf), "en");
        assertThat(result.chapters()).hasSize(2);
        verify(ocr).extractPageData(any(), eq("en"), eq(1));
        org.mockito.Mockito.verifyNoMoreInteractions(ocr);
    }

    @Test
    void optionalCleanupAlsoProcessesNativeTextWithPageImage() throws Exception {
        Path pdf = tempDir.resolve("native-cleanup.pdf");
        try (PDDocument document = new PDDocument()) {
            addPage(document, "A smal error.");
            document.save(pdf.toFile());
        }
        var ocr = mock(PdfOcrService.class);
        byte[] image = new byte[]{7};
        when(ocr.renderPage(any(), eq(0))).thenReturn(image);
        var provider = mock(com.example.reader.translate.providers.ProviderClient.class);
        when(provider.cleanOcr("A smal error.", image, "en", "cleanup")).thenReturn("A small error.");
        var result = new PdfExtractor(new PlayTextExtractor(), ocr, new OcrCleanupService(provider))
                .extract(new FileSystemResource(pdf), "en", true, "cleanup");
        assertThat(result.chapters().getFirst().paragraphs().getFirst().text()).isEqualTo("A small error.");
        verify(provider).cleanOcr("A smal error.", image, "en", "cleanup");
    }

    @Test
    void joinsStrongPageContinuationsButNotNewSentencesOrDialogue() throws Exception {
        Path pdf = tempDir.resolve("continued.pdf");
        try (PDDocument document = new PDDocument()) {
            addPage(document, "He did not know what tears");
            addPage(document, "were. Then he understood.");
            document.save(pdf.toFile());
        }
        var result = extractor().extract(new FileSystemResource(pdf));
        assertThat(result.chapters().getFirst().paragraphs().getFirst().text())
                .isEqualTo("He did not know what tears were. Then he understood.");
        assertThat(PdfExtractor.isPageContinuation("Done.", "new paragraph")).isFalse();
        assertThat(PdfExtractor.isPageContinuation("A fragment", "New chapter")).isFalse();
        assertThat(PdfExtractor.isPageContinuation("A fragment", "«dialogue»")).isFalse();
        assertThat(PdfExtractor.needsOcr("Valid text.")).isFalse();
        assertThat(PdfExtractor.needsOcr("Bad \ufffd\ufffd text")).isTrue();
    }

    private PdfExtractor extractor(PdfOcrService ocr) {
        return new PdfExtractor(
                new PlayTextExtractor(), ocr,
                new OcrCleanupService(mock(com.example.reader.translate.providers.ProviderClient.class))
        );
    }

    private void addPage(PDDocument document, String text) throws Exception {
        PDPage page = new PDPage();
        document.addPage(page);
        try (PDPageContentStream content = new PDPageContentStream(document, page)) {
            content.beginText();
            content.setFont(PDType1Font.HELVETICA, 12);
            content.newLineAtOffset(72, 720);
            content.showText(text);
            content.endText();
        }
    }
}
