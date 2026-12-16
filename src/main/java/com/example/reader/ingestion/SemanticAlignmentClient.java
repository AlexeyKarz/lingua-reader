package com.example.reader.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/** Optional internal worker. It never receives API keys or database credentials. */
@Component
public class SemanticAlignmentClient {
    public record Sentence(long id, String text) {}
    public record Group(List<Long> source, List<Long> target, Double score) {}
    public record Response(String version, String normalization, List<Group> groups) {}
    public record Embeddings(String model, List<List<Double>> vectors) {}
    private final String url;
    private final String token;
    private final Duration timeout;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public SemanticAlignmentClient(ObjectMapper mapper,
            @Value("${mlr.ingestion.alignment.url:}") String url,
            @Value("${mlr.ingestion.alignment.token:}") String token,
            @Value("${mlr.ingestion.alignment.timeout-seconds:90}") int timeoutSeconds) {
        this.mapper = mapper;
        this.url = url;
        this.token = token;
        this.timeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
    }

    public boolean enabled() { return url != null && !url.isBlank(); }

    public Response align(List<Sentence> source, List<Sentence> target, String sourceLang, String targetLang) throws Exception {
        return align(source, target, sourceLang, targetLang, false);
    }

    public Response alignBook(List<Sentence> source, List<Sentence> target, String sourceLang, String targetLang) throws Exception {
        return align(source, target, sourceLang, targetLang, true);
    }

    private Response align(List<Sentence> source, List<Sentence> target, String sourceLang, String targetLang, boolean book) throws Exception {
        Response response = mapper.readValue(call(book ? "/align-book" : "/align",
                Map.of("source", source, "target", target, "sourceLang", sourceLang, "targetLang", targetLang),
                book ? Duration.ofMinutes(15) : timeout), Response.class);
        validate(response, source, target, book ? "semantic-book-v1" : "semantic-passage-v1");
        return response;
    }

    public Embeddings embed(List<Sentence> sentences, String language) throws Exception {
        var result = mapper.readValue(call("/embed", Map.of("source", sentences, "sourceLang", language), timeout), Embeddings.class);
        if (result.model() == null || result.vectors() == null || result.vectors().size() != sentences.size()
                || result.vectors().stream().anyMatch(v -> v == null || v.size() != 384
                    || v.stream().anyMatch(n -> n == null || !Double.isFinite(n))))
            throw new IllegalArgumentException("Invalid embedding response");
        return result;
    }

    private String call(String path, Object input, Duration deadline) throws Exception {
        if (!enabled()) throw new IllegalStateException("Semantic alignment is not configured");
        var body = mapper.writeValueAsString(input);
        var builder = HttpRequest.newBuilder(URI.create(url.replaceAll("/+$", "") + path))
                .timeout(deadline).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null && !token.isBlank()) builder.header("Authorization", "Bearer " + token);
        var result = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (result.statusCode() != 200 || result.body().length() > 8_000_000) {
            String detail = "";
            if (result.statusCode() == 422 && result.body().length() < 2000)
                detail = ": " + mapper.readTree(result.body()).path("error").asText();
            throw new IllegalStateException("Semantic alignment worker unavailable or rejected request" + detail);
        }
        return result.body();
    }

    static void validate(Response response, List<Sentence> source, List<Sentence> target) {
        validate(response, source, target, "semantic-passage-v1");
    }

    static void validate(Response response, List<Sentence> source, List<Sentence> target, String version) {
        if (response == null || !version.equals(response.version())
                || !Set.of("none", "polytonic-el-v1").contains(Objects.toString(response.normalization(), ""))
                || response.groups() == null) throw new IllegalArgumentException("Unsupported alignment response");
        List<Long> sourceIds = source.stream().map(Sentence::id).toList();
        List<Long> targetIds = target.stream().map(Sentence::id).toList();
        Map<Long,Integer> sourceOrder = new HashMap<>(), targetOrder = new HashMap<>();
        for (int i=0;i<sourceIds.size();i++) sourceOrder.put(sourceIds.get(i),i);
        for (int i=0;i<targetIds.size();i++) targetOrder.put(targetIds.get(i),i);
        if (sourceOrder.size()!=sourceIds.size() || targetOrder.size()!=targetIds.size())
            throw new IllegalArgumentException("Duplicate input segment IDs");
        Set<Long> seenSource = new HashSet<>(), seenTarget = new HashSet<>();
        int lastSource = -1, lastTarget = -1;
        for (Group group : response.groups()) {
            if (group == null || group.source() == null || group.target() == null
                    || group.source().isEmpty() && group.target().isEmpty()
                    || group.source().size() > 4 || group.target().size() > 4
                    || group.source().size() + group.target().size() > 5)
                throw new IllegalArgumentException("Invalid alignment group");
            for (Long id : group.source()) if (!sourceOrder.containsKey(id) || !seenSource.add(id))
                throw new IllegalArgumentException("Unknown or repeated source segment");
            for (Long id : group.target()) if (!targetOrder.containsKey(id) || !seenTarget.add(id))
                throw new IllegalArgumentException("Unknown or repeated target segment");
            if (!group.source().isEmpty() && !group.target().isEmpty()) {
                if (group.score() == null || !Double.isFinite(group.score()) || group.score() < .35 || group.score() > 1.00001)
                    throw new IllegalArgumentException("Invalid similarity score");
                for (Long id : group.source()) {
                    int index = sourceOrder.get(id);
                    if (index <= lastSource) throw new IllegalArgumentException("Non-monotonic source alignment");
                    lastSource = index;
                }
                for (Long id : group.target()) {
                    int index = targetOrder.get(id);
                    if (index <= lastTarget) throw new IllegalArgumentException("Non-monotonic target alignment");
                    lastTarget = index;
                }
            }
        }
        if (seenSource.size() != sourceIds.size() || seenTarget.size() != targetIds.size())
            throw new IllegalArgumentException("Incomplete alignment coverage");
    }
}
