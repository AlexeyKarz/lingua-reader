package com.example.reader.translate.providers;

import com.example.reader.translate.properties.OpenAITranslateProperties;
import com.example.reader.translate.properties.PromptProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAIProviderClientTest {
    private static final String TRUNCATED = """
            {"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output_text":"partial text"}
            """;

    @Test
    void literaryRetriesOnlyTruncatedPassageWithLargerBudgetAndKeepsPrompt() throws Exception {
        var requests = new ArrayList<ClientRequest>();
        var props = properties();
        var client = stubbedClient(props, requests, TRUNCATED,
                "{\"status\":\"completed\",\"output_text\":\"Πλήρες κείμενο.\"}");
        assertThat(client.literary("The prince smiled.", "en", "el", "CEFR A2/B1", "gpt-4o-mini"))
                .isEqualTo("Πλήρες κείμενο.");
        assertThat(requests).hasSize(2);
        JsonNode first = body(requests.get(0));
        JsonNode retry = body(requests.get(1));
        assertThat(first.path("max_output_tokens").asInt()).isEqualTo(8192);
        assertThat(retry.path("max_output_tokens").asInt()).isEqualTo(16384);
        assertThat(retry.path("input")).isEqualTo(first.path("input"));
        assertThat(retry.path("instructions")).isEqualTo(first.path("instructions"));
        assertThat(retry.path("model").asText()).isEqualTo("gpt-4o-mini");
        assertThat(props.getLiteraryTimeoutSeconds()).isEqualTo(120);
    }

    @Test
    void literaryStopsAfterOneRetryAndReportsBudgetInsteadOfReturningPartialText() {
        var requests = new ArrayList<ClientRequest>();
        var client = stubbedClient(properties(), requests, TRUNCATED, TRUNCATED);
        assertThatThrownBy(() -> client.literary("Text", "en", "el", ""))
                .hasMessageContaining("max_output_tokens=16384").hasMessageContaining("attempts=2")
                .hasMessageContaining("Reduce characters per AI request");
        assertThat(requests).hasSize(2);
    }

    @Test
    void literaryHonorsConfiguredBudgetsAndDoesNotLowerAnAlreadyHigherLimit() throws Exception {
        var requests = new ArrayList<ClientRequest>();
        var props = properties();
        props.setLiteraryMaxCompletionTokens(12000);
        props.setLiteraryRetryMaxCompletionTokens(8000);
        var client = stubbedClient(props, requests, TRUNCATED);
        assertThatThrownBy(() -> client.literary("Text", "en", "el", ""))
                .hasMessageContaining("max_output_tokens=12000").hasMessageContaining("attempts=1");
        assertThat(requests).hasSize(1);
        assertThat(body(requests.getFirst()).path("max_output_tokens").asInt()).isEqualTo(12000);
    }

    @Test
    void literaryDoesNotRetryContentFilteringOrEmptyOutput() {
        for (String response : List.of(
                "{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"content_filter\"}}",
                "{\"status\":\"completed\",\"output\":[]}")) {
            var requests = new ArrayList<ClientRequest>();
            var client = stubbedClient(properties(), requests, response);
            assertThatThrownBy(() -> client.literary("Text", "en", "el", ""))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void successfulLiteraryResponseNeedsOnlyOneRequest() {
        var requests = new ArrayList<ClientRequest>();
        var client = stubbedClient(properties(), requests, "{\"status\":\"completed\",\"output_text\":\"Complete\"}");
        assertThat(client.literary("Text", "en", "el", "")).isEqualTo("Complete");
        assertThat(requests).hasSize(1);
    }

    private OpenAITranslateProperties properties() {
        var properties = new OpenAITranslateProperties();
        properties.setApiKey("test-key");
        properties.setModel("gpt-4o-mini");
        return properties;
    }

    private OpenAIProviderClient stubbedClient(OpenAITranslateProperties properties,
                                              List<ClientRequest> requests, String... responses) {
        var builder = WebClient.builder().exchangeFunction(request -> {
            requests.add(request);
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header("Content-Type", "application/json")
                    .body(responses[requests.size() - 1]).build());
        });
        return new OpenAIProviderClient(properties, new PromptProperties(), builder, new SimpleMeterRegistry());
    }

    private JsonNode body(ClientRequest request) throws Exception {
        var output = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.invalid"));
        var context = mock(BodyInserter.Context.class);
        when(context.messageWriters()).thenReturn(ExchangeStrategies.withDefaults().messageWriters());
        when(context.hints()).thenReturn(Map.of());
        when(context.serverRequest()).thenReturn(Optional.empty());
        request.body().insert(output, context).block();
        return new ObjectMapper().readTree(output.getBodyAsString().block());
    }

    @Test
    void lunaChatUsesCompletionTokenLimitAndNoReasoningWithTemperature() {
        OpenAIProviderClient client = client("none");

        Map<String, Object> body = client.chatRequestBody(
                "gpt-6-luna", "system", "user", 300, 0.1);

        assertThat(body)
                .containsEntry("max_completion_tokens", 300)
                .containsEntry("reasoning_effort", "none")
                .containsEntry("temperature", 0.1)
                .doesNotContainKey("max_tokens");
    }

    @Test
    void chatOmitsTemperatureWhenReasoningIsEnabled() {
        OpenAIProviderClient client = client("low");

        Map<String, Object> body = client.chatRequestBody(
                "gpt-6-luna", "system", "user", 300, 0.1);

        assertThat(body)
                .containsEntry("reasoning_effort", "low")
                .doesNotContainKey("temperature");
    }

    @Test
    void literaryResponsesExplicitlyDisableReasoning() {
        OpenAIProviderClient client = client("none");

        Map<String, Object> body = client.responsesRequestBody(
                "gpt-6-luna", "system", "user", 700, false);

        assertThat(body)
                .containsEntry("max_output_tokens", 700)
                .containsEntry("reasoning", Map.of("effort", "none"));
    }

    @Test
    void rejectsTokenTruncatedChatResponse() {
        OpenAIProviderClient client = client("none");
        OpenAIProviderClient.Choice choice = new OpenAIProviderClient.Choice();
        choice.finish_reason = "length";
        choice.message = message("partial translation");
        OpenAIProviderClient.OpenAIChatResponse response = new OpenAIProviderClient.OpenAIChatResponse();
        response.choices = List.of(choice);

        assertThatThrownBy(() -> client.extractChatText(response, 300))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("truncated")
                .hasMessageContaining("300");
    }

    @Test
    void rejectsBlankChatResponseWithFinishReason() {
        OpenAIProviderClient client = client("none");
        OpenAIProviderClient.Choice choice = new OpenAIProviderClient.Choice();
        choice.finish_reason = "stop";
        choice.message = message("   ");
        OpenAIProviderClient.OpenAIChatResponse response = new OpenAIProviderClient.OpenAIChatResponse();
        response.choices = List.of(choice);

        assertThatThrownBy(() -> client.extractChatText(response, 300))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("did not include output text")
                .hasMessageContaining("stop");
    }

    @Test
    void rejectsIncompleteResponsesResultEvenWhenItContainsPartialText() {
        OpenAIProviderClient client = client("none");
        OpenAIProviderClient.OpenAIResponsesResponse response = new OpenAIProviderClient.OpenAIResponsesResponse();
        response.status = "incomplete";
        response.output_text = "partial literary translation";
        response.incomplete_details = new OpenAIProviderClient.OpenAIResponsesIncompleteDetails();
        response.incomplete_details.reason = "max_output_tokens";

        assertThatThrownBy(() -> client.extractResponsesText(response))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("incomplete")
                .hasMessageContaining("max_output_tokens");
    }

    @Test
    void extractsCompleteChatAndResponsesText() {
        OpenAIProviderClient client = client("none");
        OpenAIProviderClient.Choice choice = new OpenAIProviderClient.Choice();
        choice.finish_reason = "stop";
        choice.message = message("  translated text  ");
        OpenAIProviderClient.OpenAIChatResponse chat = new OpenAIProviderClient.OpenAIChatResponse();
        chat.choices = List.of(choice);

        OpenAIProviderClient.OpenAIResponsesResponse responses = new OpenAIProviderClient.OpenAIResponsesResponse();
        responses.status = "completed";
        responses.output_text = "literary text";

        assertThat(client.extractChatText(chat, 300)).isEqualTo("translated text");
        assertThat(client.extractResponsesText(responses)).isEqualTo("literary text");
    }

    private OpenAIProviderClient client(String reasoningEffort) {
        OpenAITranslateProperties properties = new OpenAITranslateProperties();
        properties.setApiKey("test-key");
        properties.setModel("gpt-6-luna");
        properties.setLiteraryModel("gpt-6-luna");
        properties.setReasoningEffort(reasoningEffort);
        return new OpenAIProviderClient(
                properties,
                new PromptProperties(),
                WebClient.builder(),
                new SimpleMeterRegistry()
        );
    }

    private OpenAIProviderClient.Message message(String content) {
        OpenAIProviderClient.Message message = new OpenAIProviderClient.Message();
        message.content = content;
        return message;
    }
}
