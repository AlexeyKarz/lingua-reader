package com.example.reader.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class SemanticAlignmentClientTest {
    private final List<SemanticAlignmentClient.Sentence> source = List.of(new SemanticAlignmentClient.Sentence(1, "A sentence."));
    private final List<SemanticAlignmentClient.Sentence> target = List.of(
            new SemanticAlignmentClient.Sentence(2, "One."), new SemanticAlignmentClient.Sentence(3, "Two."),
            new SemanticAlignmentClient.Sentence(4, "Three."));

    @Test
    void acceptsOneToThreeButRejectsMissingAndUnknownIds() {
        var good = response(List.of(new SemanticAlignmentClient.Group(List.of(1L), List.of(2L,3L,4L), .9)));
        assertThatCode(() -> SemanticAlignmentClient.validate(good, source, target)).doesNotThrowAnyException();
        var missing = response(List.of(new SemanticAlignmentClient.Group(List.of(1L), List.of(2L), .9)));
        assertThatThrownBy(() -> SemanticAlignmentClient.validate(missing, source, target)).hasMessageContaining("coverage");
        var unknown = response(List.of(new SemanticAlignmentClient.Group(List.of(99L), List.of(2L,3L,4L), .9)));
        assertThatThrownBy(() -> SemanticAlignmentClient.validate(unknown, source, target)).hasMessageContaining("Unknown");
    }

    @Test
    void rejectsNonFiniteScoresAndRepeatedIds() {
        assertThatThrownBy(() -> SemanticAlignmentClient.validate(response(List.of(
                new SemanticAlignmentClient.Group(List.of(1L), List.of(2L,3L,4L), Double.NaN))), source, target))
                .hasMessageContaining("score");
        assertThatThrownBy(() -> SemanticAlignmentClient.validate(response(List.of(
                new SemanticAlignmentClient.Group(List.of(1L), List.of(2L,2L,4L), .9))), source, target))
                .hasMessageContaining("repeated");
    }

    @Test
    void callsInternalWorkerWithTokenAndValidatesResponse() throws Exception {
        var mapper = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/align", exchange -> {
            if (!"Bearer test-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1); exchange.close(); return;
            }
            var input = mapper.readTree(exchange.getRequestBody());
            if (!input.path("sourceLang").asText().equals("en")) {
                exchange.sendResponseHeaders(400, -1); exchange.close(); return;
            }
            byte[] body = mapper.writeValueAsString(response(List.of(
                    new SemanticAlignmentClient.Group(List.of(1L), List.of(2L,3L,4L), .9))))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        try {
            var client = new SemanticAlignmentClient(mapper, "http://127.0.0.1:" + server.getAddress().getPort(), "test-token", 3);
            assertThat(client.align(source, target, "en", "el").groups()).hasSize(1);
        } finally { server.stop(0); }
    }

    private SemanticAlignmentClient.Response response(List<SemanticAlignmentClient.Group> groups) {
        return new SemanticAlignmentClient.Response("semantic-passage-v1", "none", groups);
    }
}
