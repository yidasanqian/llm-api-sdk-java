package io.github.yidasanqian.llm.client;

import io.github.yidasanqian.llm.protocol.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.yidasanqian.llm.usage.UsageDimensions.*;
import static org.assertj.core.api.Assertions.assertThat;

class ProviderImagesClientTest {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String GEMINI_USAGE = """
            {"promptTokenCount":29,"candidatesTokenCount":1124,"thoughtsTokenCount":9,"totalTokenCount":1162,
             "candidatesTokensDetails":[{"modality":"IMAGE","tokenCount":1120},{"modality":"TEXT","tokenCount":4}]}
            """;

    @Test void geminiImageJsonUsesGoogleAuthAndModelInTheUri() {
        AtomicReference<ClientRequest> seen = new AtomicReference<>();
        String raw = "{\"usageMetadata\":" + GEMINI_USAGE + "}";
        WebClient web = WebClient.builder().exchangeFunction(request -> {
            seen.set(request);
            return Mono.just(ClientResponse.create(HttpStatus.OK).body(raw).build());
        }).build();
        var uri = URI.create("https://example.com/v1beta/models/gemini-nano-banana-3:generateContent");
        var endpoint = LlmEndpoint.builder(Protocol.GEMINI_IMAGE, uri).apiKey("test-google").build();
        try (var client = LlmClient.builder().webClient(web).build()) {
            LlmResponse response = client.execute(new LlmRequest(endpoint, Map.of())).block(WAIT);
            assertThat(seen.get().url()).isEqualTo(uri);
            assertThat(seen.get().headers().getFirst("x-goog-api-key")).isEqualTo("test-google");
            var usage = response.usage().orElseThrow();
            assertThat(usage.token(IMAGE_OUTPUT_TOKENS)).isEqualTo(1120L);
            assertThat(usage.token(TEXT_OUTPUT_TOKENS)).isEqualTo(13L);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void geminiImageStreamChecksCompletionAndTrailingUsage(boolean finished) {
        String usageEvent = "{\"usageMetadata\":" + GEMINI_USAGE + "}";
        String candidateEvent = finished ? "{\"candidates\":[{\"finishReason\":\"STOP\"}]}"
                : "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"working\"}]}}]}";
        String body = sse(candidateEvent) + sse(usageEvent);
        DisposableServer server = server("text/event-stream", body, new AtomicReference<>());
        var endpoint = LlmEndpoint.builder(Protocol.GEMINI_IMAGE, uri(server, "/generateContent"))
                .streamUri(uri(server, "/streamGenerateContent?alt=sse")).build();
        AtomicReference<CallCompletion> completion = new AtomicReference<>();
        var options = CallOptions.builder().completionListener(completion::set).build();
        try (var client = LlmClient.builder().build()) {
            StepVerifier.create(client.stream(new LlmRequest(endpoint, Map.of(), options)))
                    .expectNextCount(3).expectComplete().verify(WAIT);
            if (finished) {
                assertThat(completion.get().usage().orElseThrow().token(IMAGE_OUTPUT_TOKENS)).isEqualTo(1120L);
            } else {
                assertThat(completion.get().usage()).isEmpty();
            }
        } finally {
            server.disposeNow();
        }
    }

    @Test void geminiImageStreamRejectsMultipleRequestedCandidates() {
        WebClient web = WebClient.builder().exchangeFunction(request -> Mono.error(new AssertionError("Unexpected request"))).build();
        var endpoint = LlmEndpoint.builder(Protocol.GEMINI_IMAGE, URI.create("https://example.com/streamGenerateContent?alt=sse")).build();
        var request = new LlmRequest(endpoint, Map.of("generationConfig", Map.of("candidateCount", 2)));
        try (var client = LlmClient.builder().webClient(web).build()) {
            StepVerifier.create(client.stream(request))
                    .expectErrorMatches(error -> error instanceof IllegalArgumentException && error.getMessage().contains("candidateCount"))
                    .verify(WAIT);
        }
    }

    @Test void interactionsJsonBindsModelAndDisablesStreaming() {
        String raw = """
                {"status":"completed","usage":{"total_input_tokens":29,"total_output_tokens":1124,
                "total_thought_tokens":9,"total_tokens":1162,
                "output_tokens_by_modality":[{"modality":"image","tokens":1120},{"modality":"text","tokens":4}]}}
                """;
        AtomicReference<String> requestBody = new AtomicReference<>();
        DisposableServer server = server("application/json", raw, requestBody);
        var endpoint = LlmEndpoint.builder(Protocol.GEMINI_INTERACTIONS_IMAGE, uri(server, "/v1beta/interactions"))
                .apiKey("test-google").model("gemini-nano-banana-3").build();
        try (var client = LlmClient.builder().build()) {
            LlmResponse response = client.execute(new LlmRequest(endpoint, Map.of("input", "draw a heron", "stream", true))).block(WAIT);
            var sent = JSON.readTree(requestBody.get());
            assertThat(sent.path("model").asString()).isEqualTo("gemini-nano-banana-3");
            assertThat(sent.path("stream").asBoolean()).isFalse();
            assertThat(response.usage().orElseThrow().token(IMAGE_OUTPUT_TOKENS)).isEqualTo(1120L);
        } finally {
            server.disposeNow();
        }
    }

    @Test void grokImagesPostUsesBearerAndConfirmsReportedCost() {
        AtomicReference<String> requestBody = new AtomicReference<>();
        DisposableServer server = server("application/json",
                "{\"data\":[{\"url\":\"https://example.com/image.png\"}],\"usage\":{\"cost_in_usd_ticks\":400000001}}", requestBody);
        var endpoint = LlmEndpoint.builder(Protocol.GROK_IMAGES, uri(server, "/v1/images/edits"))
                .apiKey("test-grok").model("grok-imagine-image-2.0").build();
        try (var client = LlmClient.builder().build()) {
            LlmResponse response = client.execute(new LlmRequest(endpoint, Map.of("prompt", "Add clouds"))).block(WAIT);
            assertThat(endpoint.headers()).containsEntry("Authorization", "Bearer test-grok");
            assertThat(JSON.readTree(requestBody.get()).path("model").asString()).isEqualTo("grok-imagine-image-2.0");
            assertThat(response.usage().orElseThrow().measurements().get(COST_IN_USD_TICKS).quantity())
                    .isEqualByComparingTo(new BigDecimal("400000001"));
        } finally {
            server.disposeNow();
        }
    }

    private static String sse(String json) {
        return "data: " + JSON.readTree(json).toString() + "\n\n";
    }

    private static URI uri(DisposableServer server, String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private static DisposableServer server(String contentType, String body, AtomicReference<String> requestBody) {
        return HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                request.receive().aggregate().asString().flatMap(sent -> {
                    requestBody.set(sent);
                    return response.header("Content-Type", contentType).sendString(Mono.just(body)).then();
                })).bindNow();
    }
}
