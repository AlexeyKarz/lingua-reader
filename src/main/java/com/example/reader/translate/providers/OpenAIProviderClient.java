package com.example.reader.translate.providers;

import com.example.reader.translate.properties.OpenAITranslateProperties;
import com.example.reader.translate.properties.PromptProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Locale;
import java.util.Set;

public class OpenAIProviderClient implements ProviderClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAIProviderClient.class);

    private final WebClient webClient;
    private final MeterRegistry registry;
    private final String model;
    private final String literaryModel;
    private final String ocrCleanupModel;
    private final int timeoutSeconds;
    private final int maxCompletionTokens;
    private final int literaryMaxCompletionTokens;
    private final int literaryRetryMaxCompletionTokens;
    private final int literaryTimeoutSeconds;
    private final String reasoningEffort;
    private final String literalSystem;
    private final String wordSystem;
    private final String literarySystem;
    private final String explainSystem;
    private final String providerName = "openai";
    private static final Duration MODEL_CACHE_TTL = Duration.ofMinutes(10);
    private static final Set<String> UNSUITABLE_MODEL_MARKERS = Set.of(
            "audio", "chat", "codex", "cyber", "image", "instruct", "realtime", "search", "transcribe", "tts"
    );
    private volatile LiteraryModelCatalog cachedLiteraryModels;
    private volatile Instant literaryModelsCachedAt = Instant.EPOCH;

    public OpenAIProviderClient(
            OpenAITranslateProperties props,
            PromptProperties prompts,
            WebClient.Builder builder,
            MeterRegistry registry
    ) {
        if (props.getApiKey() == null || props.getApiKey().isBlank()) {
            throw new IllegalStateException("translate.openai.enabled=true but no API key configured");
        }
        this.timeoutSeconds = props.getTimeoutSeconds();
        this.model = props.getModel();
        this.literaryModel = props.getLiteraryModel() == null || props.getLiteraryModel().isBlank()
                ? props.getModel()
                : props.getLiteraryModel();
        this.ocrCleanupModel = props.getOcrCleanupModel() == null || props.getOcrCleanupModel().isBlank()
                ? this.literaryModel : props.getOcrCleanupModel();
        this.maxCompletionTokens = props.getMaxCompletionTokens();
        this.literaryMaxCompletionTokens = props.getLiteraryMaxCompletionTokens();
        this.literaryRetryMaxCompletionTokens = props.getLiteraryRetryMaxCompletionTokens();
        this.literaryTimeoutSeconds = props.getLiteraryTimeoutSeconds();
        if (literaryMaxCompletionTokens < 1 || literaryRetryMaxCompletionTokens < 1 || literaryTimeoutSeconds < 1) {
            throw new IllegalArgumentException("OpenAI literary token budgets and timeout must be positive");
        }
        this.reasoningEffort = normalizeReasoningEffort(props.getReasoningEffort());
        this.webClient = builder
                .baseUrl("https://api.openai.com")
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + props.getApiKey())
                .build();
        this.registry = registry;
        log.info("OpenAI provider enabled with model {}, maxCompletionTokens {}, and reasoningEffort {}",
                this.model, this.maxCompletionTokens, this.reasoningEffort);
        log.info("OpenAI literary model {}, output budget {}, retry budget {}, timeout {}s",
                literaryModel, literaryMaxCompletionTokens, literaryRetryMaxCompletionTokens, literaryTimeoutSeconds);
        this.literalSystem = prompts.getLiteralSystem();
        this.wordSystem = prompts.getWordSystem();
        this.literarySystem = prompts.getLiterarySystem();
        this.explainSystem = prompts.getExplainSystem();
    }

    @Override
    public String literal(String text, String source, String target) {
        log.info("Calling OpenAI literal translation {} -> {} ({} chars)", source, target, text.length());
        String userPrompt = "Source language: " + source +
                "\nTarget language: " + target +
                "\nText:\n" + text;

        return ProviderMetrics.record(
                registry,
                providerName,
                model,
                "literal",
                source,
                target,
                () -> callChat(model, literalSystem, userPrompt, maxCompletionTokens, 0.1)
        );
    }

    @Override
    public String wordAnalysis(String text, String source, String target, String sentenceContext) {
        log.info("Calling OpenAI word analysis {} -> {} ({} chars, ctx {} chars)",
                source, target, text.length(), sentenceContext == null ? 0 : sentenceContext.length());
        String userPrompt = "Source language: " + source +
                "\nTarget language: " + target +
                "\nSelected word: " + text +
                "\nSentence context: " + (sentenceContext == null ? "" : sentenceContext);
        return ProviderMetrics.record(
                registry,
                providerName,
                model,
                "word_analysis",
                source,
                target,
                () -> callChat(model, wordSystem, userPrompt, maxCompletionTokens, 0.1)
        );
    }

    @Override
    public LiteraryModelCatalog literaryModels() {
        LiteraryModelCatalog cached = cachedLiteraryModels;
        if (cached != null && literaryModelsCachedAt.plus(MODEL_CACHE_TTL).isAfter(Instant.now())) {
            return cached;
        }

        synchronized (this) {
            cached = cachedLiteraryModels;
            if (cached != null && literaryModelsCachedAt.plus(MODEL_CACHE_TTL).isAfter(Instant.now())) {
                return cached;
            }
            try {
                OpenAIModelsResponse response = webClient.get()
                        .uri("/v1/models")
                        .retrieve()
                        .bodyToMono(OpenAIModelsResponse.class)
                        .timeout(Duration.ofSeconds(timeoutSeconds))
                        .block();
                List<String> models = response == null || response.data == null
                        ? List.of()
                        : response.data.stream()
                                .map(item -> item.id)
                                .filter(this::isSuitableLiteraryModel)
                                .distinct()
                                .sorted(Comparator.naturalOrder())
                                .toList();
                String warning = models.contains(literaryModel)
                        ? null
                        : "The configured default model is not present in the OpenAI models available to this API project.";
                cached = new LiteraryModelCatalog(providerName, literaryModel, models, true, warning);
            } catch (Exception error) {
                log.warn("Could not refresh OpenAI model catalog: {}", error.toString());
                cached = new LiteraryModelCatalog(
                        providerName,
                        literaryModel,
                        List.of(),
                        false,
                        "Could not verify OpenAI models right now. The server default remains available."
                );
            }
            cachedLiteraryModels = cached;
            literaryModelsCachedAt = Instant.now();
            return cached;
        }
    }

    private boolean isSuitableLiteraryModel(String id) {
        if (id == null) return false;
        String normalized = id.toLowerCase(Locale.ROOT);
        if (!(normalized.startsWith("gpt-4o")
                || normalized.startsWith("gpt-4.1")
                || normalized.startsWith("gpt-5")
                || normalized.startsWith("gpt-6"))) {
            return false;
        }
        return UNSUITABLE_MODEL_MARKERS.stream().noneMatch(normalized::contains);
    }

    @Override
    public String literary(String text, String source, String target, String bookContext) {
        return literary(text, source, target, bookContext, null);
    }

    @Override
    public String literary(String text, String source, String target, String bookContext, String modelOverride) {
        String effectiveModel = effectiveLiteraryModel(modelOverride);
        log.info("Calling OpenAI literary translation {} -> {} ({} chars, ctx {} chars, model {})",
                source, target, text.length(), bookContext == null ? 0 : bookContext.length(), effectiveModel);
        String userPrompt = "Source language: " + source +
                "\nTarget language: " + target +
                "\nBook context: " + (bookContext == null ? "" : bookContext) +
                "\nText:\n" + text;

        return ProviderMetrics.record(
                registry,
                providerName,
                effectiveModel,
                "literary",
                source,
                target,
                () -> callLiteraryResponses(effectiveModel, literarySystem, userPrompt)
        );
    }

    @Override
    public String cleanOcr(String text, String language, String modelOverride) {
        return cleanOcr(text, null, language, modelOverride);
    }

    @Override
    public String cleanOcr(String text, byte[] pageImagePng, String language, String modelOverride) {
        String effectiveModel = modelOverride == null || modelOverride.isBlank()
                ? ocrCleanupModel : modelOverride.trim();
        String instructions = """
                Correct OCR errors by comparing the OCR text to the supplied page image when present.
                Return only the corrected text. Transcribe what is visibly printed, preserving the
                language, historical spelling, accents, dialect, names, punctuation, paragraph
                boundaries, verse line breaks, and style. Fix only clear recognition errors, broken
                words, character confusions, and accidental spacing. Never translate, modernize,
                paraphrase, summarize, censor, explain, or infer a different word merely because it
                fits the context. When the image is ambiguous, keep the OCR text.
                """;
        String input = "Language: " + language + "\nOCR text:\n" + text;
        Object responseInput = input;
        if (pageImagePng != null && pageImagePng.length > 0) {
            responseInput = List.of(Map.of(
                    "role", "user",
                    "content", List.of(
                            Map.of("type", "input_text", "text", input),
                            Map.of(
                                    "type", "input_image",
                                    "image_url", "data:image/png;base64," + Base64.getEncoder().encodeToString(pageImagePng),
                                    "detail", "high"
                            )
                    )
            ));
        }
        Object finalInput = responseInput;
        return ProviderMetrics.record(
                registry, providerName, effectiveModel, "ocr_cleanup", language, language,
                () -> callResponses(effectiveModel, instructions, finalInput,
                        Math.max(literaryMaxCompletionTokens, 2500), true)
        );
    }

    @Override
    public String explain(String text, String source, String target, String bookContext) {
        log.info("Calling OpenAI explain {} -> {} ({} chars, ctx {} chars)",
                source, target, text.length(), bookContext == null ? 0 : bookContext.length());
        String userPrompt = "Source language: " + source +
                "\nTarget language (for explanation): " + target +
                "\nBook context: " + bookContext +
                "\nSentence:\n" + text;

        return ProviderMetrics.record(
                registry,
                providerName,
                model,
                "explain",
                source,
                target,
                () -> callChat(model, explainSystem, userPrompt, maxCompletionTokens, 0.1)
        );
    }

    private String callChat(String model, String systemPrompt, String userPrompt, int maxTokens, double temperature) {
        long started = System.currentTimeMillis();
        Map<String, Object> body = chatRequestBody(model, systemPrompt, userPrompt, maxTokens, temperature);

        try {
            OpenAIChatResponse response = this.webClient
                    .post()
                    .uri("/v1/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(OpenAIChatResponse.class)
                    .timeout(java.time.Duration.ofSeconds(timeoutSeconds))
                    .block();

            long durationMs = System.currentTimeMillis() - started;
            String content = extractChatText(response, maxTokens);
            log.info("OpenAI call succeeded in {} ms ({} chars)", durationMs, content == null ? 0 : content.length());
            return content;
        } catch (Exception e) {
            long durationMs = System.currentTimeMillis() - started;
            if (e instanceof WebClientResponseException responseException) {
                String detail = responseException.getResponseBodyAsString().trim();
                if (detail.length() > 1_000) detail = detail.substring(0, 1_000);
                log.error("OpenAI Chat Completions call failed after {} ms: {} {}", durationMs, e.getMessage(), detail);
                throw new IllegalStateException(
                        detail.isBlank() ? e.getMessage() : "OpenAI rejected the request: " + detail,
                        e
                );
            }
            log.error("OpenAI call failed after {} ms: {}", durationMs, e.getMessage());
            throw e;
        }
    }

    private String callLiteraryResponses(String model, String systemPrompt, String userPrompt) {
        int budget = literaryMaxCompletionTokens;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return callResponses(model, systemPrompt, userPrompt, budget, false, literaryTimeoutSeconds);
            } catch (IncompleteResponseException e) {
                if (!"max_output_tokens".equals(e.reason)) throw e;
                if (attempt == 2 || budget >= literaryRetryMaxCompletionTokens) {
                    throw new IllegalStateException("OpenAI literary response was still incomplete (reason=max_output_tokens, model="
                            + model + ", max_output_tokens=" + budget + ", attempts=" + attempt
                            + "). Reduce characters per AI request or raise OPENAI_LITERARY_MAX_COMPLETION_TOKENS"
                            + " / OPENAI_LITERARY_RETRY_MAX_COMPLETION_TOKENS within the model's output limit.", e);
                }
                log.warn("OpenAI literary response truncated for model {} at {} output tokens; retrying the passage once at {}",
                        model, budget, literaryRetryMaxCompletionTokens);
                budget = literaryRetryMaxCompletionTokens;
            }
        }
        throw new IllegalStateException("Literary generation exhausted its attempts");
    }

    private String callResponses(
            String model,
            String systemPrompt,
            Object responseInput,
            int maxTokens,
            boolean minimizeReasoning
    ) {
        return callResponses(model, systemPrompt, responseInput, maxTokens, minimizeReasoning, timeoutSeconds);
    }

    private String callResponses(String model, String systemPrompt, Object responseInput,
                                 int maxTokens, boolean minimizeReasoning, int requestTimeoutSeconds) {
        long started = System.currentTimeMillis();
        Map<String, Object> body = responsesRequestBody(
                model, systemPrompt, responseInput, maxTokens, minimizeReasoning);

        try {
            OpenAIResponsesResponse response = this.webClient
                    .post()
                    .uri("/v1/responses")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(OpenAIResponsesResponse.class)
                    .timeout(java.time.Duration.ofSeconds(requestTimeoutSeconds))
                    .block();

            String content = extractResponsesText(response);
            long durationMs = System.currentTimeMillis() - started;
            log.info("OpenAI Responses call succeeded in {} ms ({} chars, model {}, output budget {})",
                    durationMs, content == null ? 0 : content.length(), model, maxTokens);
            return content;
        } catch (Exception e) {
            long durationMs = System.currentTimeMillis() - started;
            if (e instanceof WebClientResponseException responseException) {
                String detail = responseException.getResponseBodyAsString().trim();
                if (detail.length() > 1_000) detail = detail.substring(0, 1_000);
                log.error("OpenAI Responses call failed after {} ms: {} {}", durationMs, e.getMessage(), detail);
                throw new IllegalStateException(
                        detail.isBlank() ? e.getMessage() : "OpenAI rejected the request: " + detail,
                        e
                );
            }
            log.error("OpenAI Responses call failed after {} ms: {}", durationMs, e.getMessage());
            throw e;
        }
    }

    private String effectiveLiteraryModel(String modelOverride) {
        return modelOverride == null || modelOverride.isBlank() ? literaryModel : modelOverride.trim();
    }

    Map<String, Object> chatRequestBody(
            String model,
            String systemPrompt,
            String userPrompt,
            int maxTokens,
            double temperature
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)
        ));
        body.put("max_completion_tokens", maxTokens);

        String effectiveReasoningEffort = effectiveReasoningEffort(model, false);
        if (effectiveReasoningEffort != null) {
            body.put("reasoning_effort", effectiveReasoningEffort);
        }
        // GPT-6 reasoning models accept sampling controls only when reasoning is disabled.
        if (effectiveReasoningEffort == null || "none".equals(effectiveReasoningEffort)) {
            body.put("temperature", temperature);
        }
        return body;
    }

    Map<String, Object> responsesRequestBody(
            String model,
            String systemPrompt,
            Object responseInput,
            int maxTokens,
            boolean minimizeReasoning
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("instructions", systemPrompt);
        body.put("input", responseInput);
        body.put("max_output_tokens", maxTokens);
        body.put("store", false);

        String effectiveReasoningEffort = effectiveReasoningEffort(model, minimizeReasoning);
        if (effectiveReasoningEffort != null) {
            body.put("reasoning", Map.of("effort", effectiveReasoningEffort));
        }
        return body;
    }

    private String effectiveReasoningEffort(String model, boolean minimizeReasoning) {
        String normalizedModel = model == null ? "" : model.toLowerCase(Locale.ROOT);
        if (!(normalizedModel.startsWith("gpt-5") || normalizedModel.startsWith("gpt-6"))) {
            return null;
        }
        return minimizeReasoning ? "none" : reasoningEffort;
    }

    private String normalizeReasoningEffort(String configured) {
        String normalized = configured == null ? "none" : configured.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("none", "low", "medium", "high", "xhigh", "max").contains(normalized)) {
            throw new IllegalArgumentException("Unsupported OpenAI reasoning effort: " + configured);
        }
        return normalized;
    }

    String extractChatText(OpenAIChatResponse response, int maxTokens) {
        if (response == null || response.choices == null || response.choices.isEmpty()) {
            throw new IllegalStateException("Empty OpenAI Chat Completions response");
        }
        Choice choice = response.choices.getFirst();
        if (choice == null) {
            throw new IllegalStateException("OpenAI Chat Completions response contained an empty choice");
        }
        if ("length".equals(choice.finish_reason)) {
            throw new IllegalStateException(
                    "OpenAI Chat Completions response was truncated at max_completion_tokens=" + maxTokens);
        }
        if (choice.message == null || choice.message.content == null || choice.message.content.isBlank()) {
            String reason = choice.finish_reason == null || choice.finish_reason.isBlank()
                    ? "unknown" : choice.finish_reason;
            throw new IllegalStateException(
                    "OpenAI Chat Completions response did not include output text (finish_reason=" + reason + ")");
        }
        return choice.message.content.trim();
    }

    String extractResponsesText(OpenAIResponsesResponse response) {
        if (response == null) {
            throw new IllegalStateException("Empty OpenAI Responses response");
        }
        if (response.error != null) {
            throw new IllegalStateException("OpenAI Responses error: " + response.error.message);
        }
        if ("incomplete".equals(response.status)) {
            String reason = response.incomplete_details == null || response.incomplete_details.reason == null
                    ? "unknown" : response.incomplete_details.reason;
            throw new IncompleteResponseException(reason);
        }
        if (response.output_text != null && !response.output_text.isBlank()) {
            return response.output_text;
        }
        if (response.output == null || response.output.isEmpty()) {
            throw new IllegalStateException("OpenAI Responses response did not include output text");
        }

        List<String> parts = new ArrayList<>();
        for (OpenAIResponsesOutput output : response.output) {
            if (output.content == null) continue;
            for (OpenAIResponsesContent content : output.content) {
                if ("output_text".equals(content.type) && content.text != null && !content.text.isBlank()) {
                    parts.add(content.text);
                }
            }
        }
        String text = String.join("", parts).trim();
        if (text.isBlank()) {
            throw new IllegalStateException("OpenAI Responses response did not include output text");
        }
        return text;
    }

    // DTOs to parse the response (minimal)
    public static class OpenAIChatResponse {
        public List<Choice> choices;
    }

    public static class Choice {
        public Message message;
        public String finish_reason;
    }

    public static class Message {
        public String role;
        public String content;
    }

    public static class OpenAIResponsesResponse {
        public String output_text;
        public List<OpenAIResponsesOutput> output;
        public OpenAIResponsesError error;
        public String status;
        public OpenAIResponsesIncompleteDetails incomplete_details;
    }

    public static class OpenAIResponsesOutput {
        public String type;
        public List<OpenAIResponsesContent> content;
    }

    public static class OpenAIResponsesContent {
        public String type;
        public String text;
    }

    public static class OpenAIResponsesError {
        public String message;
    }

    private static class IncompleteResponseException extends IllegalStateException {
        private final String reason;

        private IncompleteResponseException(String reason) {
            super("OpenAI Responses response was incomplete (reason=" + reason + ")");
            this.reason = reason;
        }
    }

    public static class OpenAIResponsesIncompleteDetails {
        public String reason;
    }

    public static class OpenAIModelsResponse {
        public List<OpenAIModel> data;
    }

    public static class OpenAIModel {
        public String id;
    }
}
