package com.example.reader.ingestion;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Component
public class PdfOcrService {
    private final boolean enabled;
    private final String executable;
    private final int dpi;
    private final Duration pageTimeout;

    public PdfOcrService(
            @Value("${mlr.ingestion.pdf.ocr.enabled:true}") boolean enabled,
            @Value("${mlr.ingestion.pdf.ocr.executable:tesseract}") String executable,
            @Value("${mlr.ingestion.pdf.ocr.dpi:200}") int dpi,
            @Value("${mlr.ingestion.pdf.ocr.page-timeout:120s}") Duration pageTimeout
    ) {
        this.enabled = enabled;
        this.executable = executable;
        this.dpi = dpi;
        this.pageTimeout = pageTimeout;
    }

    public List<String> extractPages(PDDocument document, String language) throws Exception {
        return extractPageData(document, language).stream().map(OcrPage::text).toList();
    }

    public List<OcrPage> extractPageData(PDDocument document, String language) throws Exception {
        List<OcrPage> pages = new ArrayList<>(document.getNumberOfPages());
        for (int page = 0; page < document.getNumberOfPages(); page++) {
            pages.add(extractPageData(document, language, page));
        }
        return pages;
    }

    public byte[] renderPage(PDDocument document, int page) throws Exception {
        var output = new java.io.ByteArrayOutputStream();
        ImageIO.write(new PDFRenderer(document).renderImageWithDPI(page, dpi, ImageType.GRAY), "png", output);
        return output.toByteArray();
    }

    public OcrPage extractPageData(PDDocument document, String language, int page) throws Exception {
        if (!enabled) {
            throw new IllegalArgumentException("PDF page " + (page + 1) + " requires OCR, but PDF OCR is disabled");
        }
        String ocrLanguage = tesseractLanguage(language);
            Path image = Files.createTempFile("mlr-pdf-ocr-", ".png");
            Path errors = Files.createTempFile("mlr-pdf-ocr-", ".log");
            try {
                byte[] pageImagePng = renderPage(document, page);
                Files.write(image, pageImagePng);
                Process process;
                try {
                    process = new ProcessBuilder(
                            executable, image.toString(), "stdout", "-l", ocrLanguage, "--psm", "3"
                    ).redirectError(errors.toFile()).start();
                } catch (Exception ex) {
                    throw new IllegalStateException(
                            "PDF OCR could not start; ensure the open-source Tesseract engine is installed", ex
                    );
                }

                CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> {
                    try {
                        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                });
                if (!process.waitFor(pageTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    throw new IllegalStateException("PDF OCR timed out on page " + (page + 1));
                }
                String text = output.join();
                if (process.exitValue() != 0) {
                    String detail = Files.readString(errors, StandardCharsets.UTF_8).strip();
                    throw new IllegalStateException("PDF OCR failed on page " + (page + 1)
                            + (detail.isBlank() ? "" : ": " + detail));
                }
                return new OcrPage(text, pageImagePng);
            } finally {
                Files.deleteIfExists(image);
                Files.deleteIfExists(errors);
            }
    }

    public record OcrPage(String text, byte[] imagePng) {}

    private String tesseractLanguage(String language) {
        String normalized = language == null ? "" : language.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "el", "gr", "ell" -> "ell+eng";
            case "de", "deu" -> "deu+eng";
            case "es", "spa" -> "spa+eng";
            case "fr", "fra" -> "fra+eng";
            case "ru", "rus" -> "rus+eng";
            default -> "eng";
        };
    }
}
